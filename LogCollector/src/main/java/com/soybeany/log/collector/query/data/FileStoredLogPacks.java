package com.soybeany.log.collector.query.data;

import com.soybeany.log.core.model.LogException;
import com.soybeany.log.core.model.LogPack;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.RandomAccessFile;
import java.util.AbstractList;
import java.util.Iterator;
import java.util.NoSuchElementException;

/**
 * 以临时文件承载的查询结果列表：顺序导出流式读取，随机访问通过尾部偏移表直接定位记录。<br/>
 * 不可变列表，仅支持遍历与只读操作
 */
public class FileStoredLogPacks extends AbstractList<LogPack> {

    private final File file;
    private final int count;
    private volatile long[] offsets;

    public FileStoredLogPacks(File file, int count) {
        this.file = file;
        this.count = count;
    }

    @Override
    public LogPack get(int index) {
        checkIndex(index);
        long offset = getOffsets()[index];
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            QueryResultFiles.touch(file);
            raf.seek(offset);
            return readRecord(raf);
        } catch (LogException e) {
            throw e;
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

    private long[] getOffsets() {
        long[] current = offsets;
        if (null != current) {
            return current;
        }
        long[] loaded = loadOffsets();
        offsets = loaded;
        return loaded;
    }

    private long[] loadOffsets() {
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            QueryResultFiles.touch(file);
            verifyHeader(raf);
            raf.seek(raf.length() - 12);
            long tableStart = raf.readLong();
            if (raf.readInt() != QueryResultFiles.PACKS_MAGIC) {
                throw new LogException("查询结果临时文件尾部校验失败");
            }
            raf.seek(tableStart);
            long[] loaded = new long[count];
            for (int i = 0; i < count; i++) {
                loaded[i] = raf.readLong();
            }
            return loaded;
        } catch (LogException e) {
            throw e;
        } catch (Exception e) {
            throw new LogException("查询结果临时文件索引读取异常:" + e.getMessage());
        }
    }

    private void verifyHeader(RandomAccessFile raf) throws IOException {
        if (raf.length() < 20 || raf.readInt() != QueryResultFiles.PACKS_MAGIC || raf.readInt() != count) {
            throw new LogException("查询结果临时文件格式或记录数不匹配");
        }
    }

    private static LogPack readRecord(RandomAccessFile raf) throws IOException {
        int length = raf.readInt();
        byte[] packed = new byte[length];
        raf.readFully(packed);
        return QueryResultFiles.unpack(packed);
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

        private final RandomAccessFile raf;
        private int index = 0;
        private boolean closed;

        private StreamingIterator() {
            RandomAccessFile openedFile = null;
            try {
                openedFile = new RandomAccessFile(file, "r");
                QueryResultFiles.touch(file);
                verifyHeader(openedFile);
                this.raf = openedFile;
            } catch (Exception e) {
                FileStoredLogPacks.closeQuietly(openedFile);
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
                LogPack pack = readRecord(raf);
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
            FileStoredLogPacks.closeQuietly(raf);
        }

        private void closeQuietly() {
            try {
                close();
            } catch (Exception ignored) {
                // 忽略
            }
        }

    }

    private static void closeQuietly(RandomAccessFile raf) {
        if (null == raf) {
            return;
        }
        try {
            raf.close();
        } catch (IOException ignored) {
            // 关闭失败可忽略
        }
    }

}
