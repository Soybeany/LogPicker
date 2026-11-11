package com.soybeany.log.collector.query.data;

import com.soybeany.log.core.model.LogException;
import com.soybeany.log.core.model.LogPack;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.util.AbstractList;
import java.util.Iterator;
import java.util.NoSuchElementException;

/**
 * 以临时文件承载的查询结果列表：序列化后内存不驻留，导出时按需流式反序列化。<br/>
 * 不可变列表，仅支持遍历与只读操作，迭代期间每次next只解码一条记录
 */
public class FileStoredLogPacks extends AbstractList<LogPack> {

    private final File file;
    private final int count;

    public FileStoredLogPacks(File file, int count) {
        this.file = file;
        this.count = count;
    }

    @Override
    public LogPack get(int index) {
        checkIndex(index);
        try (ObjectInputStream in = QueryResultFiles.newInputStream(file)) {
            in.readInt(); // 头部记录数
            for (int i = 0; i < index; i++) {
                in.readObject();
            }
            return (LogPack) in.readObject();
        } catch (Exception e) {
            throw new LogException("查询结果临时文件读取异常:" + e.getMessage());
        }
    }

    @Override
    public int size() {
        return count;
    }

    @Override
    public Iterator<LogPack> iterator() {
        return new StreamingIterator();
    }

    private void checkIndex(int index) {
        if (index < 0 || index >= count) {
            throw new IndexOutOfBoundsException("index:" + index + ", size:" + count);
        }
    }

    // ********************内部类********************

    /**
     * 流式迭代器：打开一次文件流顺序读取，避免整页加载进内存；读完或异常时关闭流
     */
    private class StreamingIterator implements Iterator<LogPack>, Closeable {

        private final ObjectInputStream in;
        private int index = 0;
        private boolean closed;

        private StreamingIterator() {
            try {
                this.in = QueryResultFiles.newInputStream(file);
                in.readInt(); // 头部记录数
            } catch (IOException e) {
                throw new LogException("查询结果临时文件读取异常:" + e.getMessage());
            }
        }

        @Override
        public boolean hasNext() {
            return index < count;
        }

        @Override
        public LogPack next() {
            if (!hasNext()) {
                throw new NoSuchElementException();
            }
            try {
                LogPack pack = (LogPack) in.readObject();
                index++;
                if (!hasNext()) {
                    closeQuietly();
                }
                return pack;
            } catch (LogException e) {
                throw e;
            } catch (Exception e) {
                closeQuietly();
                throw new LogException("查询结果临时文件读取异常:" + e.getMessage());
            }
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            try {
                in.close();
            } catch (IOException ignored) {
                // 关闭失败可忽略
            }
        }

        private void closeQuietly() {
            try {
                close();
            } catch (Exception ignored) {
                // 忽略
            }
        }

    }

}
