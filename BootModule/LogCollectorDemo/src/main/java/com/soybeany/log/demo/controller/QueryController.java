package com.soybeany.log.demo.controller;

import com.soybeany.log.collector.LogCollector;
import com.soybeany.log.collector.common.data.LogCollectConfig;
import com.soybeany.log.collector.query.data.FileParam;
import com.soybeany.log.collector.query.exporter.DirectReadLogExporter;
import com.soybeany.log.collector.query.exporter.GsonLogExporter;
import com.soybeany.log.collector.query.exporter.PackLogExporter;
import com.soybeany.log.collector.query.provider.DayBasedRollingFileProvider;
import com.soybeany.log.collector.query.provider.FileProvider;
import com.soybeany.log.collector.query.service.QueryService;
import com.soybeany.log.core.model.Direction;
import com.soybeany.log.core.model.LogException;
import com.soybeany.log.demo.config.AppConfig;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import javax.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * @author Soybeany
 * @date 2021/1/4
 */
@RestController
@RequestMapping("/query")
public class QueryController {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(QueryController.class);
    private static final int DEFAULT_REFRESH_DAYS = 1;
    private static final DateTimeFormatter DATE_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final DateTimeFormatter DATE_TIME_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    @Autowired
    private AppConfig appConfig;

    private final GsonLogExporter directReadLogExporter = new DirectReadLogExporter();
    private final GsonLogExporter packLogExporter = new PackLogExporter();
    private QueryService queryService;
    /**
     * 触发线程：仅按周期提交刷新任务，本身不执行扫描/清扫
     */
    private ScheduledExecutorService refreshExecutor;
    /**
     * 工作线程：异步执行索引扫描，避免长任务阻塞定时器触发
     */
    private ExecutorService refreshWorker;
    /**
     * 清扫工作线程：与扫描线程相互独立，清扫节奏不被长扫描阻塞
     */
    private ExecutorService sweepWorker;
    /**
     * 扫描进行中标记：上一轮未完成时跳过本轮触发，避免任务堆积
     */
    private final AtomicBoolean refreshing = new AtomicBoolean(false);
    /**
     * 清扫进行中标记：同上，清扫任务防堆积
     */
    private final AtomicBoolean sweeping = new AtomicBoolean(false);

    @PostMapping(value = "/forDirectRead", produces = MediaType.APPLICATION_JSON_VALUE)
    public String forDirectRead(HttpServletRequest request) {
        return byParam(request, directReadLogExporter);
    }

    @PostMapping(value = "/forPack", produces = MediaType.APPLICATION_JSON_VALUE)
    public String forPack(HttpServletRequest request) {
        return byParam(request, packLogExporter);
    }

    @GetMapping("/help")
    public String help() {
        Direction direction = new Direction();
        return direction.defaultIntroduce()
                .defaultParams()
                .defaultResults()
                .defaultSpecials()
                .defaultTimeSupports()
                .addOthers("索引刷新与临时文件",
                        resolveRefreshScheduleDesc(),
                        "手动刷新：POST /query/refreshIndexes?dates=yyyy-MM-dd 可重复传入具体日期；不传dates时仅刷新当天",
                        "超出当天窗口的历史文件：查询时会登记到后台补建队列，下一轮定时刷新自动建索引；也可指定syncScan=true立即建索引",
                        "跨天滚动：当天日志重命名为历史文件后，索引组会自动迁移到新文件名，无需全量重建",
                        "查询结果保留" + appConfig.resultRetainSec + "秒(滑动续期)，超时后resultId失效，分页需重新查询",
                        "磁盘索引目录：" + resolveIndexDirDesc(),
                        "临时文件目录：" + resolveTempDirDesc() + "；ZIP解压缓存保留" + appConfig.zipCacheRetainSec + "秒(滑动续期)",
                        "普通日志与ZIP索引统一按本次刷新窗口保留；定时任务默认只维护当天，窗口外索引在后续清扫中删除，在途查询和最近翻页文件会临时保留",
                        "查询结果临时文件：页面结果与跨页状态均落盘，过期或服务关闭时自动清理")
                .build();
    }

    /**
     * 手动触发指定日期的索引刷新(定时器之外的用户入口)。<br/>
     * dates支持重复参数或逗号/分号分隔；不传时刷新当天。刷新完成后再按日期跨度清扫。
     */
    @PostMapping("/refreshIndexes")
    public String refreshIndexes(@RequestParam(required = false) List<String> dates) {
        try {
            TreeSet<LocalDate> targetDates = parseDates(dates);
            if (targetDates.isEmpty()) {
                queryService.sweepFiles(DEFAULT_REFRESH_DAYS);
                queryService.refreshIndexes(DEFAULT_REFRESH_DAYS);
                return "当天索引刷新完成";
            }
            for (LocalDate date : targetDates) {
                queryService.refreshIndexes(newDateRangeParam(date, date));
            }
            queryService.sweepFiles(newDateRangeParam(targetDates.first(), targetDates.last()));
            return "索引刷新完成:" + targetDates;
        } catch (DateTimeParseException e) {
            return "日期格式必须为yyyy-MM-dd";
        }
    }

