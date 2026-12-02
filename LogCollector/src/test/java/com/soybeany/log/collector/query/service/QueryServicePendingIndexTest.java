package com.soybeany.log.collector.query.service;

import com.soybeany.log.collector.LogCollector;
import com.soybeany.log.collector.common.data.LogCollectConfig;
import com.soybeany.log.collector.common.service.DiskIndexStore;
import com.soybeany.log.collector.query.exporter.DirectReadLogExporter;
import com.soybeany.log.collector.query.exporter.LogExporter;
import com.soybeany.log.collector.query.data.FileParam;
import com.soybeany.log.collector.query.data.FileStoredLogPacks;
import com.soybeany.log.collector.query.data.QueryResult;
import com.soybeany.log.collector.query.provider.DayBasedRollingFileProvider;
import com.soybeany.log.collector.query.provider.FileProvider;
import com.soybeany.log.core.model.LogException;
import com.soybeany.log.core.model.ResultInfo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 刷新异常隔离与历史文件后台补建的集成测试
 */
class QueryServicePendingIndexTest {

    private static final String LINE_REGEX = "^(?<time>\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}) (?<level>INFO|WARN|ERROR) (?<thread>\\S+) (?<uid>\\S+) \\{(?<pos>.+?)}-(?<content>.*)";
    private static final String TAG_REGEX = "^TAG-(?<key>.+?)-(?<value>.*)";
    private static final String TIME_FORMAT = "yyyy-MM-dd HH:mm:ss";

    private static final String[] LINES = {
            "2026-11-11 16:00:01 INFO t1 u1 {c}-TAG-border_start-",
            "2026-11-11 16:00:02 INFO t1 u1 {c}-do something",
            "2026-11-11 16:00:03 INFO t1 u1 {c}-TAG-border_end-",
    };

    @TempDir
    File dir;

    private QueryService service;

    @AfterEach
    void tearDown() throws Exception {
        if (null != service) {
            service.close();
        }
    }

    @Test
    void testOneBadFileDoesNotBlockOthers() throws Exception {
        File empty = new File(dir, "empty.log");
        assertTrue(empty.createNewFile(), "模拟跨天瞬间新建的空日志文件");
        File good = newLogFile("good.log");
        service = newService(Arrays.asList(empty, good));

        service.refreshIndexes(1);

        assertFalse(metaOf(empty).isFile(), "空文件不应生成索引");
        assertTrue(metaOf(good).isFile(), "空文件失败不应中断本轮其余文件的刷新");
    }

    @Test
    void testPendingFileBuiltByNextRefresh() throws Exception {
        File history = newLogFile("history.log");
        service = newService(Arrays.asList(history));
        // 首次查询：无磁盘索引，应由请求线程登记到后台补建队列而非实时扫描
        String first = query();
        // JSON导出会转义“=”，此处只按中文片段断言
        assertTrue(first.contains("后台补建"), "首次查询应提示已加入后台补建队列:" + first);
        assertFalse(metaOf(history).isFile(), "查询路径不应实时建索引");

        // 后台刷新消费队列
        service.refreshIndexes(1);
        assertTrue(metaOf(history).isFile(), "下一轮刷新应为队列中的文件建索引");

        String second = query();
        assertFalse(second.contains("无可用索引"), "补建后查询应命中磁盘索引:" + second);
    }

