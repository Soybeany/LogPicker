package com.soybeany.log.collector.query.service;

import com.soybeany.log.collector.common.data.LogCollectConfig;
import com.soybeany.log.collector.common.data.LogIndexes;
import com.soybeany.log.collector.common.model.LogFileRef;
import com.soybeany.log.collector.common.service.DiskIndexStore;
import com.soybeany.log.collector.common.service.LogIndexService;
import com.soybeany.log.collector.common.service.RangeService;
import com.soybeany.log.collector.common.service.ZipLogFileCache;
import com.soybeany.log.collector.query.data.FileParam;
import com.soybeany.log.collector.query.data.FileStoredLogPacks;
import com.soybeany.log.collector.query.data.QueryContext;
import com.soybeany.log.collector.query.data.QueryDiagnostics;
import com.soybeany.log.collector.query.data.QueryIndexes;
import com.soybeany.log.collector.query.data.QueryParam;
import com.soybeany.log.collector.query.data.QueryResult;
import com.soybeany.log.collector.query.data.QueryResultFiles;
import com.soybeany.log.collector.query.data.QueryResultState;
import com.soybeany.log.collector.query.data.QueryTempFileStore;
import com.soybeany.log.collector.query.factory.ModuleFactory;
import com.soybeany.log.collector.query.processor.LogFilter;
import com.soybeany.log.collector.query.processor.Preprocessor;
import com.soybeany.log.collector.query.processor.RangeLimiter;
import com.soybeany.log.collector.query.provider.FileProvider;
import com.soybeany.log.collector.scan.ScanService;
import com.soybeany.log.core.model.FileRange;
import com.soybeany.log.core.model.LogException;
import com.soybeany.log.core.model.LogPack;
import com.soybeany.log.core.util.TimeUtils;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Logger;

/**
 * @author Soybeany
 * @date 2021/1/7
 */
public class QueryResultService implements Closeable {

    private static final DateTimeFormatter INDEX_TIME_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final Logger LOG = Logger.getLogger(QueryResultService.class.getName());
    /**
     * 查询时发现"无磁盘索引"的文件登记于此，由下一轮刷新在后台补建，请求线程不扫描
     */
    private final Set<File> pendingIndexFiles = ConcurrentHashMap.newKeySet();
    private final Set<File> knownIndexDirs = ConcurrentHashMap.newKeySet();
    private final Map<File, AtomicInteger> activeIndexFileCounts = new ConcurrentHashMap<>();
    private final Map<File, Long> indexFileRetainUntil = new ConcurrentHashMap<>();
    /**
     * 待补建队列上限，避免异常查询把大量历史文件压进后台刷新
     */
    private static final int MAX_PENDING_INDEX_FILES = 100;
    private static final int RESULT_LOCK_COUNT = 64;

