package com.soybeany.log.collector.query.service;

import com.soybeany.log.collector.LogCollector;
import com.soybeany.log.collector.common.data.LogCollectConfig;
import com.soybeany.log.collector.common.service.DiskIndexStore;
import com.soybeany.log.collector.query.exporter.DirectReadLogExporter;
import com.soybeany.log.collector.query.provider.FileProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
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
        File file = new File(dir, name);
        StringBuilder sb = new StringBuilder();
        for (String line : LINES) {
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
        Map<String, String[]> param = new HashMap<>();
        param.put("fromTime", new String[]{"2026-11-11 16:00:00"});
        param.put("toTime", new String[]{"2026-11-11 16:01:00"});
        return service.simpleQueryWithMultiValueParam(param, new DirectReadLogExporter());
    }

}