    @Test
    void testRequestParamsShownInMsg() throws Exception {
        File history = newLogFile("history.log");
        service = newService(Arrays.asList(history));
        Map<String, String[]> param = new HashMap<>();
        param.put("fromTime", new String[]{"2026-11-11 16:00:00"});
        param.put("toTime", new String[]{"2026-11-11 16:01:00"});
        param.put("countLimit", new String[]{"5"});
        param.put("uidList", new String[]{"u1"});
        param.put("syncScan", new String[]{"false"});
        param.put("tags-url", new String[]{"/test", "/demo"});

        String result = queryMessages(param);

        assertTrue(result.contains("[前] 参数-请求:{countLimit=5, fromTime=2026-11-11 16:00:00, syncScan=false, "
                        + "tags-url=/test,/demo, toTime=2026-11-11 16:01:00, uidList=u1}"),
                "应完整回显按key排序的原始请求参数:" + result);
        assertTrue(result.contains("[前] 参数-生效:{fromTime=2026-11-11 16:00:00, toTime=2026-11-11 16:01:00, "
                        + "countLimit=5, uidCount=1, syncScan=false, logFiles=0}"),
                "应显示默认值补齐后的生效参数:" + result);
        assertTrue(result.contains("[前] 文件:{选中=1, 未匹配=0, 可查范围=0}"),
                "应统计选中与可查范围文件:" + result);
        assertTrue(result.contains("[前] 索引:{命中=0, 缺失=1, 后台补建=1, 同步补扫=0, 异常=0}"),
                "应显示索引命中、缺失和补建统计:" + result);
        assertTrue(result.contains("[中] 读取:{加载包=0, 查询字节=0B, 过滤检查=0, 过滤掉=0}"),
                "应显示本页读取与过滤统计:" + result);
        assertTrue(result.contains("[后] 结论:{判定=无可用索引，未执行搜索}"),
                "无索引导致的空结果应给出明确判定:" + result);
        assertTrue(result.contains("[后] 耗时:{总="), "应显示总耗时:" + result);
        assertTrue(result.contains("[异常] 参数:{未识别=tags-url=/test,/demo"),
                "未识别的参数前缀应单独提示:" + result);
        assertTrue(result.contains("[异常] 索引:{文件=“" + history.getAbsolutePath() + "”, 问题=无可用索引"),
                "应汇总无可用索引的文件:" + result);
    }

    @Test
    void testDiagnosticsSkipEmptyFileAndSyncBuildGoodFile() throws Exception {
        File empty = new File(dir, "empty.log");
        assertTrue(empty.createNewFile());
        File good = newLogFile("good.log");
        service = newService(Arrays.asList(empty, good));
        Map<String, String[]> param = new HashMap<>();
        param.put("fromTime", new String[]{"2026-11-11 16:00:00"});
        param.put("toTime", new String[]{"2026-11-11 16:01:00"});
        param.put("syncScan", new String[]{"true"});

        String result = queryMessages(param);

        assertTrue(result.contains("[前] 文件:{选中=2, 未匹配=0, 可查范围=1}"),
                "应统计空文件未进入可查范围:" + result);
        assertTrue(result.contains("[前] 索引:{命中=1, 缺失=0, 后台补建=0, 同步补扫=1, 异常=0}"),
                "同步补扫成功不应被计为索引缺失:" + result);
        assertTrue(result.contains("[异常] 文件:{文件=“" + empty.getAbsolutePath() + "”, 问题=空文件(0B)"),
                "应明确列出被跳过的空文件:" + result);
        assertTrue(metaOf(good).isFile(), "syncScan=true 应为正常文件同步建立磁盘索引");
        String content = service.simpleQueryWithMultiValueParam(param, new DirectReadLogExporter());
        assertTrue(content.contains("do something"), "空文件不应阻止正常文件查询:" + content);
    }

    @Test
    void testTruncationDiagnostics() throws Exception {
        File good = newLogFile("good.log", new String[]{
                "2026-11-11 16:00:01 INFO t1 u1 {c}-first",
                "2026-11-11 16:00:02 INFO t1 u2 {c}-second",
                "2026-11-11 16:00:03 INFO t1 u3 {c}-third",
        });
        service = newService(Arrays.asList(good));
        Map<String, String[]> param = new HashMap<>();
        param.put("fromTime", new String[]{"2026-11-11 16:00:00"});
        param.put("toTime", new String[]{"2026-11-11 16:01:00"});
        param.put("countLimit", new String[]{"1"});
        param.put("syncScan", new String[]{"true"});

        String result = queryMessages(param);

        assertTrue(result.contains("[后] 结果:{本页=1, 上限=1, 下一页=true}"), "达到上限且仍有数据时应显示可续查:" + result);
        assertTrue(result.contains("[后] 结论:{判定=已达结果上限且仍有候选数据(可用 nextResultId 续查)}"),
                "达到上限时结论应指向续查:" + result);
        assertTrue(result.contains("临时记录=2"), "应显示剩余未完成临时记录:" + result);
    }