    private final LogCollectConfig logCollectConfig;
    private final FileProvider fileProvider;
    private final List<ModuleFactory> moduleFactories;
    private final RangeService rangeService;
    private final ReentrantLock[] resultLocks = new ReentrantLock[RESULT_LOCK_COUNT];
    private final LogIndexService logIndexService;
    private final ScanService scanService;
    /**
     * 查询结果的临时文件存储：页面结果与跨页残留状态落盘，内存不驻留
     */
    private final QueryTempFileStore tempFileStore;
    private final ZipLogFileCache zipLogFileCache;
    /**
     * 查询触发的清扫节流间隔：60秒内不重复提交，避免并发请求重复清扫
     */
    private static final long SWEEP_MIN_INTERVAL_MS = 60 * 1000L;
    /**
     * 查询触发的清扫由单守护线程异步执行，请求线程只负责提交，不被清扫IO拖慢
     */
    private final ExecutorService sweepExecutor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "logpicker-query-sweep");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicLong lastSweepAt = new AtomicLong();

    public QueryResultService(LogCollectConfig logCollectConfig, FileProvider fileProvider,
                              List<ModuleFactory> moduleFactories, RangeService rangeService) {
        this.logCollectConfig = logCollectConfig;
        this.fileProvider = fileProvider;
        this.moduleFactories = moduleFactories;
        this.rangeService = rangeService;
        this.logIndexService = new LogIndexService(logCollectConfig, rangeService);
        this.scanService = new ScanService(logCollectConfig);
        for (int i = 0; i < resultLocks.length; i++) {
            resultLocks[i] = new ReentrantLock();
        }
        File tempDir = null != logCollectConfig.logTempDir && !logCollectConfig.logTempDir.trim().isEmpty()
                ? new File(logCollectConfig.logTempDir) : new File(System.getProperty("java.io.tmpdir"));
        if (logCollectConfig.zipCacheRetainSec <= 0) {
            throw new LogException("zipCacheRetainSec必须大于0");
        }
        this.tempFileStore = new QueryTempFileStore(new File(tempDir, "logpicker-query"),
                (logCollectConfig.resultRetainSec + 60L) * 1000L);
        this.zipLogFileCache = new ZipLogFileCache(tempDir, logCollectConfig.zipCacheRetainSec * 1000L);
    }

    // ****************************************公开方法****************************************

    @Override
    public void close() throws IOException {
        try {
            fileProvider.close();
        } finally {
            zipLogFileCache.close();
            // 先停清扫线程，避免其与目录删除并发执行
            sweepExecutor.shutdownNow();
            tempFileStore.close();
        }
    }

    public AutoCloseable retainIndexFiles(Collection<File> logFiles) {
        List<File> retained = new ArrayList<>(logFiles);
        long until = System.currentTimeMillis() + getIndexRetainMs();
        for (File logFile : retained) {
            activeIndexFileCounts.computeIfAbsent(logFile, key -> new AtomicInteger()).incrementAndGet();
            indexFileRetainUntil.merge(logFile, until, Math::max);
        }
        return new IndexFileRetainer(retained);
    }

    public Lock getResultLock(String resultId) {
        if (null == resultId) {
            return null;
        }
        int index = (resultId.hashCode() & Integer.MAX_VALUE) % resultLocks.length;
        return resultLocks[index];
    }

    public QueryResult getResult(Map<String, String[]> param) {
        QueryResult result = loadResultFromParam(param);
        // 若已有result，则直接使用
        if (null != result) {
            return result;
        }
        // 若还没有，则创建新result
        return getNewResult(param);
    }

    /**
     * 扫描指定文件范围内的日志增量并写入磁盘索引。<br/>
     * 由用户或定时器触发，查询路径不执行扫描；清扫由sweepFiles独立承担。<br/>
     * 会合并查询登记的"待补建文件"(超出定时刷新窗口的历史文件)，
     * 每个文件独立处理，单个文件失败不影响本轮其余文件
     */
    public void refreshIndexes(FileParam param) {
        Set<File> discovered;
        try {
            discovered = fileProvider.onGetFiles(param);
        } catch (Exception e) {
            LOG.warning("索引刷新文件发现失败:" + e.getMessage());
            return;
        }
        List<File> logFiles = new ArrayList<>(discovered);
        // 合并后台补建队列；文件已消失的直接出队
        for (File pending : new ArrayList<>(pendingIndexFiles)) {
            if (!pending.isFile()) {
                pendingIndexFiles.remove(pending);
            } else if (!logFiles.contains(pending)) {
                logFiles.add(pending);
            }
        }
        for (File logFile : logFiles) {
            knownIndexDirs.add(DiskIndexStore.getIndexDir(logCollectConfig, logFile));
            try {
                LogFileRef fileRef = zipLogFileCache.resolve(logFile);
                // 增量在updateAndGet内部flush进磁盘索引，随后释放
                scanService.updateAndGet(msg -> {}, fileRef.dataFile, fileRef.sourceFile, fileRef.entryName, fileRef.fingerprint);
                pendingIndexFiles.remove(logFile);
            } catch (Exception e) {
                // 跨天瞬间新文件可能为空、或文件正被日志框架滚动；本文件失败不中断本轮其余文件
                LOG.warning("索引刷新失败(" + logFile.getAbsolutePath() + "):" + e.getMessage());
            }
        }
    }

    /**
     * 清扫过期查询结果、刷新窗口外索引与孤儿索引(日志已删除、flush中断残留等)。<br/>
     * 与refreshIndexes相互独立，可并行执行：窗口清扫与flush使用同一索引路径锁，孤儿文件仅清理超过1小时的残留
     */
    public void sweepFiles(FileParam param) {
        try {
            tempFileStore.sweep((logCollectConfig.resultRetainSec + 60L) * 1000L);
        } catch (Exception e) {
            LOG.warning("查询结果临时文件清扫失败:" + e.getMessage());
        }
        List<File> logFiles = new ArrayList<>();
        try {
            logFiles.addAll(fileProvider.onGetFiles(param));
        } catch (Exception e) {
            LOG.warning("索引清扫文件发现失败，将按已发现目录继续清理:" + e.getMessage());
        }
        try {
            for (File pending : pendingIndexFiles) {
                if (pending.isFile() && !logFiles.contains(pending)) {
                    logFiles.add(pending);
                }
            }
            sweepIndexDirs(logFiles);
        } catch (Exception e) {
            LOG.warning("磁盘索引清扫失败:" + e.getMessage());
        }
    }

    // ****************************************内部方法****************************************

    /**
     * 索引孤儿清扫的阈值：1小时，避免误删并发flush正在写入的文件
     */
    private static final long INDEX_SWEEP_STALE_MS = 60 * 60 * 1000L;

    /**
     * 提交异步清扫任务(带节流)：60秒内只提交一次，并发的其余请求直接跳过。<br/>
     * 清扫内容：固定目录内超过保留期限的查询结果、分页状态文件
     */
    private void submitSweepQuietly() {
        long now = System.currentTimeMillis();
        long last = lastSweepAt.get();
        if (now - last < SWEEP_MIN_INTERVAL_MS) {
            return;
        }
        if (!lastSweepAt.compareAndSet(last, now)) {
            return;
        }
        try {
            sweepExecutor.execute(() -> {
                try {
                    tempFileStore.sweep((logCollectConfig.resultRetainSec + 60L) * 1000L);
                } catch (Exception ignored) {
                    // 清扫失败不影响查询主流程，留给下次触发或定时器
                }
            });
        } catch (RejectedExecutionException ignored) {
            // 服务关闭中，无需清扫
        }
    }

    /**
     * 查询结果保留期与索引清扫共用1小时上限，既覆盖正常翻页，也避免长窗口查询被短窗口清扫直接打断
     */
    private long getIndexRetainMs() {
        return Math.min(INDEX_SWEEP_STALE_MS, (logCollectConfig.resultRetainSec + 60L) * 1000L);
    }

    Set<File> collectRetainedIndexFiles(List<File> windowFiles) {
        long now = System.currentTimeMillis();
        Set<File> retained = new HashSet<>(windowFiles);
        indexFileRetainUntil.entrySet().removeIf(entry -> {
            boolean expired = entry.getValue() <= now;
            boolean inactive = 0 >= activeIndexFileCounts.getOrDefault(entry.getKey(), new AtomicInteger()).get();
            return expired && inactive;
        });
        retained.addAll(activeIndexFileCounts.keySet());
        indexFileRetainUntil.forEach((file, until) -> {
            if (until > now && (file.isFile() || activeIndexFileCounts.containsKey(file))) {
                retained.add(file);
            }
        });
        return retained;
    }

    /**
     * 汇总本次刷新涉及的索引目录并执行清扫：<br/>
     * 配置了快照目录时全局共用一个目录，否则为各日志文件同级的logpicker-index
     */
    private void sweepIndexDirs(List<File> logFiles) {
        try {
            Set<File> dirs = new LinkedHashSet<>(fileProvider.onGetIndexDirs());
            if (null != logCollectConfig.indexSnapshotDir && !logCollectConfig.indexSnapshotDir.isEmpty()) {
                dirs.add(new File(logCollectConfig.indexSnapshotDir));
            }
            dirs.addAll(knownIndexDirs);
            Set<File> retainedFiles = collectRetainedIndexFiles(logFiles);
            for (File logFile : logFiles) {
                dirs.add(DiskIndexStore.getIndexDir(logCollectConfig, logFile));
            }
            knownIndexDirs.addAll(dirs);
            for (File dir : dirs) {
                DiskIndexStore.sweepIndexDir(dir, INDEX_SWEEP_STALE_MS, retainedFiles);
            }
        } catch (Exception ignored) {
            // 清扫失败不影响刷新主流程
        }
    }

    /**
     * 登记"无磁盘索引"的文件到后台补建队列，由下一轮定时刷新异步建索引，
     * 请求线程只做登记、不执行扫描。队列满时引导用户手动刷新
     */
    private boolean markPendingIndex(File logFile, List<String> msgs) {
        String name = "“" + logFile.getName() + "”";
        if (pendingIndexFiles.size() >= MAX_PENDING_INDEX_FILES && !pendingIndexFiles.contains(logFile)) {
            msgs.add(name + "尚无有效磁盘索引，待补建队列已满，请调用refreshIndexes?dates=yyyy-MM-dd手动刷新；或添加syncScan=true立即建索引");
            return false;
        }
        boolean added = pendingIndexFiles.add(logFile);
        String queueDesc = added ? "已加入后台补建队列" : "后台补建中";
        msgs.add(name + "尚无有效磁盘索引，" + queueDesc
                + "(下一轮定时刷新后可用)；也可添加syncScan=true立即建索引，或调用refreshIndexes?dates=yyyy-MM-dd手动刷新");
        return true;
    }

    private QueryResult loadResultFromParam(Map<String, String[]> param) {
        String resultId = QueryParam.getResultId(param);
        if (null == resultId) {
            return null;
        }
        if (!resultId.matches("[0-9a-f]{32}")) {
            throw new LogException("指定的resultId不存在或已过期");
        }
        File pageFile = tempFileStore.getFile(resultId + ".page");
        if (pageFile.isFile()) {
            if (isResultExpired(pageFile)) {
                throw new LogException("指定的resultId不存在或已过期");
            }
            return restoreResult(QueryResultFiles.readPage(pageFile), true);
        }
        File stateFile = tempFileStore.getFile(resultId + ".state");
        if (stateFile.isFile()) {
            if (isResultExpired(stateFile)) {
                throw new LogException("指定的resultId不存在或已过期");
            }
            return restoreResult(QueryResultFiles.readState(stateFile), false);
        }
        throw new LogException("指定的resultId不存在或已过期");
    }

    private boolean isResultExpired(File file) {
        long retainMs = logCollectConfig.resultRetainSec * 1000L;
        return System.currentTimeMillis() - file.lastModified() >= retainMs;
    }

    private QueryResult restoreResult(QueryResultState state, boolean pageCompleted) {
        Map<String, String[]> resolvedParams = new LinkedHashMap<>();
        state.requestParams.forEach((key, values) -> resolvedParams.put(key, values.clone()));
        resolvedParams.put("fromTime", new String[]{state.fromTime.format(INDEX_TIME_FORMATTER)});
        resolvedParams.put("toTime", new String[]{state.toTime.format(INDEX_TIME_FORMATTER)});
        resolvedParams.put("countLimit", new String[]{String.valueOf(state.countLimit)});
        QueryParam queryParam = new QueryParam(logCollectConfig, resolvedParams);
        QueryContext context = new QueryContext(queryParam, state.diagnostics);
        context.unfilteredUidSet.addAll(state.unfilteredUidSet);
        context.queryRanges.putAll(state.queryRanges);
        if (!pageCompleted) {
            for (File sourceFile : state.queryRanges.keySet()) {
                if (!sourceFile.isFile()) {
                    throw new LogException("续查时日志文件“" + sourceFile.getName() + "”已不存在，请重新查询");
                }
                LogFileRef fileRef = zipLogFileCache.resolve(sourceFile);
                if (fileRef.isArchive()) {
                    String previous = state.archiveFingerprints.get(sourceFile.getAbsolutePath());
                    if (null != previous && !previous.equals(fileRef.fingerprint)) {
                        throw new LogException("续查时压缩日志“" + sourceFile.getName() + "”已发生变化，请重新查询");
                    }
                }
                context.logFileRefs.put(sourceFile, fileRef);
            }
        }
        context.unusedFilteredResults.addAll(state.unusedFilteredResults);
        context.returnedUidSet.addAll(state.returnedUidSet);
        context.uidTempMap.putAll(state.uidTempMap);
        context.msgList.addAll(state.queryMessages);
        int messageCount = context.msgList.size();
        setupPreprocessors(context);
        context.msgList.subList(messageCount, context.msgList.size()).clear();
        QueryResult result = new QueryResult(context, new LinkedHashMap<>(), state.id);
        result.lastId = state.lastId;
        result.nextId = state.nextId;
        result.endReason = state.endReason;
        result.createTime = state.createTime;
        result.finishTime = state.finishTime;
        result.msgList.addAll(state.pageMessages);
        if (pageCompleted) {
            File packsFile = tempFileStore.getFile(result.id + ".packs");
            if (!packsFile.isFile()) {
                throw new LogException("查询结果文件不存在或已过期，请重新查询");
            }
            QueryResultFiles.touch(packsFile);
            result.logPacks = new FileStoredLogPacks(packsFile, state.pageSize);
        }
        return result;
    }

    private QueryResult getNewResult(Map<String, String[]> param) {
        // 异步清扫固定目录内过期的查询结果文件，不拖慢本次请求
        submitSweepQuietly();
        QueryParam queryParam = new QueryParam(logCollectConfig, param);
        QueryContext context = new QueryContext(queryParam);
        QueryDiagnostics diagnostics = context.diagnostics;
        context.msgList.add("请求参数:" + queryParam.getRequestParamsText());
        context.msgList.add("生效参数:" + queryParam.getEffectiveParamsText());
        List<RangeLimiter> limiters = setupPreprocessors(context);
        long startNanos = System.nanoTime();
        Set<File> logFiles = fileProvider.onGetFiles(queryParam.getFileParam().asQuery());
        touchIndexRetention(logFiles);
        diagnostics.recordQueryStage("文件发现", System.nanoTime() - startNanos);
        diagnostics.setSelectedFiles(logFiles.size());
        diagnostics.setMissingCandidates(fileProvider.onGetMissingFiles(queryParam.getFileParam(), logFiles));
        Map<File, QueryIndexes> indexesMap = new LinkedHashMap<>();
        startNanos = System.nanoTime();
        for (File logFile : logFiles) {
            knownIndexDirs.add(DiskIndexStore.getIndexDir(logCollectConfig, logFile));
            if (!logFile.isFile()) {
                diagnostics.indexMiss();
                diagnostics.fileIssue(logFile.getAbsolutePath(), "文件不存在或不是普通文件");
                context.msgList.add("“" + logFile.getName() + "”文件不存在或不是普通文件，已跳过");
                continue;
            }
            if (0 == logFile.length()) {
                diagnostics.indexMiss();
                diagnostics.fileIssue(logFile.getAbsolutePath(), "空文件");
                context.msgList.add("“" + logFile.getName() + "”为空文件，已跳过");
                continue;
            }
            try {
                QueryIndexes indexes = initContextWithFile(queryParam, context, limiters, logFile);
                indexesMap.put(logFile, indexes);
            } catch (Exception e) {
                diagnostics.indexError();
                diagnostics.fileIssue(logFile.getAbsolutePath(), "初始化失败:" + e.getMessage());
                context.msgList.add("“" + logFile.getName() + "”初始化失败，已跳过:" + e.getMessage());
            }
        }
        diagnostics.recordQueryStage("索引准备", System.nanoTime() - startNanos);
        diagnostics.setRangeFiles(context.queryRanges.size());
        diagnostics.appendQueryMessages(context.msgList);
        QueryResult result = new QueryResult(context, indexesMap);
        return result;
    }

    private List<RangeLimiter> setupPreprocessors(QueryContext context) {
        List<Preprocessor> preprocessors = new LinkedList<>();
        moduleFactories.forEach(factory -> factory.onSetupPreprocessors(context, preprocessors));
        List<RangeLimiter> limiters = new LinkedList<>();
        for (Preprocessor processor : preprocessors) {
            if (processor instanceof RangeLimiter) {
                limiters.add((RangeLimiter) processor);
            } else if (processor instanceof LogFilter) {
                context.filters.add((LogFilter) processor);
            } else {
                throw new LogException("使用了未知的Preprocessor");
            }
        }
        return limiters;
    }

    private QueryIndexes initContextWithFile(QueryParam queryParam, QueryContext context, List<RangeLimiter> limiters, File logFile) {
        LogFileRef fileRef = zipLogFileCache.resolve(logFile);
        context.logFileRefs.put(logFile, fileRef);
        LogIndexes indexes = getQueryIndexes(fileRef, queryParam.isSyncScan(), context.msgList, context.diagnostics);
        // 补充索引的时间范围与滞后信息，便于用户判断索引是否严重过期
        addIndexInfoMsg(logFile, fileRef.dataFile, indexes, context.msgList, context.diagnostics);
        QueryIndexes queryIndexes = QueryIndexes.getNew(logIndexService, indexes);
        context.indexesMap.put(logFile, indexes);
        // 设置待查询的范围
        FileRange timeRange = getTimeRange(indexes, queryParam.getFromTime(), queryParam.getToTime());
        List<List<FileRange>> rangeList = new LinkedList<>();
        rangeList.add(Collections.singletonList(timeRange));
        boolean[] shouldInitUidSet = {true};
        for (RangeLimiter limiter : limiters) {
            Optional.ofNullable(limiter.onSetupUnfilteredUidSet(timeRange, queryIndexes)).ifPresent(set -> {
                if (shouldInitUidSet[0]) {
                    context.unfilteredUidSet.addAll(set);
                    shouldInitUidSet[0] = false;
                } else {
                    context.unfilteredUidSet.retainAll(set);
                }
            });
            Optional.ofNullable(limiter.onSetupQueryRanges(timeRange, queryIndexes)).ifPresent(rangeList::add);
        }
        // 合并范围并保存到context
        List<FileRange> intersectedRanges = rangeService.intersect(rangeList);
        if (!intersectedRanges.isEmpty()) {
            context.queryRanges.put(logFile, intersectedRanges);
        }
        return queryIndexes;
    }

    /**
     * 查询用的索引单元仅在当前请求内持有，任务结束后由调用方释放。<br/>
     * - 开启同步补扫：从磁盘恢复后增量补扫，保证数据新鲜<br/>
     * - 关闭(默认)：只读加载磁盘索引，无索引时交给refreshIndexes补建
     */
    private LogIndexes getQueryIndexes(LogFileRef fileRef, boolean syncScan, List<String> msgs, QueryDiagnostics diagnostics) {
        File logFile = fileRef.sourceFile;
        if (syncScan) {
            diagnostics.syncIndexScan();
            long startNanos = System.nanoTime();
            try {
                LogIndexes scanned = logIndexService.updateAndGetIndexes(msgs::add, fileRef.dataFile,
                        fileRef.sourceFile, fileRef.entryName, fileRef.fingerprint);
                diagnostics.indexMiss();
                msgs.add("“" + logFile.getName() + "”已同步建索引(扫描位置:" + scanned.scannedBytes + ")");
                return scanned;
            } catch (Exception e) {
                diagnostics.indexError();
                diagnostics.fileIssue(logFile.getAbsolutePath(), "同步建索引失败:" + e.getMessage());
                msgs.add("“" + logFile.getName() + "”同步建索引失败，尝试只读加载:" + e.getMessage());
            } finally {
                diagnostics.recordQueryStage("同步补扫", System.nanoTime() - startNanos);
            }
        }
        // 只读加载磁盘索引，不在查询路径上实时扫描（扫描由refreshIndexes触发）
        LogIndexes indexes = logIndexService.restoreFromDisk(fileRef.dataFile, fileRef.sourceFile,
                fileRef.entryName, fileRef.fingerprint);
        if (null == indexes) {
            diagnostics.indexMiss();
            indexes = new LogIndexes(logCollectConfig, fileRef.dataFile, fileRef.sourceFile,
                    fileRef.entryName, fileRef.fingerprint);
            if (markPendingIndex(logFile, msgs)) {
                diagnostics.pendingIndex();
            }
        } else {
            diagnostics.diskIndexHit();
            msgs.add("“" + logFile.getName() + "”索引已从磁盘加载(扫描位置:" + indexes.scannedBytes + ")");
        }
        return indexes;
    }

    private void touchIndexRetention(Collection<File> logFiles) {
        long until = System.currentTimeMillis() + getIndexRetainMs();
        for (File logFile : logFiles) {
            indexFileRetainUntil.merge(logFile, until, Math::max);
        }
    }

    public void restoreIndexes(QueryResult result) {
        touchIndexRetention(result.context.logFileRefs.keySet());
        for (File logFile : result.context.queryRanges.keySet()) {
            if (result.indexesMap.containsKey(logFile)) {
                continue;
            }
            LogFileRef fileRef = result.context.logFileRefs.get(logFile);
            File dataFile = null != fileRef ? fileRef.dataFile : logFile;
            File sourceFile = null != fileRef ? fileRef.sourceFile : logFile;
            String entryName = null != fileRef ? fileRef.entryName : null;
            String sourceFingerprint = null != fileRef ? fileRef.fingerprint : null;
            LogIndexes indexes = logIndexService.restoreFromDisk(dataFile, sourceFile, entryName, sourceFingerprint);
            if (null == indexes) {
                throw new LogException("续查时无法恢复“" + logFile.getName() + "”的磁盘索引，请重新查询");
            }
            result.indexesMap.put(logFile, QueryIndexes.getNew(logIndexService, indexes));
            result.context.indexesMap.put(logFile, indexes);
        }
    }

    public void releaseIndexes(QueryResult result) {
        result.indexesMap.clear();
        result.context.indexesMap.clear();
    }

    private final class IndexFileRetainer implements AutoCloseable {

        private final List<File> files;
        private boolean released;

        private IndexFileRetainer(List<File> files) {
            this.files = files;
        }

        @Override
        public void close() {
            if (released) {
                return;
            }
            released = true;
            for (File file : files) {
                activeIndexFileCounts.computeIfPresent(file, (k, count) -> 0 == count.decrementAndGet() ? null : count);
            }
        }

    }

    public void savePage(QueryResult result, List<LogPack> formalLogPacks) {
        if (null != result.nextId) {
            QueryResultState nextState = snapshot(result);
            nextState.id = result.nextId;
            nextState.lastId = result.id;
            nextState.nextId = null;
            nextState.endReason = "已完成搜索";
            nextState.createTime = 0;
            nextState.finishTime = 0;
            nextState.pageMessages.clear();
            nextState.pageSize = null;
            QueryResultFiles.writeState(tempFileStore.getFile(nextState.id + ".state"), nextState);
        }
        File packsFile = tempFileStore.getFile(result.id + ".packs");
        QueryResultFiles.writePacks(packsFile, formalLogPacks);
        QueryResultState pageState = snapshot(result);
        pageState.pageSize = formalLogPacks.size();
        pageState.unfilteredUidSet.clear();
        pageState.queryRanges.clear();
        pageState.archiveFingerprints.clear();
        pageState.unusedFilteredResults.clear();
        pageState.returnedUidSet.clear();
        pageState.uidTempMap.clear();
        QueryResultFiles.writePage(tempFileStore.getFile(result.id + ".page"), pageState);
        result.logPacks = new FileStoredLogPacks(packsFile, formalLogPacks.size());
        result.context.unusedFilteredResults.clear();
        result.context.uidTempMap.clear();
        try {
            Files.deleteIfExists(tempFileStore.getFile(result.id + ".state").toPath());
        } catch (IOException ignored) {
            // 已完成页面优先于残留状态，删除失败不影响重试
        }
    }

    private QueryResultState snapshot(QueryResult result) {
        QueryResultState state = new QueryResultState();
        state.id = result.id;
        state.lastId = result.lastId;
        state.nextId = result.nextId;
        state.endReason = result.endReason;
        state.createTime = result.createTime;
        state.finishTime = result.finishTime;
        state.requestParams = result.context.queryParam.copyRequestParams();
        state.fromTime = result.context.queryParam.getFromTime();
        state.toTime = result.context.queryParam.getToTime();
        state.countLimit = result.context.queryParam.getCountLimit();
        state.diagnostics = result.context.diagnostics;
        state.unfilteredUidSet = new LinkedHashSet<>(result.context.unfilteredUidSet);
        state.queryRanges = new LinkedHashMap<>(result.context.queryRanges);
        for (Map.Entry<File, LogFileRef> entry : result.context.logFileRefs.entrySet()) {
            if (entry.getValue().isArchive() && result.context.queryRanges.containsKey(entry.getKey())) {
                state.archiveFingerprints.put(entry.getKey().getAbsolutePath(), entry.getValue().fingerprint);
            }
        }
        state.unusedFilteredResults = new LinkedList<>(result.context.unusedFilteredResults);
        state.returnedUidSet = new HashSet<>(result.context.returnedUidSet);
        state.uidTempMap = new HashMap<>(result.context.uidTempMap);
        state.queryMessages = new LinkedList<>(result.context.msgList);
        state.pageMessages = new LinkedList<>(result.msgList);
        return state;
    }

    private FileRange getTimeRange(LogIndexes indexes, LocalDateTime fromTime, LocalDateTime toTime) {
        // 与扫描写入共用同一把锁，避免并发查询期间的读写冲突
        try {
            indexes.lock.lock();
            return doGetTimeRange(indexes, fromTime, toTime);
        } finally {
            indexes.lock.unlock();
        }
    }

    /**
     * 输出所用索引的时间范围与对文件的覆盖进度，便于用户判断索引是否严重过期
     */
    private void addIndexInfoMsg(File logFile, File dataFile, LogIndexes indexes, List<String> msgs, QueryDiagnostics diagnostics) {
        try {
            indexes.lock.lock();
            if (indexes.store.timeIndexEmpty()) {
                diagnostics.fileIssue(logFile.getAbsolutePath(), "索引尚无时间数据");
                msgs.add("“" + logFile.getName() + "”索引尚无时间数据");
                return;
            }
            String from = TimeUtils.fromMillis(indexes.store.timeFirstKey()).format(INDEX_TIME_FORMATTER);
            String to = TimeUtils.fromMillis(indexes.store.timeLastKey()).format(INDEX_TIME_FORMATTER);
            long lagBytes = Math.max(0, dataFile.length() - indexes.scannedBytes);
            String lagDesc = lagBytes > 0 ? "滞后文件末尾" + toReadableSize(lagBytes) : "已覆盖至文件末尾";
            msgs.add("“" + logFile.getName() + "”索引时间范围:" + from + " ~ " + to + "，" + lagDesc);
        } finally {
            indexes.lock.unlock();
        }
    }

    private static String toReadableSize(long bytes) {
        if (bytes >= 1024L * 1024) {
            return String.format("%.1fMB", bytes / 1024.0 / 1024);
        }
        if (bytes >= 1024) {
            return String.format("%.1fKB", bytes / 1024.0);
        }
        return bytes + "B";
    }

    private FileRange doGetTimeRange(LogIndexes indexes, LocalDateTime fromTime, LocalDateTime toTime) {
        if (indexes.store.timeIndexEmpty()) {
            return FileRange.EMPTY;
        }
        // 是否为极端位置
        Long firstTime = indexes.store.timeFirstKey();
        Long lastTime = indexes.store.timeLastKey();
        Long fTime = TimeUtils.toMillis(fromTime);
        Long tTime = TimeUtils.toMillis(toTime);
        if (tTime.compareTo(firstTime) < 0 || fTime.compareTo(lastTime) > 0) {
            return FileRange.EMPTY;
        }
        // 正常合并
        Long startByte = indexes.store.timeCeiling(fTime);
        if (null == startByte) {
            throw new LogException("不可能的开始时间");
        }
        Long endByte = Optional.ofNullable(indexes.store.timeCeiling(tTime)).orElse(indexes.scannedBytes);
        return new FileRange(startByte, endByte);
    }
}