    @PostConstruct
    private void onInit() {
        LogCollectConfig config = appConfig.toLogCollectConfig();
        FileProvider fileProvider = new DayBasedRollingFileProvider(appConfig.dirToScan, appConfig.logTodayFileName, appConfig.logHistoryFileName, config);
        queryService = LogCollector.query(config).build(fileProvider);
        // 配置有效时按周期触发当天文件的清扫与增量扫描，两者分别投递到独立工作线程异步执行
        if (isEnabled(appConfig.indexRefreshIntervalSec)) {
            int intervalSec = appConfig.indexRefreshIntervalSec;
            refreshExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "log-index-refresh-timer");
                thread.setDaemon(true);
                return thread;
            });
            refreshWorker = Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "log-index-refresh-worker");
                thread.setDaemon(true);
                return thread;
            });
            sweepWorker = Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "log-index-sweep-worker");
                thread.setDaemon(true);
                return thread;
            });
            refreshExecutor.scheduleWithFixedDelay(this::triggerRefreshQuietly,
                    intervalSec, intervalSec, TimeUnit.SECONDS);
        }
    }

    private String resolveTempDirDesc() {
        return null != appConfig.logTempDir && !appConfig.logTempDir.trim().isEmpty()
                ? appConfig.logTempDir : System.getProperty("java.io.tmpdir");
    }

    private static boolean isEnabled(Integer intervalSec) {
        return null != intervalSec && intervalSec > 0;
    }

    private static TreeSet<LocalDate> parseDates(List<String> values) {
        TreeSet<LocalDate> result = new TreeSet<>();
        if (null == values) {
            return result;
        }
        for (String value : values) {
            if (null == value || value.trim().isEmpty()) {
                continue;
            }
            for (String item : value.trim().split("[,;]")) {
                if (!item.trim().isEmpty()) {
                    result.add(LocalDate.parse(item.trim(), DATE_FORMATTER));
                }
            }
        }
        return result;
    }

    private static FileParam newDateRangeParam(LocalDate fromDate, LocalDate toDate) {
        FileParam param = new FileParam();
        param.setFromTime(fromDate.atStartOfDay().format(DATE_TIME_FORMATTER), false);
        param.setToTime(toDate.atTime(23, 59, 59).format(DATE_TIME_FORMATTER), false);
        param.validateTime();
        return param;
    }

    private String resolveRefreshScheduleDesc() {
        return isEnabled(appConfig.indexRefreshIntervalSec)
                ? "定时刷新：每" + appConfig.indexRefreshIntervalSec + "秒扫描当天日志文件并增量写入磁盘索引；清扫任务在独立线程并行执行"
                : "定时刷新：已关闭(indexRefreshIntervalSec未配置或小于等于0)，需手动调用POST /query/refreshIndexes，或在请求中指定syncScan=true";
    }

    private String resolveIndexDirDesc() {
        return null != appConfig.indexSnapshotDir && !appConfig.indexSnapshotDir.isEmpty()
                ? appConfig.indexSnapshotDir
                : "各日志文件同级的logpicker-index目录";
    }

    /**
     * 定时器只负责触发：清扫与扫描分别提交到各自的独立工作线程并行执行。<br/>
     * 上一轮同类型任务尚未完成时跳过本轮触发，既不阻塞定时器，也不会任务堆积
     */
    private void triggerRefreshQuietly() {
        // 清扫任务：独立线程，不被长扫描阻塞
        if (sweeping.compareAndSet(false, true)) {
            try {
                sweepWorker.execute(() -> {
                    try {
                        queryService.sweepFiles(DEFAULT_REFRESH_DAYS);
                    } catch (Exception e) {
                        LOG.warn("临时文件定时清扫失败: {}", e.getMessage());
                    } finally {
                        sweeping.set(false);
                    }
                });
            } catch (RejectedExecutionException e) {
                sweeping.set(false); // 服务关闭中，标记复位
            }
        }
        // 扫描任务：独立线程，上一轮未完成则跳过
        if (refreshing.compareAndSet(false, true)) {
            try {
                refreshWorker.execute(() -> {
                    try {
                        queryService.refreshIndexes(DEFAULT_REFRESH_DAYS);
                    } catch (Exception e) {
                        LOG.warn("索引定时刷新失败: {}", e.getMessage());
                    } finally {
                        refreshing.set(false);
                    }
                });
            } catch (RejectedExecutionException e) {
                refreshing.set(false); // 服务关闭中，标记复位
            }
        }
    }

    @PreDestroy
    private void onDestroy() throws IOException {
        if (null != refreshExecutor) {
            refreshExecutor.shutdownNow();
        }
        if (null != refreshWorker) {
            refreshWorker.shutdownNow();
        }
        if (null != sweepWorker) {
            sweepWorker.shutdownNow();
        }
        queryService.close();
    }

    private String byParam(HttpServletRequest request, GsonLogExporter exporter) {
        try {
            return queryService.simpleQueryWithMultiValueParam(request.getParameterMap(), exporter);
        } catch (LogException e) {
            return "出现异常:" + e.getMessage();
        }
    }

}
