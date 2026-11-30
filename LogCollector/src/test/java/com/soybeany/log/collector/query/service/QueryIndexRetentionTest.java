package com.soybeany.log.collector.query.service;

import com.soybeany.log.collector.common.data.LogCollectConfig;
import com.soybeany.log.collector.common.service.RangeService;
import com.soybeany.log.collector.query.provider.FileProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QueryIndexRetentionTest {

    @TempDir
    File dir;

    @Test
    void testActiveAndRecentQueriesRetainIndexesOutsideWindow() throws Exception {
        File logFile = new File(dir, "history.log");
        assertTrue(logFile.createNewFile());
        LogCollectConfig config = new LogCollectConfig(
                "^(?<time>\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}) (?<level>INFO) (?<thread>\\S+) (?<uid>\\S+) \\{(?<pos>.+?)}-(?<content>.*)",
                "^TAG-(?<key>.+?)-(?<value>.*)", "yyyy-MM-dd HH:mm:ss");
        FileProvider provider = param -> Collections.emptySet();
        try (QueryResultService service = new QueryResultService(config, provider, Collections.emptyList(), new RangeService(config))) {
            assertFalse(service.collectRetainedIndexFiles(Collections.emptyList()).contains(logFile));

            AutoCloseable retained = service.retainIndexFiles(Collections.singleton(logFile));
            assertTrue(service.collectRetainedIndexFiles(Collections.emptyList()).contains(logFile), "在途查询应保护窗口外索引");
            retained.close();

            assertTrue(service.collectRetainedIndexFiles(Collections.emptyList()).contains(logFile), "查询结束后仍应保留最近使用的宽限期");
        }
    }

    @Test
    void testDeletedSourceDoesNotKeepIndexAfterQuery() throws Exception {
        File logFile = new File(dir, "deleted-history.log");
        assertTrue(logFile.createNewFile());
        FileProvider provider = param -> Collections.emptySet();
        try (QueryResultService service = newService(provider)) {
            try (AutoCloseable ignored = service.retainIndexFiles(Collections.singleton(logFile))) {
                assertTrue(logFile.isFile());
            }
            assertTrue(logFile.delete());
            assertFalse(service.collectRetainedIndexFiles(Collections.emptyList()).contains(logFile), "已删除源文件不应继续占用索引保留集合");
        }
    }

    private QueryResultService newService(FileProvider provider) {
        LogCollectConfig config = new LogCollectConfig(
                "^(?<time>\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}) (?<level>INFO) (?<thread>\\S+) (?<uid>\\S+) \\{(?<pos>.+?)}-(?<content>.*)",
                "^TAG-(?<key>.+?)-(?<value>.*)", "yyyy-MM-dd HH:mm:ss");
        return new QueryResultService(config, provider, Collections.emptyList(), new RangeService(config));
    }

}
