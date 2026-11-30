package com.soybeany.log.collector.common.service;

import com.soybeany.log.collector.common.data.LogCollectConfig;
import com.soybeany.log.collector.common.data.LogIndexes;
import com.soybeany.log.collector.common.model.LogFileRef;
import com.soybeany.log.core.model.LogException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ZipLogFileCacheTest {

    private static final String LINE_REGEX = "^(?<time>\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}) (?<level>INFO) (?<thread>\\S+) (?<uid>\\S+) \\{(?<pos>.+?)}-(?<content>.*)";
    private static final String TIME_FORMAT = "yyyy-MM-dd HH:mm:ss";
    private static final String LOG_LINE = "2026-11-25 12:00:00 INFO t u1 {c}-zip-content\r\n";

    @TempDir
    File dir;

    @Test
    void testExtractionReuseAndCloseCleanup() throws Exception {
        File zip = writeZip("history.zip", new String[]{"payload.log"}, new String[]{LOG_LINE});
        File escaped = new File(dir.getParentFile(), "escaped.log");
        assertFalse(escaped.exists());
        ZipLogFileCache cache = new ZipLogFileCache();
        File dataFile;
        try {
            LogFileRef first = cache.resolve(zip);
            dataFile = first.dataFile;
            LogFileRef second = cache.resolve(zip);

            assertEquals("payload.log", first.entryName);
            assertEquals(first.dataFile, second.dataFile, "相同ZIP应复用同一解压文件");
            assertEquals(LOG_LINE, new String(Files.readAllBytes(first.dataFile.toPath()), StandardCharsets.UTF_8));
            assertFalse(escaped.exists());
        } finally {
            cache.close();
        }
        assertFalse(dataFile.exists(), "关闭缓存后应清理解压文件");
    }

    @Test
    void testChangedZipInvalidatesCache() throws Exception {
        File zip = writeZip("history.zip", new String[]{"payload.log"}, new String[]{LOG_LINE});
        ZipLogFileCache cache = new ZipLogFileCache();
        try {
            LogFileRef first = cache.resolve(zip);
            long modified = zip.lastModified();
            writeZip(zip, new String[]{"payload.log"}, new String[]{LOG_LINE + "2026-11-25 12:00:01 INFO t u2 {c}-new\r\n"});
            assertTrue(zip.setLastModified(modified + 2000));
            LogFileRef second = cache.resolve(zip);

            assertEquals(first.dataFile, second.dataFile);
            assertNotEquals(first.fingerprint, second.fingerprint);
            assertTrue(new String(Files.readAllBytes(second.dataFile.toPath()), StandardCharsets.UTF_8).contains("new"));
        } finally {
            cache.close();
        }
    }

    @Test
    void testZipSlipEntryCannotEscapeCache() throws Exception {
        File zip = writeZip("history.zip", new String[]{"../../escaped.log"}, new String[]{LOG_LINE});
        File escaped = new File(dir.getParentFile(), "escaped.log");
        ZipLogFileCache cache = new ZipLogFileCache();
        try {
            LogFileRef ref = cache.resolve(zip);
            assertEquals("../../escaped.log", ref.entryName);
            assertTrue(ref.dataFile.getAbsolutePath().contains("logpicker-zip-cache"));
            assertFalse(escaped.exists(), "Entry路径不能用于输出文件路径");
        } finally {
            cache.close();
        }
    }

    @Test
    void testMultipleEntriesWithoutMatchingNameAreRejected() throws Exception {
        File zip = writeZip("history.zip", new String[]{"one.log", "two.log"}, new String[]{LOG_LINE, LOG_LINE});
        ZipLogFileCache cache = new ZipLogFileCache();
        try {
            LogException error = assertThrows(LogException.class, () -> cache.resolve(zip));
            assertTrue(error.getMessage().contains("多个文件"));
        } finally {
            cache.close();
        }
    }

    @Test
    void testConcurrentResolveExtractsOnlyOnce() throws Exception {
        File zip = writeZip("history.zip", new String[]{"payload.log"}, new String[]{LOG_LINE});
        ZipLogFileCache cache = new ZipLogFileCache();
        ExecutorService executor = Executors.newFixedThreadPool(8);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<LogFileRef>> futures = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                futures.add(executor.submit(() -> {
                    start.await();
                    return cache.resolve(zip);
                }));
            }
            start.countDown();
            File dataFile = futures.get(0).get().dataFile;
            for (Future<LogFileRef> future : futures) {
                assertEquals(dataFile, future.get().dataFile, "并发请求应复用同一次解压结果");
            }
            assertEquals(LOG_LINE, new String(Files.readAllBytes(dataFile.toPath()), StandardCharsets.UTF_8));
        } finally {
            executor.shutdownNow();
            cache.close();
        }
    }

    @Test
    void testIndexIdentityDoesNotDependOnTemporaryPath() throws Exception {
        File zip = writeZip("history.zip", new String[]{"payload.log"}, new String[]{LOG_LINE});
        LogCollectConfig config = new LogCollectConfig(LINE_REGEX, "^TAG-(?<key>.+?)-(?<value>.*)", TIME_FORMAT)
                .withLogCharset("UTF-8");
        File firstData;
        try (ZipLogFileCache cache = new ZipLogFileCache()) {
            LogFileRef ref = cache.resolve(zip);
            firstData = ref.dataFile;
            LogIndexService indexService = new LogIndexService(config, new RangeService(config));
            LogIndexes scanned = indexService.updateAndGetIndexes(msg -> { }, ref.dataFile,
                    ref.sourceFile, ref.entryName, ref.fingerprint);
            assertEquals(ref.dataFile.length(), scanned.scannedBytes);
        }

        File secondData;
        try (ZipLogFileCache cache = new ZipLogFileCache()) {
            LogFileRef ref = cache.resolve(zip);
            secondData = ref.dataFile;
            assertNotEquals(firstData, secondData, "新缓存实例应使用不同临时路径");
            LogIndexes restored = LogIndexes.restore(config, ref.dataFile, ref.sourceFile,
                    ref.entryName, ref.fingerprint);
            assertNotNull(restored, "临时路径变化后仍应恢复同一份磁盘索引");
            assertEquals(ref.dataFile.length(), restored.scannedBytes);
            String base = DiskIndexStore.getIndexBaseName(config, ref.dataFile, ref.sourceFile, ref.entryName);
            File meta = new File(DiskIndexStore.getIndexDir(config, zip), base + ".meta");
            assertTrue(meta.isFile(), "ZIP索引应落在源日志目录");
            assertFalse(new File(firstData.getParentFile(), "logpicker-index").exists(), "索引不能落到临时解压目录");
        }
    }

    @Test
    void testChangedZipInvalidatesDiskIndex() throws Exception {
        File zip = writeZip("history.zip", new String[]{"payload.log"}, new String[]{LOG_LINE});
        LogCollectConfig config = new LogCollectConfig(LINE_REGEX, "^TAG-(?<key>.+?)-(?<value>.*)", TIME_FORMAT)
                .withLogCharset("UTF-8");
        try (ZipLogFileCache cache = new ZipLogFileCache()) {
            LogFileRef first = cache.resolve(zip);
            LogIndexService indexService = new LogIndexService(config, new RangeService(config));
            indexService.updateAndGetIndexes(msg -> { }, first.dataFile, first.sourceFile,
                    first.entryName, first.fingerprint);

            writeZip(zip, new String[]{"payload.log"}, new String[]{LOG_LINE.replace("zip-content", "other-data")});
            LogFileRef changed = cache.resolve(zip);
            assertNotEquals(first.fingerprint, changed.fingerprint);
            assertEquals(first.dataFile.length(), changed.dataFile.length(), "测试应保持解压后长度一致");
            assertEquals(new String(Files.readAllBytes(first.dataFile.toPath()), StandardCharsets.UTF_8)
                            .split("\\r\\n")[0],
                    new String(Files.readAllBytes(changed.dataFile.toPath()), StandardCharsets.UTF_8).split("\\r\\n")[0],
                    "测试应保持首行一致");
            assertNull(LogIndexes.restore(config, changed.dataFile, changed.sourceFile,
                    changed.entryName, changed.fingerprint), "同路径同长度但内容变化的ZIP不能复用旧索引");
        }
    }

    @Test
    void testConfiguredDirectoryAndRetentionCleanup() throws Exception {
        File tempDir = new File(dir, "configured-temp");
        File zip = writeZip("history.zip", new String[]{"payload.log"}, new String[]{LOG_LINE});
        File dataFile;
        try (ZipLogFileCache cache = new ZipLogFileCache(tempDir, 60_000L)) {
            LogFileRef ref = cache.resolve(zip);
            dataFile = ref.dataFile;
            assertTrue(dataFile.toPath().startsWith(tempDir.toPath().resolve("logpicker-zip-cache")));
            File marker = new File(dataFile.getParentFile(), dataFile.getName() + ".meta");
            assertTrue(dataFile.setLastModified(System.currentTimeMillis() - 120_000L));
            assertTrue(marker.setLastModified(System.currentTimeMillis() - 120_000L));
            File fresh = new File(dataFile.getParentFile(), "fresh.log");
            assertTrue(fresh.createNewFile());

            cache.sweepStale();

            assertFalse(dataFile.exists(), "超过配置保留时间的解压文件应删除");
            assertFalse(marker.exists(), "过期marker应一并删除");
            assertTrue(fresh.exists(), "未超过保留时间的文件应保留");
        }
    }

    @Test
    void testDeadInstanceCacheDirectoryIsSwept() throws Exception {
        File tempDir = new File(dir, "shared-temp");
        File zip = writeZip("history.zip", new String[]{"payload.log"}, new String[]{LOG_LINE});
        try (ZipLogFileCache cache = new ZipLogFileCache(tempDir, 60_000L)) {
            File baseDir = new File(tempDir, "logpicker-zip-cache");
            File deadDir = new File(baseDir, "dead-instance");
            File deadFile = new File(deadDir, "old.log");
            assertTrue(deadDir.mkdirs());
            assertTrue(deadFile.createNewFile());
            long old = System.currentTimeMillis() - 2 * 3_600_000L;
            assertTrue(deadFile.setLastModified(old));
            assertTrue(deadDir.setLastModified(old));
            File aliveDir = new File(baseDir, "alive-instance");
            File aliveFile = new File(aliveDir, "old.log");
            File aliveFresh = new File(aliveDir, "fresh.log");
            assertTrue(aliveDir.mkdirs());
            assertTrue(aliveFile.createNewFile());
            assertTrue(aliveFile.setLastModified(old));
            assertTrue(aliveDir.setLastModified(old));
            assertTrue(aliveFresh.createNewFile());
            cache.resolve(zip);

            cache.sweepStale();

            assertFalse(deadDir.exists(), "死亡实例的ZIP解压缓存目录应被其他实例回收");
            assertTrue(aliveDir.exists(), "仍有新鲜文件的实例目录不应误删");
            assertTrue(cache.getBaseDir().isDirectory());
        }
    }

    @Test
    void testNonPositiveRetentionIsRejected() {
        assertThrows(LogException.class, () -> new ZipLogFileCache(dir, 0));
    }

    private File writeZip(File file, String[] entryNames, String[] contents) throws Exception {
        try (ZipOutputStream output = new ZipOutputStream(Files.newOutputStream(file.toPath()))) {
            for (int i = 0; i < entryNames.length; i++) {
                output.putNextEntry(new ZipEntry(entryNames[i]));
                output.write(contents[i].getBytes(StandardCharsets.UTF_8));
                output.closeEntry();
            }
        }
        return file;
    }

    private File writeZip(String name, String[] entryNames, String[] contents) throws Exception {
        return writeZip(new File(dir, name), entryNames, contents);
    }

}
