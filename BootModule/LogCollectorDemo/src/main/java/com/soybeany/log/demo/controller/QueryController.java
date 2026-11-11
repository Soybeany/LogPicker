package com.soybeany.log.demo.controller;

import com.soybeany.log.collector.LogCollector;
import com.soybeany.log.collector.common.data.LogCollectConfig;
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
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import javax.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * @author Soybeany
 * @date 2021/1/4
 */
@RestController
@RequestMapping("/query")
public class QueryController {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(QueryController.class);

    @Autowired
    private AppConfig appConfig;

    private final GsonLogExporter directReadLogExporter = new DirectReadLogExporter();
    private final GsonLogExporter packLogExporter = new PackLogExporter();
    private QueryService queryService;
    private ScheduledExecutorService refreshExecutor;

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
                .build();
    }

    /**
     * 手动触发索引刷新(定时器之外的用户入口)，覆盖最近N天的文件
     */
    @PostMapping("/refreshIndexes")
    public String refreshIndexes() {
        queryService.refreshIndexes(resolveRefreshDays());
        return "索引刷新完成";
    }

    @PostConstruct
    private void onInit() {
        LogCollectConfig config = appConfig.toLogCollectConfig();
        FileProvider fileProvider = new DayBasedRollingFileProvider(appConfig.dirToScan, appConfig.logTodayFileName, appConfig.logHistoryFileName);
        queryService = LogCollector.query(config).build(fileProvider);
        // 按配置周期扫描最近N天的文件，增量写入磁盘索引(历史文件首次全量建索引后仅做增量检查)
        if (appConfig.indexRefreshIntervalSec > 0) {
            refreshExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "log-index-refresh");
                thread.setDaemon(true);
                return thread;
            });
            refreshExecutor.scheduleWithFixedDelay(this::refreshQuietly,
                    appConfig.indexRefreshIntervalSec, appConfig.indexRefreshIntervalSec, TimeUnit.SECONDS);
        }
    }

    /**
     * 定时/手动刷新覆盖的天数，未配置时默认3天
     */
    private int resolveRefreshDays() {
        return appConfig.indexRefreshDays > 0 ? appConfig.indexRefreshDays : 3;
    }

    private void refreshQuietly() {
        try {
            queryService.refreshIndexes(resolveRefreshDays());
        } catch (Exception e) {
            LOG.warn("索引定时刷新失败: {}", e.getMessage());
        }
    }

    @PreDestroy
    private void onDestroy() throws IOException {
        if (null != refreshExecutor) {
            refreshExecutor.shutdownNow();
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
