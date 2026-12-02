package com.soybeany.log.collector.query.service;

import com.soybeany.log.collector.common.data.LogCollectConfig;
import com.soybeany.log.collector.common.model.loader.LogPackLoader;
import com.soybeany.log.collector.common.model.loader.RangesLogLineLoader;
import com.soybeany.log.collector.common.service.RangeService;
import com.soybeany.log.collector.query.data.FileParam;
import com.soybeany.log.collector.query.data.QueryContext;
import com.soybeany.log.collector.query.data.QueryDiagnostics;
import com.soybeany.log.collector.query.data.QueryIndexes;
import com.soybeany.log.collector.query.data.QueryParam;
import com.soybeany.log.collector.query.data.QueryResult;
import com.soybeany.log.collector.query.exporter.LogExporter;
import com.soybeany.log.collector.query.factory.ModuleFactory;
import com.soybeany.log.collector.query.processor.LogFilter;
import com.soybeany.log.collector.query.provider.FileProvider;
import com.soybeany.log.core.model.FileRange;
import com.soybeany.log.core.model.LogException;
import com.soybeany.log.core.model.LogPack;
import com.soybeany.util.file.BdFileUtils;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.locks.Lock;

/**
 * @author Soybeany
 * @date 2021/1/5
 */
public class QueryService implements Closeable {

    private static final ThreadLocal<Long> READ_BYTES_LOCAL = new ThreadLocal<>();

    private final LogCollectConfig logCollectConfig;
    private final QueryResultService queryResultService;
    private final RangeService rangeService;

    public QueryService(LogCollectConfig logCollectConfig, FileProvider fileProvider, List<ModuleFactory> moduleFactories) {
        this.logCollectConfig = logCollectConfig;
        this.rangeService = new RangeService(logCollectConfig);
        this.queryResultService = new QueryResultService(logCollectConfig, fileProvider, moduleFactories, rangeService);
    }

    @Override
    public void close() throws IOException {
        queryResultService.close();
    }

    public <T> T simpleQuery(Map<String, String> param, LogExporter<T> logExporter) {
        return simpleQueryWithMultiValueParam(QueryParam.toMultiValueMap(param), logExporter);
    }

    public <T> T simpleQueryWithMultiValueParam(Map<String, String[]> param, LogExporter<T> logExporter) {
        long entryNanos = System.nanoTime();
        Lock resultLock = queryResultService.getResultLock(QueryParam.getResultId(param));
        if (null != resultLock) {
            resultLock.lock();
        }
        try {
            QueryResult result = queryResultService.getResult(param);
            try {
                result.lock();
                result.context.diagnostics.markRequestStart(entryNanos);
                AutoCloseable indexRetention = queryResultService.retainIndexFiles(result.context.logFileRefs.keySet());
                try {
                    if (null == result.logPacks) {
                        List<LogPack> formalLogPacks;
                        try {
                            READ_BYTES_LOCAL.set(0L);
                            result.startTimeRecord();
                            formalLogPacks = queryLogPacks(result);
                        } finally {
                            result.stopTimeRecord();
                            result.context.diagnostics.completeMidTiming();
                            READ_BYTES_LOCAL.remove();
                        }
                        queryResultService.savePage(result, formalLogPacks);
                        result.context.diagnostics.completeSaveTiming();
                    }
                } catch (Exception e) {
                    throw new LogException(e);
                } finally {
                    closeQuietly(indexRetention);
                    result.unlock();
                }
                return logExporter.export(result);
            } finally {
                queryResultService.releaseIndexes(result);
            }
        } finally {
            if (null != resultLock) {
                resultLock.unlock();
            }
        }
    }

    /**
     * 扫描当天日志文件的增量并写入磁盘索引(由用户或定时器触发)
     */
    public void refreshIndexes() {
        refreshIndexes(1);
    }

    /**
     * 扫描最近N天日志文件的增量并写入磁盘索引(由用户或定时器触发)。<br/>
     * 历史文件首次会全量建索引，此后每次刷新仅做增量检查(no-op成本极低)，<br/>
     * 窗口拉宽后可使跨天查询直接命中磁盘索引
     */
    public void refreshIndexes(int recentDays) {
        if (recentDays < 1) {
            throw new LogException("recentDays至少为1");
        }
        refreshIndexes(newRecentFileParam(recentDays));
    }

    /**
     * 扫描指定文件范围内的日志增量并写入磁盘索引(纯扫描，不含清扫)
     */
    public void refreshIndexes(FileParam param) {
        queryResultService.refreshIndexes(param);
    }

