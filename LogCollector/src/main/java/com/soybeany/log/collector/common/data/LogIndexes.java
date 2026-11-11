package com.soybeany.log.collector.common.data;

import com.soybeany.log.collector.common.service.DiskIndexStore;

import java.io.File;

/**
 * 索引单元：索引数据持久化在DiskIndexStore(磁盘)中，内存不保留索引数据，
 * 仅持有store引用、扫描进度与跨扫描的临时记录。
 *
 * @author Soybeany
 * @date 2021/1/14
 */
public class LogIndexes extends BaseUnit {

    /**
     * 磁盘索引存储
     */
    public final DiskIndexStore store;

    public LogIndexes(LogCollectConfig logCollectConfig, File logFile) {
        super(logCollectConfig, logFile);
        this.store = DiskIndexStore.createNew(logCollectConfig, logFile);
    }

    LogIndexes(LogCollectConfig logCollectConfig, File logFile, DiskIndexStore store, String firstLineText) {
        super(logCollectConfig, logFile, getConfigMd5(logCollectConfig), firstLineText);
        this.store = store;
    }

    /**
     * 从磁盘恢复索引单元，失效时返回null。<br/>
     * 首行文本复用store校验时读取的结果，避免重复IO
     */
    public static LogIndexes restore(LogCollectConfig logCollectConfig, File logFile) {
        DiskIndexStore.RestoreResult restored = DiskIndexStore.restore(logCollectConfig, logFile);
        if (null == restored) {
            return null;
        }
        LogIndexes indexes = new LogIndexes(logCollectConfig, logFile, restored.store, restored.firstLineText);
        indexes.scannedBytes = restored.store.getScannedBytes();
        indexes.uidTempMap.putAll(restored.store.getUidTempMap());
        return indexes;
    }

    public boolean hasUid(String uid) {
        return store.containUid(uid);
    }

}