    @Test
    void testIndexesReleasedAfterPageAndRestoredForContinuation() throws Exception {
        File good = newLogFile("good.log", new String[]{
                "2026-11-11 16:00:01 INFO t1 u1 {c}-TAG-border_start-",
                "2026-11-11 16:00:02 INFO t1 u1 {c}-first",
                "2026-11-11 16:00:03 INFO t1 u1 {c}-TAG-border_end-",
                "2026-11-11 16:00:04 INFO t1 u2 {c}-TAG-border_start-",
                "2026-11-11 16:00:05 INFO t1 u2 {c}-second",
                "2026-11-11 16:00:06 INFO t1 u2 {c}-TAG-border_end-",
                "2026-11-11 16:00:07 INFO t1 u3 {c}-TAG-border_start-",
                "2026-11-11 16:00:08 INFO t1 u3 {c}-third",
                "2026-11-11 16:00:09 INFO t1 u3 {c}-TAG-border_end-",
        });
        service = newService(Arrays.asList(good));
        Map<String, String[]> param = new HashMap<>();
        param.put("fromTime", new String[]{"2026-11-11 16:00:00"});
        param.put("toTime", new String[]{"2026-11-11 16:01:00"});
        param.put("countLimit", new String[]{"1"});
        param.put("syncScan", new String[]{"true"});
        QueryResult[] first = new QueryResult[1];

        String nextId = service.simpleQueryWithMultiValueParam(param, result -> {
            first[0] = result;
            assertFalse(result.indexesMap.isEmpty(), "请求执行期间应持有查询索引");
            assertFalse(result.context.indexesMap.isEmpty(), "请求执行期间应持有日志索引");
            return result.nextId;
        });

        assertNotNull(nextId, "第一页应生成续查ID");
        assertTrue(first[0].indexesMap.isEmpty(), "第一页结束后应释放查询索引");
        assertTrue(first[0].context.indexesMap.isEmpty(), "第一页结束后应释放日志索引");

        Map<String, String[]> replayParam = new HashMap<>();
        replayParam.put("resultId", new String[]{first[0].id});
        QueryResult[] replay = new QueryResult[1];
        String replayContent = service.simpleQueryWithMultiValueParam(replayParam, result -> {
            replay[0] = result;
            return new DirectReadLogExporter().export(result);
        });
        assertNotSame(first[0], replay[0], "重复导出也应从磁盘重建请求对象");
        assertTrue(replay[0].logPacks instanceof FileStoredLogPacks, "已完成页面应流式读取磁盘结果");
        assertTrue(replay[0].indexesMap.isEmpty(), "重复导出不需要加载索引");
        assertTrue(replayContent.contains("first"), "重复导出应返回同一页内容:" + replayContent);
        assertEquals(nextId, replay[0].nextId, "重复导出不应生成新的续查ID");

        Map<String, String[]> nextParam = new HashMap<>();
        nextParam.put("resultId", new String[]{nextId});
        QueryResult[] second = new QueryResult[1];
        String content = service.simpleQueryWithMultiValueParam(nextParam, result -> {
            second[0] = result;
            assertFalse(result.indexesMap.isEmpty(), "续页应从磁盘恢复查询索引");
            assertFalse(result.context.indexesMap.isEmpty(), "续页应从磁盘恢复日志索引");
            return new DirectReadLogExporter().export(result);
        });

        assertTrue(content.contains("second"), "释放索引后续页仍应正确读取:" + content);
        assertTrue(second[0].indexesMap.isEmpty(), "第二页结束后应再次释放查询索引");
        assertTrue(second[0].context.indexesMap.isEmpty(), "第二页结束后应再次释放日志索引");
    }

    @Test
    void testFiltersRestoredForDiskContinuation() throws Exception {
        File good = newLogFile("good.log", new String[]{
                "2026-11-11 16:00:01 INFO t1 u1 {c}-TAG-border_start-",
                "2026-11-11 16:00:02 INFO t1 u1 {c}-first allowed",
                "2026-11-11 16:00:03 INFO t1 u1 {c}-TAG-border_end-",
                "2026-11-11 16:00:04 INFO t1 u2 {c}-TAG-border_start-",
                "2026-11-11 16:00:05 INFO t1 u2 {c}-second rejected",
                "2026-11-11 16:00:06 INFO t1 u2 {c}-TAG-border_end-",
                "2026-11-11 16:00:07 INFO t1 u3 {c}-TAG-border_start-",
                "2026-11-11 16:00:08 INFO t1 u3 {c}-third allowed",
                "2026-11-11 16:00:09 INFO t1 u3 {c}-TAG-border_end-",
        });
        service = newService(Arrays.asList(good));
        Map<String, String[]> param = new HashMap<>();
        param.put("fromTime", new String[]{"2026-11-11 16:00:00"});
        param.put("toTime", new String[]{"2026-11-11 16:01:00"});
        param.put("countLimit", new String[]{"1"});
        param.put("syncScan", new String[]{"true"});
        param.put("filter-containsKey", new String[]{"allowed"});
        QueryResult[] first = new QueryResult[1];

        String nextId = service.simpleQueryWithMultiValueParam(param, result -> {
            first[0] = result;
            return result.nextId;
        });
        assertNotNull(nextId);
        assertFalse(first[0].context.filters.isEmpty(), "首页应使用请求过滤器");

        Map<String, String[]> nextParam = new HashMap<>();
        nextParam.put("resultId", new String[]{nextId});
        QueryResult[] second = new QueryResult[1];
        String content = service.simpleQueryWithMultiValueParam(nextParam, result -> {
            second[0] = result;
            return new DirectReadLogExporter().export(result);
        });

        assertNotSame(first[0].context, second[0].context, "续页上下文应从磁盘重建");
        assertFalse(second[0].context.filters.isEmpty(), "续页应重建过滤器");
        assertEquals(first[0].context.queryParam.getFromTime(), second[0].context.queryParam.getFromTime());
        assertEquals(first[0].context.queryParam.getToTime(), second[0].context.queryParam.getToTime());
        assertTrue(content.contains("third allowed"), "续页应返回下一条匹配记录:" + content);
        assertFalse(content.contains("second rejected"), "续页不应跳过持久化请求中的过滤条件:" + content);
    }

