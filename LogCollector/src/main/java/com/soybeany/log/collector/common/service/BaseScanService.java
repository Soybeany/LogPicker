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
import java.nio.file.Files;
import java.nio.file.attribute.BasicFileAttributes;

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
            Object fileKeyBefore = fileKeyOf(file);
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
            // 扫描期间日志发生滚动(重命名并新建同名文件)时，已打开的句柄读到的仍是旧内容，
            // 不能把旧内容的扫描进度写进新文件的索引；丢弃本次结果，等下次刷新重建
            if (isFileReplaced(file, fileKeyBefore, readPointer)) {
                recorder.write("“" + file.getName() + "”在扫描期间发生滚动，本次扫描结果丢弃，等待下次刷新");
                return unit;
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
     * 判断扫描期间日志文件是否被滚动替换。<br/>
     * 判据一：文件长度小于本次读到的位置(滚动后新建的同名文件通常远小于旧文件)；<br/>
     * 判据二：fileKey(inode/文件索引)变化——rename本身不改变fileKey，
     * 但"删除后新建同名文件"会产生新fileKey；不支持fileKey的文件系统退化为仅用判据一
     */
    private static boolean isFileReplaced(File file, Object fileKeyBefore, long readPointer) {
        if (file.length() < readPointer) {
            return true;
        }
        Object fileKeyAfter = fileKeyOf(file);
        return null != fileKeyBefore && null != fileKeyAfter && !fileKeyBefore.equals(fileKeyAfter);
    }

    private static Object fileKeyOf(File file) {
        try {
            return Files.readAttributes(file.toPath(), BasicFileAttributes.class).fileKey();
        } catch (Exception e) {
            return null;
        }
    }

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
