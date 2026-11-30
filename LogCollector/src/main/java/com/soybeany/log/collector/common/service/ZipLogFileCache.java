package com.soybeany.log.collector.common.service;

import com.soybeany.config.BDCipherUtils;
import com.soybeany.log.collector.common.data.LogCollectConfig;
import com.soybeany.log.collector.common.model.LogFileRef;
import com.soybeany.log.core.model.LogException;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.zip.CRC32;
import java.util.zip.CheckedInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * ZIP日志的懒解压缓存，解压结果仅用于随机读取
 */
public class ZipLogFileCache implements Closeable {

    private static final long SWEEP_INTERVAL_MS = 60 * 60 * 1000L;
    private static final long ORPHAN_STALE_GRACE_MS = 60 * 60 * 1000L;
    private static final int LOCK_COUNT = 64;

    private final long staleMs;
    private final File baseDir;
    private final File instanceDir;
    private final ReentrantLock[] locks = new ReentrantLock[LOCK_COUNT];
    private final Thread shutdownHook;
    private volatile long lastSweepAt;
    private volatile boolean closed;

    public ZipLogFileCache() {
        this(new File(System.getProperty("java.io.tmpdir")), LogCollectConfig.DEFAULT_ZIP_CACHE_RETAIN_SEC * 1000L);
    }

    public ZipLogFileCache(File tempDir, long staleMs) {
        if (staleMs <= 0) {
            throw new LogException("ZIP解压缓存保留时间必须大于0");
        }
        this.staleMs = staleMs;
        this.baseDir = new File(tempDir, "logpicker-zip-cache");
        if (!baseDir.isDirectory() && !baseDir.mkdirs() && !baseDir.isDirectory()) {
            throw new LogException("无法创建ZIP日志缓存目录:" + baseDir.getAbsolutePath());
        }
        instanceDir = new File(baseDir, UUID.randomUUID().toString());
        if (!instanceDir.mkdirs() && !instanceDir.isDirectory()) {
            throw new LogException("无法创建ZIP日志缓存目录:" + instanceDir.getAbsolutePath());
        }
        for (int i = 0; i < locks.length; i++) {
            locks[i] = new ReentrantLock();
        }
        shutdownHook = new Thread(this::deleteDirQuietly, "logpicker-zip-cache-cleanup");
        Runtime.getRuntime().addShutdownHook(shutdownHook);
    }