    @Test
    void testDefaultCountLimitPreservedForDiskContinuation() throws Exception {
        File good = newLogFile("good.log", new String[]{
                "2026-11-11 16:00:01 INFO t1 u1 {c}-first",
                "2026-11-11 16:00:02 INFO t1 u2 {c}-second",
                "2026-11-11 16:00:03 INFO t1 u3 {c}-third",
        });
        LogCollectConfig config = newConfig()
                .withDefaultMaxResultCount(1);
        service = newService(Arrays.asList(good), config);
        Map<String, String[]> param = new HashMap<>();
        param.put("fromTime", new String[]{"2026-11-11 16:00:00"});
        param.put("toTime", new String[]{"2026-11-11 16:01:00"});
        param.put("syncScan", new String[]{"true"});
        String nextId = service.simpleQueryWithMultiValueParam(param, result -> result.nextId);
        assertNotNull(nextId);

        config.defaultMaxResultCount = 2;
        Map<String, String[]> nextParam = new HashMap<>();
        nextParam.put("resultId", new String[]{nextId});
        QueryResult[] second = new QueryResult[1];
        String content = service.simpleQueryWithMultiValueParam(nextParam, result -> {
            second[0] = result;
            return new DirectReadLogExporter().export(result);
        });

        assertEquals(1, second[0].context.queryParam.getCountLimit(), "续页应使用首页生效时的默认结果上限");
        assertEquals(1, second[0].logPacks.size(), "配置变化不应改变续页每页条数");
        assertTrue(content.contains("second"), "续页应返回下一条记录:" + content);
    }

    @Test
    void testConcurrentContinuationRequestsShareOneDiskPage() throws Exception {
        File good = newLogFile("good.log", new String[]{
                "2026-11-11 16:00:01 INFO t1 u1 {c}-TAG-border_start-",
                "2026-11-11 16:00:02 INFO t1 u1 {c}-first",
                "2026-11-11 16:00:03 INFO t1 u1 {c}-TAG-border_end-",
                "2026-11-11 16:00:04 INFO t1 u2 {c}-TAG-border_start-",
                "2026-11-11 16:00:05 INFO t1 u2 {c}-second",
                "2026-11-11 16:00:06 INFO t1 u2 {c}-TAG-border_end-",
                "2026-11-11 16:00:07 INFO t1 u3 {c}-TAG-border_start-",
                "2026-11-11 16:00:08 INFO t1 u3 {c}-third",
                "2026-11-11 16:00:09 INFO t1 u3 {c}-TAG-border_end-",
        });
        service = newService(Arrays.asList(good));
        Map<String, String[]> param = new HashMap<>();
        param.put("fromTime", new String[]{"2026-11-11 16:00:00"});
        param.put("toTime", new String[]{"2026-11-11 16:01:00"});
        param.put("countLimit", new String[]{"1"});
        param.put("syncScan", new String[]{"true"});
        String secondId = service.simpleQueryWithMultiValueParam(param, result -> result.nextId);
        assertNotNull(secondId);

        Map<String, String[]> nextParam = new HashMap<>();
        nextParam.put("resultId", new String[]{secondId});
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<String> first = executor.submit(() -> {
                ready.countDown();
                start.await();
                return service.simpleQueryWithMultiValueParam(nextParam, result -> result.nextId);
            });
            Future<String> second = executor.submit(() -> {
                ready.countDown();
                start.await();
                return service.simpleQueryWithMultiValueParam(nextParam, result -> result.nextId);
            });
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            assertEquals(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS),
                    "同一续查ID并发请求应复用同一个已完成页面");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void testIndexesReleasedWhenExporterFails() throws Exception {
        File good = newLogFile("good.log");
        service = newService(Arrays.asList(good));
        Map<String, String[]> param = new HashMap<>();
        param.put("fromTime", new String[]{"2026-11-11 16:00:00"});
        param.put("toTime", new String[]{"2026-11-11 16:01:00"});
        param.put("syncScan", new String[]{"true"});
        QueryResult[] result = new QueryResult[1];

        assertThrows(IllegalStateException.class, () -> service.simpleQueryWithMultiValueParam(param, queryResult -> {
            result[0] = queryResult;
            throw new IllegalStateException("export failed");
        }));

        assertTrue(result[0].indexesMap.isEmpty(), "导出异常后也应释放查询索引");
        assertTrue(result[0].context.indexesMap.isEmpty(), "导出异常后也应释放日志索引");
    }

