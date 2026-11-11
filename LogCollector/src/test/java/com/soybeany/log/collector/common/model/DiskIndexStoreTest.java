package com.soybeany.log.collector.common.model;

import com.soybeany.log.collector.common.data.LogCollectConfig;
import com.soybeany.log.collector.common.data.LogIndexes;
import com.soybeany.log.collector.common.service.LogIndexService;
import com.soybeany.log.collector.common.service.RangeService;
import com.soybeany.log.core.util.TimeUtils;
import com.soybeany.util.cache.IDataHolder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 磁盘索引的扫描写入/增量归并/恢复/增量补扫/失效重建 集成测试
 *
 * @author Soybeany
 * @date 2026/11/11
 */
class DiskIndexStoreTest {

    private static final String LINE_REGEX = "^(?<time>\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}) (?<level>INFO|WARN|ERROR) (?<thread>\\S+) (?<uid>\\S+) \\{(?<pos>.*?)}-(?<content>.*)";
    private static final String TAG_REGEX = "^TAG-(?<key>.+?)-(?<value>.*)";
    private static final String TIME_FORMAT = "yyyy-MM-dd HH:mm:ss";

    private static final String[] INIT_LINES = {
            "2026-11-11 16:00:01 INFO t1 u1 {c}-TAG-border_start-",
            "2026-11-11 16:00:02 INFO t1 u1 {c}-do something",
            "2026-11-11 16:00:03 INFO t1 u1 {c}-another thing",
    };
    private static final String[] APPEND_LINES = {
            "2026-11-11 16:00:04 INFO t1 u1 {c}-more content",
            "2026-11-11 16:00:05 INFO t1 u1 {c}-TAG-border_end-",
    };

    @TempDir
    File dir;

    private final List<String> msgs = new ArrayList<>();

    private LogCollectConfig newConfig(String lineRegex) {
        return new LogCollectConfig(lineRegex, TAG_REGEX, TIME_FORMAT)
                .withLogCharset("UTF-8");
    }

    private File newLogFile(String[] lines) throws IOException {
        File file = new File(dir, "test.log");
        writeLines(file, lines, false);
        return file;
    }

    private void writeLines(File file, String[] lines, boolean append) throws IOException {
        StringBuilder sb = new StringBuilder();
        for (String line : lines) {
            sb.append(line).append("\r\n");
        }
        StandardOpenOption[] options = append
                ? new StandardOpenOption[]{StandardOpenOption.CREATE, StandardOpenOption.APPEND}
                : new StandardOpenOption[]{StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE};
        Files.write(file.toPath(), sb.toString().getBytes(StandardCharsets.UTF_8), options);
    }

    private LogIndexService newService() {
        return new LogIndexService(newConfig(LINE_REGEX), new RangeService(newConfig(LINE_REGEX)));
    }

    private StubHolder holder() {
        return new StubHolder();
    }

