package com.soybeany.log.collector.query.data;

import com.soybeany.log.core.model.LogPack;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 查询结果的临时文件存储目录：每个服务实例独占一个UUID子目录，<br/>
 * 支持按最后访问时间清扫过期文件，服务关闭时清理整个目录
 */
public class QueryTempFileStore implements Closeable {

    private final File dir;

    public QueryTempFileStore() {
        File base = new File(System.getProperty("java.io.tmpdir"), "logpicker-query");
        this.dir = new File(base, UUID.randomUUID().toString());
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IllegalStateException("无法创建查询临时目录:" + dir.getAbsolutePath());
        }
    }

    /**
     * 获取指定名称的临时文件(不保证已存在)
     */
    public File getFile(String name) {
        return new File(dir, name);
    }

    /**
     * 清扫最后访问时间早于阈值的过期文件，阈值一般取resultRetainSec加少量冗余
     */
    public void sweep(long staleThresholdMs) {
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

    @Override
    public void close() {
        deleteRecursively(dir);
    }

    // ********************内部方法********************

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
