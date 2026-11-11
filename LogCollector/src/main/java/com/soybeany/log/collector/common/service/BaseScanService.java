package com.soybeany.log.collector.common.service;

import com.soybeany.config.BDCipherUtils;
import com.soybeany.log.collector.common.data.BaseUnit;
import com.soybeany.log.collector.common.data.LogCollectConfig;
import com.soybeany.log.collector.common.data.LogIndexes;
import com.soybeany.log.collector.common.model.MsgRecorder;
import com.soybeany.log.collector.common.model.loader.ILogLineLoader;
import com.soybeany.log.collector.common.model.loader.LogPackLoader;
import com.soybeany.log.collector.common.model.loader.SimpleLogLineLoader;
import com.soybeany.log.core.model.LogException;
import com.soybeany.log.core.model.LogPack;
import com.soybeany.util.cache.IDataHolder;

import java.io.File;
import java.io.IOException;

/**
 * @author Soybeany
 * @date 2022/4/22
 */
public abstract class BaseScanService<Unit extends BaseUnit> implements IUnitHandler<Unit> {

    protected final LogCollectConfig logCollectConfig;

    protected BaseScanService(LogCollectConfig logCollectConfig) {
        this.logCollectConfig = logCollectConfig;
    }

    protected Unit updateAndGetUnit(String unitDesc, MsgRecorder recorder, IDataHolder<Unit> unitHolder, File file) throws IOException {
        // 得到索引
        Unit unit = getUnit(unitDesc, recorder, unitHolder, file);
        try {
            unit.lock.lock();
            long startByte = unit.scannedBytes;
            // 若索引已是最新，则不再更新
            if (file.length() == startByte) {
                recorder.write("“" + file.getName() + "”的" + unitDesc + "不需更新(" + startByte + ")");
                return unit;
            }
            // 更新索引
            long startTime = System.currentTimeMillis();
            long readPointer;
            try (SimpleLogLineLoader lineLoader = new SimpleLogLineLoader(unit.logFile, logCollectConfig.logCharset, logCollectConfig.lineParsePattern, logCollectConfig.tagParsePattern, logCollectConfig.lineTimeFormatter);
                 LogPackLoader<ILogLineLoader> packLoader = new LogPackLoader<>(lineLoader, logCollectConfig.noUidPlaceholder, logCollectConfig.maxLinesPerResultWithNoUid, unit.uidTempMap)) {
                lineLoader.resetTo(startByte, null); // 因为不会有旧数据，理论上这里不会null异常
                packLoader.setListener(holder -> onHandleLogLine(unit, holder));
                LogPack logPack;
                while (null != (logPack = packLoader.loadNextCompleteLogPack())) {
                    onHandleLogPack(unit, logPack);
                }
                readPointer = lineLoader.getReadPointer();
            }
            // 扫描完成后将增量归并进磁盘索引，随后释放增量内存。
            // flush成功才推进扫描进度；失败则保持原进度，下次扫描重扫重试(索引写入幂等)，避免数据对查询不可见
            if (unit instanceof LogIndexes) {
                LogIndexes indexes = (LogIndexes) unit;
                try {
                    indexes.store.flush(readPointer, indexes.firstLineText, unit.uidTempMap);
                    unit.scannedBytes = readPointer;
                } catch (Exception e) {
                    recorder.write("“" + file.getName() + "”的" + unitDesc + "写入磁盘索引失败，本次扫描进度不提交:" + e.getMessage());
                }
            } else {
                unit.scannedBytes = readPointer;
            }
            long spendTime = System.currentTimeMillis() - startTime;
            recorder.write("“" + file.getName() + "”的" + unitDesc + "已更新(" + startByte + "~" + unit.scannedBytes + ")，耗时" + spendTime + "ms");
            return unit;
        } finally {
            unit.lock.unlock();
        }
    }

    // ***********************内部方法****************************

    /**
     * synchronized保证同一文件的并发查询不会各自创建索引（避免范围重复），也避免并发写同一快照
     */
    private synchronized Unit getUnit(String unitDesc, MsgRecorder recorder, IDataHolder<Unit> unitHolder, File file) {
        String unitKey = getUnitKey(file);
        Unit unit = null != unitHolder ? unitHolder.get(unitKey) : null;
        try {
            if (null != unit) {
                unit.check(logCollectConfig);
                return unit;
            }
        } catch (LogException e) {
            recorder.write("重新创建“" + file.getName() + "”的" + unitDesc + "(" + e.getMessage() + ")");
        }
        // 尝试从磁盘索引恢复，避免全量扫描
        Unit snapshotUnit = onLoadSnapshot(logCollectConfig, file);
        if (null != snapshotUnit) {
            recorder.write("“" + file.getName() + "”的" + unitDesc + "已从磁盘索引恢复(扫描位置:" + snapshotUnit.scannedBytes + ")");
            unit = snapshotUnit;
        }
        if (null == unit) {
            unit = onGetNewUnit(logCollectConfig, file);
        }
        if (null != unitHolder) {
            unitHolder.put(unitKey, unit, logCollectConfig.indexRetainSec);
        }
        return unit;
    }

    /**
     * 从磁盘快照恢复unit，仅支持快照的子类覆写，默认返回null
     */
    protected Unit onLoadSnapshot(LogCollectConfig config, File file) {
        return null;
    }

    /**
     * 单元的缓存key(日志文件绝对路径的md5)，刷新与查询路径共用
     */
    public static String getUnitKey(File logFile) {
        try {
            return BDCipherUtils.calculateMd5(logFile.getAbsolutePath());
        } catch (Exception e) {
            throw new LogException(e);
        }
    }

}