    private LogIndexes scan(LogIndexService service, File file) {
        try {
            return service.updateAndGetIndexes(msgs::add, holder(), file);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private long millis(String time) {
        return TimeUtils.toMillis(LocalDateTime.parse(time, DateTimeFormatter.ofPattern(TIME_FORMAT)));
    }

    private long lineOffset(String[] lines, int index) {
        long offset = 0;
        for (int i = 0; i < index; i++) {
            offset += lines[i].length() + 2; // \r\n
        }
        return offset;
    }

    // ********************测试用例********************

    @Test
    void testFlushAndRestore() throws IOException {
        File file = newLogFile(INIT_LINES);
        scan(newService(), file);

        LogIndexes indexes = LogIndexes.restore(newConfig(LINE_REGEX), file);
        assertNotNull(indexes, "磁盘索引应能恢复");
        assertEquals(file.length(), indexes.scannedBytes, "恢复的扫描进度应与文件末尾对齐");
        // 未完成的包(u1无结束标签)应保留
        assertEquals(1, indexes.uidTempMap.size(), "未完成的临时包应持久化");
        assertTrue(indexes.uidTempMap.containsKey("u1-t1"));
        // 完整的uid索引不存在(包未结束)
        assertFalse(indexes.hasUid("u1"));
        // 时间索引应有3条(按秒)
        assertEquals(3, indexes.store.timeCount());
        assertEquals(millis("2026-11-11 16:00:01"), indexes.store.timeFirstKey());
        assertEquals(millis("2026-11-11 16:00:03"), indexes.store.timeLastKey());
        // ceiling语义
        assertEquals(0L, indexes.store.timeCeiling(millis("2026-11-11 16:00:01")), "首条记录应从字节0开始");
        assertEquals(lineOffset(INIT_LINES, 2), indexes.store.timeCeiling(millis("2026-11-11 16:00:02") + 999),
                "ceiling应命中下一秒(16:00:03)记录的起始字节");
    }

    @Test
    void testIncrementalScanAfterRestore() throws IOException {
        File file = newLogFile(INIT_LINES);
        scan(newService(), file);

        // 追加日志，模拟重启后(全新service与holder)
        writeLines(file, APPEND_LINES, true);
        List<String> msgs2 = new ArrayList<>();
        LogIndexService service2 = newService();
        LogIndexes indexes = service2.updateAndGetIndexes(msgs2::add, new StubHolder(), file);

        // 应从磁盘索引恢复，而非从0全量扫描
        assertTrue(msgs2.stream().anyMatch(msg -> msg.contains("已从磁盘索引恢复")), "应命中磁盘索引恢复:" + msgs2);
        assertFalse(msgs2.stream().anyMatch(msg -> msg.contains("已更新(0~")), "不应从0重新全量扫描:" + msgs2);
        assertEquals(file.length(), indexes.scannedBytes, "增量补扫后应扫到文件末尾");
        // 补扫后u1的包已完结，应进入uid索引
        assertTrue(indexes.hasUid("u1"), "补扫后应建立u1的uid索引");
        assertNotNull(indexes.store.getUidRanges("u1"));
        assertTrue(indexes.uidTempMap.isEmpty(), "补扫后不应残留临时包");
        assertEquals(5, indexes.store.timeCount(), "时间索引应包含增量全部条目");
    }

    @Test
    void testInvalidOnFileRewritten() throws IOException {
        File file = newLogFile(INIT_LINES);
        scan(newService(), file);
        // 覆盖文件(首行变化，模拟日志滚动)
        writeLines(file, new String[]{"2026-11-12 09:00:01 INFO t2 u2 {c}-TAG-border_start-"}, false);
        assertNull(LogIndexes.restore(newConfig(LINE_REGEX), file), "文件内容变更后索引应失效");
    }

    @Test
    void testInvalidOnConfigChanged() throws IOException {
        File file = newLogFile(INIT_LINES);
        scan(newService(), file);
        // 配置变更(不同行解析正则)
        LogCollectConfig changedConfig = newConfig(LINE_REGEX.replace("(?<uid>\\S+)", "(?<uid>[A-Za-z0-9]+)"));
        assertNull(LogIndexes.restore(changedConfig, file), "配置变更后索引应失效");
    }

    @Test
    void testInvalidOnFileTruncated() throws IOException {
        File file = newLogFile(INIT_LINES);
        scan(newService(), file);
        // 文件被截断变小
        writeLines(file, new String[]{"short"}, false);
        assertNull(LogIndexes.restore(newConfig(LINE_REGEX), file), "文件变小后索引应失效");
    }

    // ********************内部工具********************

    private static class StubHolder implements IDataHolder<LogIndexes> {
        private final Map<String, LogIndexes> map = new HashMap<>();

        @Override
        public LogIndexes put(String id, LogIndexes obj, int expiryInSec) {
            return map.put(id, obj);
        }

        @Override
        public LogIndexes get(String id) {
            return map.get(id);
        }

        @Override
        public LogIndexes remove(String id) {
            return map.remove(id);
        }

        @Override
        public Collection<LogIndexes> getAll() {
            return map.values();
        }

        @Override
        public void clear() {
            map.clear();
        }

        @Override
        public void close() {
        }
    }

}
