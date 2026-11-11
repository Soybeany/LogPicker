package com.soybeany.log.collector.query.data;

import com.soybeany.log.core.model.LogException;
import com.soybeany.log.core.model.LogPack;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.util.List;
import java.util.Map;

/**
 * 查询结果与跨页状态的序列化工具：写入先落临时文件再原子替换，避免读到半写文件
 */
public class QueryResultFiles {

    private QueryResultFiles() {
    }

    /**
     * 写入页面结果列表，格式：记录数 + LogPack序列化记录
     */
    public static void writePacks(File file, List<LogPack> packs) {
        File temp = QueryTempFileStore.tempOf(file);
        try (ObjectOutputStream out = newObjectOutputStream(temp)) {
            out.writeInt(packs.size());
            for (LogPack pack : packs) {
                out.writeObject(pack);
            }
        } catch (IOException e) {
            throw new LogException("查询结果写入临时文件异常:" + e.getMessage());
        }
        moveToTarget(temp, file);
    }

    /**
     * 写入跨页残留状态：未使用结果列表 + 未组装完成的临时包
     */
    public static void writeState(File file, List<LogPack> unusedResults, Map<String, LogPack> uidTempMap) {
        File temp = QueryTempFileStore.tempOf(file);
        try (ObjectOutputStream out = newObjectOutputStream(temp)) {
            out.writeObject(unusedResults);
            out.writeObject(uidTempMap);
        } catch (IOException e) {
            throw new LogException("跨页状态写入临时文件异常:" + e.getMessage());
        }
        moveToTarget(temp, file);
    }

    /**
     * 读取跨页残留状态并填充到入参容器(容器须为空或可清空复用)
     */
    @SuppressWarnings("unchecked")
    public static void readState(File file, List<LogPack> unusedResults, Map<String, LogPack> uidTempMap) {
        try (ObjectInputStream in = newInputStream(file)) {
            List<LogPack> unused = (List<LogPack>) in.readObject();
            Map<String, LogPack> uidTemp = (Map<String, LogPack>) in.readObject();
            unusedResults.clear();
            unusedResults.addAll(unused);
            uidTempMap.clear();
            uidTempMap.putAll(uidTemp);
        } catch (Exception e) {
            throw new LogException("跨页状态临时文件读取异常:" + e.getMessage());
        }
    }

    /**
     * 打开读取流，并顺带刷新文件的最后访问时间供清扫判断
     */
    static ObjectInputStream newInputStream(File file) throws IOException {
        file.setLastModified(System.currentTimeMillis());
        return new ObjectInputStream(new BufferedInputStream(new FileInputStream(file)));
    }

    // ********************内部方法********************

    private static ObjectOutputStream newObjectOutputStream(File file) throws IOException {
        return new ObjectOutputStream(new BufferedOutputStream(new FileOutputStream(file)));
    }

    private static void moveToTarget(File temp, File target) {
        try {
            QueryTempFileStore.moveAtomically(temp, target);
        } catch (IOException e) {
            throw new LogException("查询结果临时文件替换异常:" + e.getMessage());
        }
    }

}
