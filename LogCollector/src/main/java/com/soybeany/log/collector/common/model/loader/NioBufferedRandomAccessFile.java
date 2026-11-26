package com.soybeany.log.collector.common.model.loader;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;

/**
 * 基于NIO FileChannel的带缓冲顺序读取器，替代bdlib的BufferedRandomAccessFile。<br/>
 * 采用NIO打开的文件句柄在Windows下携带FILE_SHARE_DELETE，日志框架(logback等)
 * 可以在扫描/查询期间正常重命名滚动文件；而java.io.RandomAccessFile
 * 仅以FILE_SHARE_READ|WRITE打开，会阻止rename。<br/>
 * 自行维护缓冲与逻辑指针，不依赖JDK内部readLine实现，兼容JDK 25+。
 */
public class NioBufferedRandomAccessFile implements Closeable {

    private static final int BUFFER_SIZE = 64 * 1024;

    private final FileChannel channel;
    // 通过Buffer调用limit/clear，确保JDK9+编译的字节码仍可在JDK8运行
    private final ByteBuffer buffer = ByteBuffer.allocate(BUFFER_SIZE);
    /**
     * 逻辑读指针
     */
    private long pointer;
    /**
     * 缓冲区首字节对应的文件偏移，-1表示缓冲无效
     */
    private long bufferStart = -1;
    /**
     * 缓冲区中的有效字节数
     */
    private int bufferLimit;

    public NioBufferedRandomAccessFile(File file) throws IOException {
        this.channel = FileChannel.open(file.toPath(), StandardOpenOption.READ);
        ((Buffer) this.buffer).limit(0);
    }

    public long getFilePointer() {
        return pointer;
    }

    public void seek(long position) throws IOException {
        if (position < 0) {
            throw new IOException("不支持负的文件偏移:" + position);
        }
        // 目标仍落在当前缓冲区内时，仅移动逻辑指针，避免重复IO
        if (bufferStart >= 0 && position >= bufferStart && position < bufferStart + bufferLimit) {
            pointer = position;
            return;
        }
        pointer = position;
        bufferStart = -1;
        bufferLimit = 0;
        ((Buffer) buffer).limit(0);
    }

    /**
     * @return 0~255的单个字节，到达文件末尾时返回-1
     */
    public int read() throws IOException {
        if (bufferStart < 0 || pointer < bufferStart || pointer >= bufferStart + bufferLimit) {
            if (!fill()) {
                return -1;
            }
        }
        int value = buffer.get((int) (pointer - bufferStart)) & 0xFF;
        pointer++;
        return value;
    }

    @Override
    public void close() throws IOException {
        channel.close();
    }

    // ********************内部方法********************

    /**
     * 使用positional read填充缓冲区，不改变channel自身的position
     */
    private boolean fill() throws IOException {
        bufferStart = pointer;
        ((Buffer) buffer).clear();
        int count = channel.read(buffer, pointer);
        ((Buffer) buffer).limit(Math.max(0, count));
        bufferLimit = Math.max(0, count);
        return count > 0;
    }

}