    @Test
    void testMissingResultIdRejected() {
        service = newService(Arrays.asList());
        Map<String, String[]> param = new HashMap<>();
        param.put("resultId", new String[]{"0123456789abcdef0123456789abcdef"});
        LogException error = assertThrows(LogException.class,
                () -> service.simpleQueryWithMultiValueParam(param, new DirectReadLogExporter()));
        assertTrue(error.getMessage().contains("不存在或已过期"));
    }

    @Test
    void testExpiredResultIdRejectedBeforeSweep() throws Exception {
        File good = newLogFile("good.log", new String[]{
                "2026-11-11 16:00:01 INFO t1 u1 {c}-TAG-border_start-",
                "2026-11-11 16:00:02 INFO t1 u1 {c}-first",
                "2026-11-11 16:00:03 INFO t1 u1 {c}-TAG-border_end-",
                "2026-11-11 16:00:04 INFO t1 u2 {c}-TAG-border_start-",
                "2026-11-11 16:00:05 INFO t1 u2 {c}-second",
                "2026-11-11 16:00:06 INFO t1 u2 {c}-TAG-border_end-",
        });
        LogCollectConfig config = newConfig().withResultRetainSec(0);
        service = newService(Arrays.asList(good), config);
        Map<String, String[]> param = new HashMap<>();
        param.put("fromTime", new String[]{"2026-11-11 16:00:00"});
        param.put("toTime", new String[]{"2026-11-11 16:01:00"});
        param.put("countLimit", new String[]{"1"});
        param.put("syncScan", new String[]{"true"});
        String nextId = service.simpleQueryWithMultiValueParam(param, result -> result.nextId);
        assertNotNull(nextId);

        Map<String, String[]> nextParam = new HashMap<>();
        nextParam.put("resultId", new String[]{nextId});
        LogException error = assertThrows(LogException.class,
                () -> service.simpleQueryWithMultiValueParam(nextParam, new DirectReadLogExporter()));
        assertTrue(error.getMessage().contains("不存在或已过期"), "过期结果应在清扫前即失效");
    }

    @Test
    void testMultiDayHistoryFileDiscoveredAndBuilt() throws Exception {
        String[] lines = {
                "2026-11-25 23:59:58 INFO t1 u25 {c}-TAG-border_start-",
                "2026-11-25 23:59:59 INFO t1 u25 {c}-day25",
                "2026-11-25 23:59:59 INFO t1 u25 {c}-TAG-border_end-",
                "2026-11-26 00:00:01 INFO t1 u26 {c}-TAG-border_start-",
                "2026-11-26 00:00:02 INFO t1 u26 {c}-multi-day-content",
                "2026-11-26 00:00:03 INFO t1 u26 {c}-TAG-border_end-",
                "2026-11-27 23:59:58 INFO t1 u27 {c}-TAG-border_start-",
                "2026-11-27 23:59:59 INFO t1 u27 {c}-day27",
                "2026-11-27 23:59:59 INFO t1 u27 {c}-TAG-border_end-",
        };
        File history = newLogFile("app.log.2026-11-25.log", lines);
        LogCollectConfig config = newConfig();
        FileProvider provider = new DayBasedRollingFileProvider(dir.getAbsolutePath(),
                "app.log", "app.log.<?yyyy-MM-dd?>.log", config);
        service = LogCollector.query(config).build(provider);
        FileParam range = range("2026-11-26 00:00:00", "2026-11-26 00:00:04");

        String first = query(range);
        assertTrue(first.contains(history.getName()), "首次查询应发现当天文件名不存在的多日文件:" + first);
        assertTrue(first.contains("后台补建"), "首次查询应登记补建:" + first);
        assertFalse(metaOf(history).isFile());

        service.refreshIndexes(range);
        assertTrue(metaOf(history).isFile(), "预热应按实际时间范围刷新多日文件");

        String second = query(range);
        assertTrue(second.contains("u26"), "刷新后应查询到中间日期的日志:" + second);
        assertTrue(second.contains("multi-day-content"), "应返回多日文件中的目标正文:" + second);
        assertFalse(second.contains("无可用索引"), "补建后应命中磁盘索引:" + second);
    }

