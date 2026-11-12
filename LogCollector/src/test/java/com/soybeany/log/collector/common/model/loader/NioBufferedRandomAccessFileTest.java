package com.soybeany.log.collector.common.model.loader;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * NIO带缓冲读取器的单元测试
 */
class NioBufferedRandomAccessFileTest {

    @TempDir
    File dir;

    @Test
    void testSequentialReadAcrossBufferBoundary() throws Exception {
        byte[] data = new byte[150_000];
        for (int i = 0; i < data.length; i++) {
            data[i] = (byte) (i % 251);
        }
        File file = new File(dir, "data.bin");
        Files.write(file.toPath(), data);
        try (NioBufferedRandomAccessFile reader = new NioBufferedRandomAccessFile(file)) {
            for (int i = 0; i < data.length; i++) {
                assertEquals(data[i] & 0xFF, reader.read(), "位置" + i + "的字节应一致");
            }
            assertEquals(data.length, reader.getFilePointer(), "读完后指针应在文件末尾");
            assertEquals(-1, reader.read(), "文件末尾应返回-1");
        }
    }

    @Test
    void testSeekWithinAndAcrossBuffer() throws Exception {
        byte[] data = new byte[150_000];
        Arrays.fill(data, (byte) 7);
        data[70_000] = 42;
        File file = new File(dir, "seek.bin");
        Files.write(file.toPath(), data);
        try (NioBufferedRandomAccessFile reader = new NioBufferedRandomAccessFile(file)) {
            assertEquals(7, reader.read(), "首次读取应填充第一块缓冲");
            reader.seek(70_000); // 跨出当前缓冲
            assertEquals(70_000, reader.getFilePointer());
            assertEquals(42, reader.read());
            reader.seek(10); // 退回首块缓冲范围
            assertEquals(10, reader.getFilePointer());
            assertEquals(7, reader.read());
            reader.seek(0);
            assertEquals(7, reader.read());
        }
    }

    @Test
    void testRenameAllowedWhileOpen() throws Exception {
        File file = new File(dir, "rolling.log");
        Files.write(file.toPath(), "a\r\nb\r\n".getBytes(StandardCharsets.UTF_8));
        File renamed = new File(dir, "rolling-renamed.log");
        try (NioBufferedRandomAccessFile reader = new NioBufferedRandomAccessFile(file)) {
            assertEquals('a', reader.read());
            assertTrue(file.renameTo(renamed), "NIO句柄打开期间应允许日志框架重命名滚动文件");
            // 重命名后已打开的句柄仍可继续读取原内容
            assertEquals('\r', reader.read());
            assertEquals(2, reader.getFilePointer());
        }
    }

}