    /**
     * 清扫最近N天范围对应的过期临时文件(查询结果/分页状态)、窗口外索引与孤儿索引。<br/>
     * 与refreshIndexes相互独立，可分别投递到不同工作线程并行执行，<br/>
     * 使清扫节奏不被长扫描阻塞
     */
    public void sweepFiles(int recentDays) {
        if (recentDays < 1) {
            throw new LogException("recentDays至少为1");
        }
        queryResultService.sweepFiles(newRecentFileParam(recentDays));
    }

    /**
     * 清扫指定文件范围的过期临时文件、窗口外索引与孤儿索引文件(幂等，可重复调用)
     */
    public void sweepFiles(FileParam param) {
        queryResultService.sweepFiles(param);
    }

    // ********************内部方法********************

    private FileParam newRecentFileParam(int recentDays) {
        FileParam param = new FileParam();
        DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
        param.setFromTime(LocalDate.now().minusDays(recentDays - 1).atStartOfDay().format(formatter), false);
        param.setToTime(LocalDateTime.now().format(formatter), false);
        param.validateTime();
        return param;
    }

    private List<LogPack> queryLogPacks(QueryResult result) throws IOException {
        result.context.diagnostics.resetPageStats();
        queryResultService.restoreIndexes(result);
        List<LogPack> formalLogPacks = new LinkedList<>();
        boolean needMore;
        // 如果有未使用的结果，则直接使用
        needMore = popUnusedResults(result, formalLogPacks);
        // 创建可复用的加载器持有器，遇到相同file时不需重新创建
        Map<File, LogPackLoader<RangesLogLineLoader>> loaderMap = new HashMap<>();
        long startNanos = System.nanoTime();
        try {
            try {
                if (needMore) {
                    needMore = queryByUnfilteredUidSet(result, formalLogPacks, loaderMap);
                }
                if (needMore) {
                    Map<File, LogPackLoader<RangesLogLineLoader>> loaderMapForUid = new HashMap<>();
                    try {
                        needMore = queryByRanges(result, formalLogPacks, loaderMap, loaderMapForUid);
                    } finally {
                        // 释放加载器持有器
                        for (LogPackLoader<RangesLogLineLoader> loader : loaderMapForUid.values()) {
                            BdFileUtils.closeStream(loader);
                        }
                    }
                }
            } finally {
                result.context.diagnostics.recordMidStage("中.日志读取", System.nanoTime() - startNanos);
            }
        } finally {
            // 释放加载器持有器
            for (LogPackLoader<RangesLogLineLoader> loader : loaderMap.values()) {
                BdFileUtils.closeStream(loader);
            }
        }
        // 检测文件是否有变更
        result.context.indexesMap.values().forEach(indexes -> indexes.check(logCollectConfig));
        // 如果记录数不够，则继续遍历临时列表并弹出记录
        if (needMore) {
            popResultsFromUidMap(result, formalLogPacks);
        }
        // 返回结果
        startNanos = System.nanoTime();
        pagingAndSort(result, formalLogPacks);
        QueryDiagnostics diagnostics = result.context.diagnostics;
        diagnostics.setQueryBytes(READ_BYTES_LOCAL.get());
        diagnostics.setPageResult(formalLogPacks.size(), result.context.queryParam.getCountLimit(),
                null != result.nextId, result.context.unfilteredUidSet.size(), result.context.queryRanges.size(),
                result.context.queryRanges.values().stream().mapToInt(List::size).sum(),
                result.context.unusedFilteredResults.size(), result.context.uidTempMap.size());
        diagnostics.recordMidStage("中.结果整理", System.nanoTime() - startNanos);
        fillEndReason(result, formalLogPacks, diagnostics);
        return formalLogPacks;
    }

    /**
     * 无可用索引导致未执行搜索时，结束原因需与“已穷尽”区分开，避免把索引缺失误读成日志中无匹配内容
     */
    private void fillEndReason(QueryResult result, List<LogPack> formalLogPacks, QueryDiagnostics diagnostics) {
        if (!formalLogPacks.isEmpty()) {
            return;
        }
        int noIndex = diagnostics.countFilesWithoutIndex();
        if (noIndex > 0) {
            result.endReason = "无可用索引，已跳过" + noIndex + "个文件";
        }
    }

    private void closeQuietly(AutoCloseable closeable) {
        try {
            closeable.close();
        } catch (Exception ignored) {
            // 释放查询租约失败不影响结果
        }
    }