    public LogFileRef resolve(File sourceFile) {
        if (!sourceFile.getName().toLowerCase(Locale.ROOT).endsWith(".zip")) {
            return new LogFileRef(sourceFile, sourceFile, null, null);
        }
        ensureOpen();
        ReentrantLock lock = locks[(sourceFile.getAbsolutePath().hashCode() & Integer.MAX_VALUE) % locks.length];
        lock.lock();
        try {
            sweepStaleQuietly();
            String[] entryInfo;
            String fingerprint;
            try (ZipFile zip = new ZipFile(sourceFile)) {
                ZipEntry entry = selectEntry(zip, sourceFile);
                entryInfo = new String[]{entry.getName(), String.valueOf(entry.getSize())};
                fingerprint = fingerprint(sourceFile, entry);
            }
            String cacheName = md5(sourceFile.getAbsolutePath() + "\n" + entryInfo[0]) + ".log";
            File dataFile = new File(instanceDir, cacheName);
            File markerFile = new File(instanceDir, cacheName + ".meta");
            if (dataFile.isFile() && fingerprint.equals(readMarker(markerFile))
                    && (Long.parseLong(entryInfo[1]) < 0 || dataFile.length() == Long.parseLong(entryInfo[1]))) {
                touch(dataFile);
                touch(markerFile);
                return new LogFileRef(sourceFile, dataFile, entryInfo[0], fingerprint);
            }
            extract(sourceFile, entryInfo[0], fingerprint, dataFile);
            writeMarker(markerFile, fingerprint);
            return new LogFileRef(sourceFile, dataFile, entryInfo[0], fingerprint);
        } catch (LogException e) {
            throw e;
        } catch (Exception e) {
            throw new LogException("ZIP日志解压失败(" + sourceFile.getAbsolutePath() + "):" + e.getMessage());
        } finally {
            lock.unlock();
        }
    }

    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        try {
            Runtime.getRuntime().removeShutdownHook(shutdownHook);
        } catch (IllegalStateException ignored) {
            // JVM正在关闭
        }
        deleteDirQuietly();
    }

    private void extract(File sourceFile, String entryName, String expectedFingerprint, File dataFile) throws IOException {
        long lengthBefore = sourceFile.length();
        long modifiedBefore = sourceFile.lastModified();
        File tempFile = new File(instanceDir, dataFile.getName() + "." + UUID.randomUUID() + ".tmp");
        try {
            try (ZipFile zip = new ZipFile(sourceFile)) {
                ZipEntry entry = zip.getEntry(entryName);
                if (null == entry || !expectedFingerprint.equals(fingerprint(sourceFile, entry))) {
                    throw new LogException("压缩日志在解压期间发生变更");
                }
                CRC32 crc = new CRC32();
                try (InputStream input = new CheckedInputStream(zip.getInputStream(entry), crc);
                     OutputStream output = new BufferedOutputStream(Files.newOutputStream(tempFile.toPath()))) {
                    byte[] buffer = new byte[64 * 1024];
                    int count;
                    while ((count = input.read(buffer)) >= 0) {
                        output.write(buffer, 0, count);
                    }
                }
                if (entry.getCrc() >= 0 && entry.getCrc() != crc.getValue()) {
                    throw new IOException("CRC校验失败");
                }
            }
            if (lengthBefore != sourceFile.length() || modifiedBefore != sourceFile.lastModified()) {
                throw new LogException("压缩日志在解压期间发生变更");
            }
            if (!dataFile.getParentFile().isDirectory() && !dataFile.getParentFile().mkdirs()) {
                throw new IOException("缓存目录创建失败");
            }
            Files.move(tempFile.toPath(), dataFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            deleteQuietly(tempFile);
        }
    }

    private static ZipEntry selectEntry(ZipFile zip, File sourceFile) {
        List<ZipEntry> entries = new ArrayList<>();
        Enumeration<? extends ZipEntry> enumeration = zip.entries();
        while (enumeration.hasMoreElements()) {
            ZipEntry entry = enumeration.nextElement();
            if (!entry.isDirectory() && !entry.getName().startsWith("__MACOSX/")) {
                entries.add(entry);
            }
        }
        if (entries.isEmpty()) {
            throw new LogException("压缩包中没有可读取的日志文件");
        }
        String expectedName = sourceFile.getName().substring(0, sourceFile.getName().length() - 4);
        for (ZipEntry entry : entries) {
            if (entry.getName().equals(expectedName)) {
                return entry;
            }
        }
        if (1 == entries.size()) {
            return entries.get(0);
        }
        throw new LogException("压缩包包含多个文件且没有与压缩包同名的日志，无法确定查询目标");
    }

    private static String fingerprint(File sourceFile, ZipEntry entry) {
        return sourceFile.length() + ":" + entry.getSize() + ":" + entry.getCrc();
    }

    private void sweepStaleQuietly() {
        long now = System.currentTimeMillis();
        long last = lastSweepAt;
        if (now - last < SWEEP_INTERVAL_MS) {
            return;
        }
        synchronized (this) {
            if (now - lastSweepAt < SWEEP_INTERVAL_MS) {
                return;
            }
            lastSweepAt = now;
            sweepStale();
        }
    }

    void sweepStale() {
        long now = System.currentTimeMillis();
        sweepOwnFiles(now);
        sweepOrphanDirs(now);
    }

    private void sweepOwnFiles(long now) {
        File[] files = instanceDir.listFiles();
        if (null != files) {
            for (File file : files) {
                if (file.isFile() && now - file.lastModified() > staleMs) {
                    deleteQuietly(file);
                }
            }
        }
    }

    private void sweepOrphanDirs(long now) {
        File[] candidates = baseDir.listFiles(File::isDirectory);
        if (null == candidates) {
            return;
        }
        long deadline = now - Math.max(ORPHAN_STALE_GRACE_MS, staleMs + ORPHAN_STALE_GRACE_MS);
        for (File candidate : candidates) {
            if (!candidate.equals(instanceDir) && lastModifiedRecursively(candidate) < deadline) {
                deleteQuietly(candidate);
            }
        }
    }

    private static long lastModifiedRecursively(File file) {
        long lastModified = file.lastModified();
        File[] children = file.listFiles();
        if (null == children) {
            return lastModified;
        }
        for (File child : children) {
            lastModified = Math.max(lastModified, lastModifiedRecursively(child));
        }
        return lastModified;
    }

    private static String readMarker(File markerFile) {
        if (!markerFile.isFile()) {
            return null;
        }
        try {
            return new String(Files.readAllBytes(markerFile.toPath()), "UTF-8");
        } catch (IOException ignored) {
            return null;
        }
    }

    private static void writeMarker(File markerFile, String fingerprint) throws IOException {
        File tempFile = new File(markerFile.getParentFile(), markerFile.getName() + "." + UUID.randomUUID() + ".tmp");
        try {
            Files.write(tempFile.toPath(), fingerprint.getBytes("UTF-8"));
            Files.move(tempFile.toPath(), markerFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            touch(markerFile);
        } finally {
            deleteQuietly(tempFile);
        }
    }

    private static void touch(File file) {
        file.setLastModified(System.currentTimeMillis());
    }

    private static String md5(String value) {
        try {
            return BDCipherUtils.calculateMd5(value);
        } catch (Exception e) {
            throw new LogException(e);
        }
    }

    File getBaseDir() {
        return baseDir;
    }

    private void ensureOpen() {
        if (closed) {
            throw new LogException("ZIP日志缓存已关闭");
        }
    }

    private void deleteDirQuietly() {
        deleteQuietly(instanceDir);
        File[] dirs = baseDir.listFiles();
        if (null != dirs) {
            for (File dir : dirs) {
                if (dir.isDirectory()) {
                    File[] children = dir.listFiles();
                    if (null != children && 0 == children.length) {
                        deleteQuietly(dir);
                    }
                }
            }
        }
    }

    private static void deleteQuietly(File file) {
        if (null == file || !file.exists()) {
            return;
        }
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (null != children) {
                for (File child : children) {
                    deleteQuietly(child);
                }
            }
        }
        if (!file.delete()) {
            file.deleteOnExit();
        }
    }

}