    @Test
    void testMissingDayCandidatesShownInDiagnostics() throws Exception {
        newLogFile("app.log.2026-11-25.log", new String[]{
                "2026-11-25 16:00:01 INFO t1 u25 {c}-existing",
        });
        LogCollectConfig config = newConfig();
        FileProvider provider = new DayBasedRollingFileProvider(dir.getAbsolutePath(),
                "app.log", "app.log.<?yyyy-MM-dd?>.log", config);
        service = LogCollector.query(config).build(provider);
        Map<String, String[]> param = new HashMap<>();
        param.put("fromTime", new String[]{"2026-11-26 00:00:00"});
        param.put("toTime", new String[]{"2026-11-27 23:59:59"});

        String result = queryMessages(param);

        assertTrue(result.contains("[前] 文件:{选中=0, 未匹配=2, 可查范围=0}"), "应统计缺失日志文件的天数:" + result);
        assertTrue(result.contains("[异常] 文件:{问题=无匹配的日志文件, 说明=2026-11-26: "
                + "app.log.2026-11-26.log / app.log.2026-11-26.log.zip}"), result);
        assertTrue(result.contains("[异常] 文件:{问题=无匹配的日志文件, 说明=2026-11-27: "
                + "app.log.2026-11-27.log / app.log.2026-11-27.log.zip}"), result);
    }

    // ********************内部工具********************

    private LogCollectConfig newConfig() {
        return new LogCollectConfig(LINE_REGEX, TAG_REGEX, TIME_FORMAT)
                .withLogCharset("UTF-8")
                .withLogTempDir(new File(dir, "service-temp-" + java.util.UUID.randomUUID()).getAbsolutePath());
    }

    private QueryService newService(Iterable<File> files) {
        LogCollectConfig config = newConfig();
        return newService(files, config);
    }

    private QueryService newService(Iterable<File> files, LogCollectConfig config) {
        FileProvider provider = param -> {
            LinkedHashSet<File> set = new LinkedHashSet<>();
            files.forEach(set::add);
            return set;
        };
        return LogCollector.query(config).build(provider);
    }

    private File newLogFile(String name) throws Exception {
        return newLogFile(name, LINES);
    }

    private File newLogFile(String name, String[] lines) throws Exception {
        File file = new File(dir, name);
        StringBuilder sb = new StringBuilder();
        for (String line : lines) {
            sb.append(line).append("\r\n");
        }
        Files.write(file.toPath(), sb.toString().getBytes(StandardCharsets.UTF_8));
        return file;
    }

    private File metaOf(File logFile) {
        LogCollectConfig config = newConfig();
        return new File(DiskIndexStore.getIndexDir(config, logFile), DiskIndexStore.getIndexBaseName(config, logFile) + ".meta");
    }

    private String query() {
        return query(range("2026-11-11 16:00:00", "2026-11-11 16:01:00"));
    }

    private String queryMessages(Map<String, String[]> param) {
        return service.simpleQueryWithMultiValueParam(param, queryResult -> {
            ResultInfo info = new ResultInfo();
            LogExporter.setupResultInfo(queryResult, info);
            return info.msg.toString();
        });
    }

    private String query(FileParam range) {
        Map<String, String[]> param = new HashMap<>();
        param.put("fromTime", new String[]{range.getFromTime().format(DateTimeFormatter.ofPattern(TIME_FORMAT))});
        param.put("toTime", new String[]{range.getToTime().format(DateTimeFormatter.ofPattern(TIME_FORMAT))});
        return service.simpleQueryWithMultiValueParam(param, new DirectReadLogExporter());
    }

    private FileParam range(String fromTime, String toTime) {
        FileParam param = new FileParam();
        param.setFromTime(fromTime, false);
        param.setToTime(toTime, false);
        return param;
    }

}
