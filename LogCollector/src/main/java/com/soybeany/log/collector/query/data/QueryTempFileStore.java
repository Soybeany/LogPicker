package com.soybeany.log.collector.query.data;

import com.soybeany.log.core.model.LogPack;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.UUID;

/**
 * 查询结果的临时文件存储目录：每个服务实例独占一个UUID子目录，<br/>
 * 支持按最后访问时间清扫过期文件、清理已死亡实例遗留的孤儿目录，<br/>
 * 服务关闭(或JVM正常退出)时清理整个目录
 */
public class QueryTempFileStore implements Closeable {

    /**
     * 孤儿目录的兜底判定阈值(1小时)：目录最后修改时间早于该时长且不属于当前实例，视为死亡实例残留
     */
    private static final long MIN_ORPHAN_STALE_MS = 60 * 60 * 1000L;

    private final File baseDir;
    private final File dir;
    /**
     * 孤儿目录判定阈值取max(兜底值, 3倍结果文件过期阈值)，避免误删长会话中仍活跃实例的目录
     */
    private final long orphanStaleMs;
    private final Thread shutdownHook;

    public QueryTempFileStore(long resultStaleMs) {
        this(new File(System.getProperty("java.io.tmpdir"), "logpicker-query"), resultStaleMs);
    }

    /**
     * 显式指定存储目录
     */
    public QueryTempFileStore(File baseDir, long resultStaleMs) {
        this.baseDir = baseDir;
        this.orphanStaleMs = Math.max(MIN_ORPHAN_STALE_MS, 3 * resultStaleMs);
        this.dir = new File(baseDir, UUID.randomUUID().toString());
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IllegalStateException("无法创建查询临时目录:" + dir.getAbsolutePath());
        }
        this.shutdownHook = new Thread(this::deleteOwnDirQuietly, "logpicker-query-temp-clean");
        Runtime.getRuntime().addShutdownHook(shutdownHook);
    }

    // ********************公开方法********************

    /**
     * 获取指定名称的临时文件(不保证已存在)
     */
    public File getFile(String name) {
        return new File(dir, name);
    }

    /**
     * 清扫两类过期文件：<br/>
     * 1.本实例目录内最后访问时间早于阈值的过期文件；<br/>
     * 2.基目录下其他实例遗留、超过孤儿判定阈值的目录(实例崩溃/被强杀时无法自行清理)
     */
    public void sweep(long staleThresholdMs) {
        sweepOwnFiles(staleThresholdMs);
        sweepOrphanDirs();
    }

    @Override
    public void close() {
        deleteOwnDirQuietly();
        try {
            Runtime.getRuntime().removeShutdownHook(shutdownHook);
        } catch (IllegalStateException | SecurityException ignored) {
            // JVM已在退出流程中，钩子即将执行，无需移除
        }
    }

    // ********************测试可见*******************

    File getDir() {
        return dir;
    }

    File getBaseDir() {
        return baseDir;
    }

    // ********************内部方法********************

    private void sweepOwnFiles(long staleThresholdMs) {
        File[] files = dir.listFiles();
        if (null == files) {
            return;
        }
        long deadline = System.currentTimeMillis() - staleThresholdMs;
        for (File file : files) {
            if (file.isFile() && file.lastModified() < deadline) {
                deleteQuietly(file);
            }
        }
    }

    private void sweepOrphanDirs() {
        File[] candidates = baseDir.listFiles(File::isDirectory);
        if (null == candidates) {
            return;
        }
        long deadline = System.currentTimeMillis() - orphanStaleMs;
        for (File candidate : candidates) {
            if (!candidate.equals(dir) && candidate.lastModified() < deadline) {
                deleteRecursively(candidate);
            }
        }
    }

    private void deleteOwnDirQuietly() {
        deleteRecursively(dir);
    }

    private static void deleteQuietly(File file) {
        try {
            Files.deleteIfExists(file.toPath());
        } catch (IOException ignored) {
            // 删除失败留给下次清扫
        }
    }

    private static void deleteRecursively(File file) {
        File[] children = file.listFiles();
        if (null != children) {
            for (File child : children) {
                deleteRecursively(child);
            }
        }
        deleteQuietly(file);
    }

    /**
     * 供QueryResultFiles写入时使用的临时文件命名
     */
    static File tempOf(File target) {
        return new File(target.getParentFile(), target.getName() + ".tmp-" + UUID.randomUUID());
    }

    static void moveAtomically(File source, File target) throws IOException {
        try {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            // 部分文件系统不支持原子移动，降级为普通替换
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }

}
