package com.soybeany.log.collector.query.service;

import com.soybeany.log.collector.LogCollector;
import com.soybeany.log.collector.common.data.LogCollectConfig;
import com.soybeany.log.collector.common.service.DiskIndexStore;
import com.soybeany.log.collector.query.exporter.DirectReadLogExporter;
import com.soybeany.log.collector.query.data.FileParam;
import com.soybeany.log.collector.query.provider.DayBasedRollingFileProvider;
import com.soybeany.log.collector.query.provider.FileProvider;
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

import static org.junit.jupiter.api.Assertions.assertFalse;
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
        assertTrue(first.contains("后台补建队列"), "首次查询应提示已加入后台补建队列:" + first);
        assertFalse(metaOf(history).isFile(), "查询路径不应实时建索引");

        // 后台刷新消费队列
        service.refreshIndexes(1);
        assertTrue(metaOf(history).isFile(), "下一轮刷新应为队列中的文件建索引");

        String second = query();
        assertFalse(second.contains("尚无有效磁盘索引"), "补建后查询应命中磁盘索引:" + second);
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
        LogCollectConfig config = new LogCollectConfig(LINE_REGEX, TAG_REGEX, TIME_FORMAT)
                .withLogCharset("UTF-8");
        FileProvider provider = new DayBasedRollingFileProvider(dir.getAbsolutePath(),
                "app.log", "app.log.<?yyyy-MM-dd?>.log", config);
        service = LogCollector.query(config).build(provider);
        FileParam range = range("2026-11-26 00:00:00", "2026-11-26 00:00:04");

        String first = query(range);
        assertTrue(first.contains(history.getName()), "首次查询应发现当天文件名不存在的多日文件:" + first);
        assertTrue(first.contains("后台补建队列"), "首次查询应登记补建:" + first);
        assertFalse(metaOf(history).isFile());

        service.refreshIndexes(range);
        assertTrue(metaOf(history).isFile(), "预热应按实际时间范围刷新多日文件");

        String second = query(range);
        assertTrue(second.contains("u26"), "刷新后应查询到中间日期的日志:" + second);
        assertTrue(second.contains("multi-day-content"), "应返回多日文件中的目标正文:" + second);
        assertFalse(second.contains("尚无有效磁盘索引"), "补建后应命中磁盘索引:" + second);
    }

    // ********************内部工具********************

    private QueryService newService(Iterable<File> files) {
        LogCollectConfig config = new LogCollectConfig(LINE_REGEX, TAG_REGEX, TIME_FORMAT)
                .withLogCharset("UTF-8");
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
        LogCollectConfig config = new LogCollectConfig(LINE_REGEX, TAG_REGEX, TIME_FORMAT).withLogCharset("UTF-8");
        return new File(DiskIndexStore.getIndexDir(config, logFile), DiskIndexStore.getIndexBaseName(config, logFile) + ".meta");
    }

    private String query() {
        return query(range("2026-11-11 16:00:00", "2026-11-11 16:01:00"));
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