    private void popResultsFromUidMap(QueryResult result, List<LogPack> formalLogPacks) {
        Iterator<LogPack> iterator = result.context.uidTempMap.values().iterator();
        while (iterator.hasNext()) {
            LogPack logPack = iterator.next();
            iterator.remove();
            // 若已使用，或是被过滤，则继续遍历
            if (result.context.returnedUidSet.contains(logPack.uid)
                    || isFiltered(result.context, logPack)) {
                continue;
            }
            boolean needMore = addToFormalLogPacks(result, formalLogPacks, logPack);
            if (!needMore) {
                return;
            }
        }
    }

    private boolean queryByRanges(QueryResult result, List<LogPack> formalLogPacks, Map<File, LogPackLoader<RangesLogLineLoader>> loaderMap, Map<File, LogPackLoader<RangesLogLineLoader>> loaderMapForUid) throws IOException {
        boolean needMore = true;
        Iterator<Map.Entry<File, List<FileRange>>> iterator = result.context.queryRanges.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<File, List<FileRange>> entry = iterator.next();
            File file = entry.getKey();
            List<FileRange> ranges = entry.getValue();
            LogPackLoader<RangesLogLineLoader> loader = getLoader(result, loaderMap, file, result.context.uidTempMap, ranges);
            LogPack logPack;
            while (needMore && null != (logPack = loader.loadNextCompleteLogPack())) {
                result.context.diagnostics.loadedLogPack();
                if (isFiltered(result.context, logPack)) {
                    continue;
                }
                if (!logCollectConfig.noUidPlaceholder.equals(logPack.uid)) {
                    needMore = addResultsByUid(result, logPack.uid, formalLogPacks, loaderMapForUid, false);
                } else {
                    needMore = addToFormalLogPacks(result, formalLogPacks, logPack);
                }
            }
            RangesLogLineLoader rangesLogLineLoader = loader.getLogLineLoader();
            READ_BYTES_LOCAL.set(READ_BYTES_LOCAL.get() + rangesLogLineLoader.getReadBytes());
            long readPointer = rangesLogLineLoader.getReadPointer();
            // 使用已查询到的字节，再次进行范围合并
            List<FileRange> nextRange = Collections.singletonList(new FileRange(readPointer, Long.MAX_VALUE));
            List<FileRange> newRanges = rangeService.intersect(Arrays.asList(ranges, nextRange));
            // 合并后范围为空，则移除该范围
            if (newRanges.isEmpty()) {
                iterator.remove();
            } else {
                result.context.queryRanges.put(file, newRanges);
            }
            // 如果不需更多结果，则中断
            if (!needMore) {
                break;
            }
        }
        return needMore;
    }

    /**
     * 是否需要继续添加记录
     */
    private boolean queryByUnfilteredUidSet(QueryResult result, List<LogPack> logPacks, Map<File, LogPackLoader<RangesLogLineLoader>> loaderMap) throws IOException {
        boolean needMore = true;
        Iterator<String> iterator = result.context.unfilteredUidSet.iterator();
        while (iterator.hasNext()) {
            String uid = iterator.next();
            iterator.remove();
            needMore = addResultsByUid(result, uid, logPacks, loaderMap, true);
            if (!needMore) {
                break;
            }
        }
        return needMore;
    }

    private boolean addResultsByUid(QueryResult result, String uid, List<LogPack> formalLogPacks, Map<File, LogPackLoader<RangesLogLineLoader>> loaderMap, boolean needFilter) throws IOException {
        QueryContext context = result.context;
        if (context.returnedUidSet.contains(uid)) {
            return true;
        }
        context.returnedUidSet.add(uid);
        List<LogPack> packs = getFilteredLogPacksByUid(result, uid, loaderMap, needFilter);
        context.unusedFilteredResults.addAll(packs);
        return popUnusedResults(result, formalLogPacks);
    }

    private List<LogPack> getFilteredLogPacksByUid(QueryResult queryResult, String uid, Map<File, LogPackLoader<RangesLogLineLoader>> loaderMap, boolean needFilter) throws IOException {
        List<LogPack> packs = uidToLogPacks(queryResult, uid, loaderMap);
        if (!needFilter) {
            return packs;
        }
        for (LogPack pack : packs) {
            if (!isFiltered(queryResult.context, pack)) {
                return packs;
            }
        }
        return Collections.emptyList();
    }

    private List<LogPack> uidToLogPacks(QueryResult queryResult, String uid, Map<File, LogPackLoader<RangesLogLineLoader>> loaderMap) throws IOException {
        List<LogPack> result = new LinkedList<>();
        Map<String, LogPack> uidMap = new HashMap<>();
        // 收集有结束标签的记录
        for (Map.Entry<File, QueryIndexes> entry : queryResult.indexesMap.entrySet()) {
            File file = entry.getKey();
            QueryIndexes indexes = entry.getValue();
            List<FileRange> ranges = indexes.getMergedRanges(rangeService, uid);
            if (ranges.isEmpty()) {
                continue;
            }
            LogPackLoader<RangesLogLineLoader> loader = getLoader(queryResult, loaderMap, file, uidMap, ranges);
            LogPack logPack;
            while (null != (logPack = loader.loadNextCompleteLogPack())) {
                queryResult.context.diagnostics.loadedLogPack();
                if (uid.equals(logPack.uid)) {
                    result.add(logPack);
                }
            }
            RangesLogLineLoader rangesLogLineLoader = loader.getLogLineLoader();
            READ_BYTES_LOCAL.set(READ_BYTES_LOCAL.get() + rangesLogLineLoader.getReadBytes());
        }
        // 收集无结束标签的记录
        for (LogPack logPack : uidMap.values()) {
            if (uid.equals(logPack.uid)) {
                result.add(logPack);
            }
        }
        return result;
    }

    private boolean popUnusedResults(QueryResult result, List<LogPack> formalLogPacks) {
        LogPack pack;
        boolean needMore = true;
        while (needMore && null != (pack = result.context.unusedFilteredResults.poll())) {
            needMore = addToFormalLogPacks(result, formalLogPacks, pack);
        }
        return needMore;
    }

    private LogPackLoader<RangesLogLineLoader> getLoader(QueryResult result, Map<File, LogPackLoader<RangesLogLineLoader>> loaderMap,
                                                         File file, Map<String, LogPack> uidMap, List<FileRange> ranges) throws IOException {
        LogPackLoader<RangesLogLineLoader> loader = loaderMap.get(file);
        if (null == loader) {
            File dataFile = result.context.logFileRefs.containsKey(file)
                    ? result.context.logFileRefs.get(file).dataFile : file;
            RangesLogLineLoader lineLoader = new RangesLogLineLoader(dataFile, logCollectConfig.logCharset,
                    logCollectConfig.lineParsePattern, logCollectConfig.tagParsePattern, logCollectConfig.lineTimeFormatter);
            loader = new LogPackLoader<>(lineLoader, logCollectConfig.noUidPlaceholder, logCollectConfig.maxLinesPerResultWithNoUid, uidMap);
            loaderMap.put(file, loader);
        } else {
            loader.switchUidMap(uidMap);
        }
        RangesLogLineLoader rangesLogLineLoader = loader.getLogLineLoader();
        rangesLogLineLoader.switchRanges(ranges);
        return loader;
    }

    private boolean addToFormalLogPacks(QueryResult result, List<LogPack> formalLogPacks, LogPack candidate) {
        // 添加到结果列表
        formalLogPacks.add(candidate);
        // 是否已达要求的结果数
        boolean needMore = (result.context.queryParam.getCountLimit() > formalLogPacks.size());
        if (!needMore) {
            result.endReason = "已找到指定数目的结果";
        }
        return needMore;
    }

    private boolean isFiltered(QueryContext context, LogPack logPack) {
        long startNanos = System.nanoTime();
        boolean filtered = false;
        try {
            for (LogFilter filter : context.filters) {
                if (filter.filterLogPack(logPack)) {
                    filtered = true;
                    return true;
                }
            }
            return false;
        } finally {
            context.diagnostics.filterCheck(filtered);
            context.diagnostics.recordMidStage("中.过滤", System.nanoTime() - startNanos);
        }
    }

    private void pagingAndSort(QueryResult result, List<LogPack> formalLogPacks) {
        // 按需分页
        setPageable(result);
        // 日志排序
        for (LogPack logPack : formalLogPacks) {
            Collections.sort(logPack.logLines);
        }
    }

    private void setPageable(QueryResult result) {
        // 若查询范围、uid映射、临时列表均为空，则不需要分页
        if (result.context.unusedFilteredResults.isEmpty()
                && result.context.unfilteredUidSet.isEmpty()
                && result.context.queryRanges.isEmpty()
                && result.context.uidTempMap.isEmpty()) {
            return;
        }
        // 创建并绑定下一分页
        QueryResult nextResult = new QueryResult(result.context, result.indexesMap);
        result.nextId = nextResult.id;
        nextResult.lastId = result.id;
    }
}
