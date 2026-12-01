package com.soybeany.log.collector.query.data;

import com.soybeany.log.core.model.LogException;
import com.soybeany.log.core.model.LogPack;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.OutputStream;
import java.util.List;

/**
 * 查询结果与跨页状态的序列化工具：写入先落临时文件再原子替换，避免读到半写文件
 */
public class QueryResultFiles {

    static final int PACKS_MAGIC = 0x4C504B32;

    private QueryResultFiles() {
    }

    /**
     * 写入页面结果列表：记录区支持顺序读取，尾部偏移表支持按记录随机读取
     */
    public static void writePacks(File file, List<LogPack> packs) {
        File temp = QueryTempFileStore.tempOf(file);
        long[] offsets = new long[packs.size()];
        try (CountingOutputStream counter = new CountingOutputStream(new BufferedOutputStream(new FileOutputStream(temp)));
             DataOutputStream out = new DataOutputStream(counter)) {
            out.writeInt(PACKS_MAGIC);
            out.writeInt(packs.size());
            for (int i = 0; i < packs.size(); i++) {
                offsets[i] = counter.getWritten();
                byte[] packed = pack(packs.get(i));
                out.writeInt(packed.length);
                out.write(packed);
            }
            long tableStart = counter.getWritten();
            for (long offset : offsets) {
                out.writeLong(offset);
            }
            out.writeLong(tableStart);
            out.writeInt(PACKS_MAGIC);
        } catch (IOException e) {
            throw new LogException("查询结果写入临时文件异常:" + e.getMessage());
        }
        moveToTarget(temp, file);
    }

    public static void writeState(File file, QueryResultState state) {
        writeObject(file, state, "跨页状态");
    }

    public static QueryResultState readState(File file) {
        return readObject(file, "跨页状态");
    }

    public static void writePage(File file, QueryResultState state) {
        writeObject(file, state, "查询页面");
    }

    public static QueryResultState readPage(File file) {
        return readObject(file, "查询页面");
    }

    public static void touch(File file) {
        file.setLastModified(System.currentTimeMillis());
    }

    /**
     * 打开读取流，并顺带刷新文件的最后访问时间供清扫判断
     */
    static ObjectInputStream newInputStream(File file) throws IOException {
        touch(file);
        FileInputStream input = new FileInputStream(file);
        try {
            return new ObjectInputStream(new BufferedInputStream(input));
        } catch (IOException | RuntimeException e) {
            try {
                input.close();
            } catch (IOException closeError) {
                e.addSuppressed(closeError);
            }
            throw e;
        }
    }

    // ********************内部方法********************

    private static void writeObject(File file, QueryResultState state, String desc) {
        File temp = QueryTempFileStore.tempOf(file);
        try (ObjectOutputStream out = newObjectOutputStream(temp)) {
            out.writeObject(state);
        } catch (IOException e) {
            throw new LogException(desc + "写入临时文件异常:" + e.getMessage());
        }
        moveToTarget(temp, file);
    }

    private static QueryResultState readObject(File file, String desc) {
        try (ObjectInputStream in = newInputStream(file)) {
            return (QueryResultState) in.readObject();
        } catch (Exception e) {
            throw new LogException(desc + "临时文件读取异常:" + e.getMessage());
        }
    }

    private static ObjectOutputStream newObjectOutputStream(File file) throws IOException {
        return new ObjectOutputStream(new BufferedOutputStream(new FileOutputStream(file)));
    }

    static byte[] pack(LogPack logPack) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(logPack);
        }
        return bytes.toByteArray();
    }

    static LogPack unpack(byte[] packed) {
        try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(packed))) {
            return (LogPack) in.readObject();
        } catch (Exception e) {
            throw new LogException("查询结果临时文件记录解析异常:" + e.getMessage());
        }
    }

    private static void moveToTarget(File temp, File target) {
        try {
            QueryTempFileStore.moveAtomically(temp, target);
        } catch (IOException e) {
            throw new LogException("查询结果临时文件替换异常:" + e.getMessage());
        }
    }

    private static class CountingOutputStream extends FilterOutputStream {

        private long written;

        private CountingOutputStream(OutputStream out) {
            super(out);
        }

        @Override
        public void write(int b) throws IOException {
            out.write(b);
            written++;
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            out.write(b, off, len);
            written += len;
        }

        private long getWritten() {
            return written;
        }

    }

}
