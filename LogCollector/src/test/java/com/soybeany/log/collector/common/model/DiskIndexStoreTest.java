package com.soybeany.log.collector.common.model;

import com.soybeany.log.collector.common.data.LogCollectConfig;
import com.soybeany.log.collector.common.data.LogIndexes;
import com.soybeany.log.collector.common.service.DiskIndexStore;
import com.soybeany.log.collector.common.service.LogIndexService;
import com.soybeany.log.collector.common.service.RangeService;
import com.soybeany.log.core.model.FileRange;
import com.soybeany.log.core.util.TimeUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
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
    private static final String[] PACK2_LINES = {
            "2026-11-11 16:00:06 INFO t1 u1 {c}-TAG-border_start-",
            "2026-11-11 16:00:07 INFO t1 u1 {c}-second trace part",
            "2026-11-11 16:00:08 INFO t1 u1 {c}-TAG-border_end-",
    };
    private static final String[] TAG_LINES = {
            "2026-11-11 16:00:01 INFO t1 u1 {c}-TAG-border_start-",
            "2026-11-11 16:00:02 INFO t1 u1 {c}-TAG-url-/test",
            "2026-11-11 16:00:03 INFO t1 u1 {c}-TAG-border_end-",
    };

    @TempDir
    File dir;

    private final List<String> msgs = new ArrayList<>();

    private static LogCollectConfig newConfig(String lineRegex) {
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

    private LogIndexes scan(LogIndexService service, File file) {
        try {
            return service.updateAndGetIndexes(msgs::add, file);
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

    /**
     * 日志文件对应的索引基础文件名(日期前缀 + md5)
     */
    private static String baseNameOf(File logFile) throws Exception {
        return DiskIndexStore.getIndexBaseName(newConfig(LINE_REGEX), logFile);
    }

    /**
     * 索引目录中属于指定基础名的全部文件
     */
    private static List<File> groupFiles(File indexDir, String base) {
        File[] files = indexDir.listFiles(f -> f.isFile() && f.getName().startsWith(base));
        return null == files ? Collections.emptyList() : new ArrayList<>(Arrays.asList(files));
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
    void testIndexFileNamesUseFirstLogDatePrefix() throws Exception {
        File file = newLogFile(concat(new String[]{"not a log line"}, INIT_LINES));
        scan(newService(), file);
        File indexDir = DiskIndexStore.getIndexDir(newConfig(LINE_REGEX), file);
        String base = baseNameOf(file);

        assertTrue(base.startsWith("2026-11-11_"), "日期应取首条可解析日志记录的日期");
        assertTrue(new File(indexDir, base + ".meta").isFile());
        assertFalse(new File(indexDir, DiskIndexStore.getStoreKey(file) + ".meta").exists(), "新索引不应使用无日期前缀的文件名");

        writeLines(file, APPEND_LINES, true);
        LogIndexes restored = LogIndexes.restore(newConfig(LINE_REGEX), file);
        assertNotNull(restored);
        assertEquals(base, baseNameOf(file), "追加日志后日期前缀应保持稳定");
    }

    @Test
    void testIncrementalScanAfterRestore() throws IOException {
        File file = newLogFile(INIT_LINES);
        scan(newService(), file);

        // 追加日志，模拟重启后(全新service与holder)
        writeLines(file, APPEND_LINES, true);
        List<String> msgs2 = new ArrayList<>();
        LogIndexService service2 = newService();
        LogIndexes indexes = service2.updateAndGetIndexes(msgs2::add, file);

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
    void testIncrementalFlushAppendsSegmentWithoutRewritingOldSegment() throws Exception {
        File file = newLogFile(INIT_LINES);
        scan(newService(), file);
        File indexDir = DiskIndexStore.getIndexDir(newConfig(LINE_REGEX), file);
        String base = baseNameOf(file);
        File firstSegment = new File(indexDir, base + ".time.g1");
        long firstLength = firstSegment.length();
        byte[] firstBytes = Files.readAllBytes(firstSegment.toPath());

        writeLines(file, APPEND_LINES, true);
        scan(newService(), file);

        LogIndexes restored = LogIndexes.restore(newConfig(LINE_REGEX), file);
        assertNotNull(restored);
        assertEquals(2, restored.store.segmentCount(), "第二次flush应新增独立增量段");
        assertEquals(5, restored.store.timeCount(), "逻辑时间索引应合并两段");
        assertEquals(firstLength, firstSegment.length(), "旧段不应被重写");
        assertArrayEquals(firstBytes, Files.readAllBytes(firstSegment.toPath()), "旧段内容应保持不变");
        assertTrue(new File(indexDir, base + ".time.g2").isFile(), "新段应使用下一代文件");
    }

    @Test
    void testManySmallFlushesCompactSegments() throws Exception {
        File file = newLogFile(INIT_LINES);
        scan(newService(), file);
        for (int i = 0; i < 16; i++) {
            writeLines(file, new String[]{
                    String.format("2026-11-11 16:%02d:00 INFO t%d u%d {c}-compact-%d", i, i, i, i)
            }, true);
            scan(newService(), file);
        }
        File indexDir = DiskIndexStore.getIndexDir(newConfig(LINE_REGEX), file);
        String base = baseNameOf(file);

        LogIndexes restored = LogIndexes.restore(newConfig(LINE_REGEX), file);
        assertNotNull(restored);
        assertTrue(restored.store.segmentCount() <= 8, "多次小flush后段数应被归并阈值控制");
        assertEquals(19, restored.store.timeCount(), "归并后应保留全部时间索引");
        assertFalse(new File(indexDir, base + ".time.g1").isFile(), "首次归并后旧段应删除");
    }

    @Test
    void testInvalidOnFileRewritten() throws Exception {
        File file = newLogFile(INIT_LINES);
        scan(newService(), file);
        File indexDir = DiskIndexStore.getIndexDir(newConfig(LINE_REGEX), file);
        String oldBase = baseNameOf(file);
        // 覆盖文件(首行变化，模拟日志滚动)
        writeLines(file, new String[]{"2026-11-12 09:00:01 INFO t2 u2 {c}-TAG-border_start-"}, false);
        assertNull(LogIndexes.restore(newConfig(LINE_REGEX), file), "文件内容变更后索引应失效");
        assertEquals(0, groupFiles(indexDir, oldBase).size(), "旧日期前缀的失效索引应被清理");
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

    @Test
    void testUidRangesMergedAcrossFlushBoundary() throws IOException {
        // pack1(u1完整)扫描并flush进磁盘索引
        File file = newLogFile(INIT_LINES);
        writeLines(file, APPEND_LINES, true);
        LogIndexService service = newService();
        LogIndexes indexes = service.updateAndGetIndexes(msgs::add, file);

        // pack2(同uid u1)进入下一次增量扫描并归并到磁盘
        writeLines(file, PACK2_LINES, true);
        service.updateAndGetIndexes(msgs::add, file);
        indexes = LogIndexes.restore(newConfig(LINE_REGEX), file);
        assertNotNull(indexes);

        // 两次flush写入的uid范围应可从最新磁盘索引完整读取
        LinkedList<FileRange> ranges = indexes.store.getUidRanges("u1");
        String[] allLines = concat(INIT_LINES, concat(APPEND_LINES, PACK2_LINES));
        long pack2Start = lineOffset(allLines, INIT_LINES.length + APPEND_LINES.length);
        assertEquals(2, ranges.size(), "uid范围应合并磁盘与增量两部分:" + ranges);
        assertEquals(0L, ranges.get(0).from, "第一段应为磁盘部分的pack1范围");
        assertEquals(pack2Start, ranges.get(1).from, "第二段应为增量部分的pack2范围");
        // 批量筛选应命中已落盘的uid
        Set<String> filtered = indexes.store.filterExistingUids(Arrays.asList("u1", "not-exist"));
        assertEquals(Collections.singleton("u1"), filtered, "批量筛选应合并磁盘与增量判断:" + filtered);
        assertTrue(indexes.store.containUid("u1"));
        assertFalse(indexes.store.containUid("not-exist"));
    }

    @Test
    void testSelfHealAfterGenAdvanced() throws IOException {
        // 第一次flush(gen1)，查询端持有旧代引用
        File file = newLogFile(INIT_LINES);
        LogIndexService service = newService();
        service.updateAndGetIndexes(msgs::add, file);
        LogIndexes queryIndexes = LogIndexes.restore(newConfig(LINE_REGEX), file);

        // 第二次flush(gen2)，旧代(gen1)文件被删除
        writeLines(file, APPEND_LINES, true);
        service.updateAndGetIndexes(msgs::add, file);

        // 旧实例的读取应自愈成功(自动重读meta并切换代际)
        assertEquals(millis("2026-11-11 16:00:05"), queryIndexes.store.timeLastKey(), "时间索引应自愈读取到最新代际");
        assertTrue(queryIndexes.store.containUid("u1"), "自愈后uid索引应可读");
        assertNotNull(queryIndexes.store.getUidRanges("u1"), "自愈后uid范围应可读");
        assertEquals(file.length(), queryIndexes.store.getScannedBytes(), "自愈后应采用最新代际的扫描进度");
    }

    @Test
    void testSweepDeletesGroupWhenLogFileDeleted() throws Exception {
        File file = newLogFile(INIT_LINES);
        scan(newService(), file);
        File indexDir = DiskIndexStore.getIndexDir(newConfig(LINE_REGEX), file);
        String base = baseNameOf(file);
        assertTrue(groupFiles(indexDir, base).size() > 0, "清扫前应有索引文件");

        // 日志文件被滚动删除，meta已超过阈值时整组索引应被清扫
        assertTrue(file.delete());
        File metaFile = new File(indexDir, base + ".meta");
        assertTrue(metaFile.setLastModified(System.currentTimeMillis() - 2 * 3600_000L));
        DiskIndexStore.sweepIndexDir(indexDir, 3600_000L);
        assertEquals(0, groupFiles(indexDir, base).size(), "日志删除后整组索引应被清扫");
    }

    @Test
    void testSweepKeepsFreshGroupOfExistingLogFile() throws Exception {
        File file = newLogFile(INIT_LINES);
        scan(newService(), file);
        File indexDir = DiskIndexStore.getIndexDir(newConfig(LINE_REGEX), file);
        String base = baseNameOf(file);

        // 日志文件存在且meta新鲜，清扫后整组保留
        DiskIndexStore.sweepIndexDir(indexDir, 3600_000L);
        Set<String> remainNames = new HashSet<>();
        for (File f : groupFiles(indexDir, base)) {
            remainNames.add(f.getName());
        }
        assertTrue(remainNames.contains(base + ".meta"), "有效meta应保留:" + remainNames);
        assertTrue(remainNames.contains(base + ".time.g1"), "当前代际文件应保留:" + remainNames);
    }

    @Test
    void testSweepExpiresExistingLogIndexOutsideRefreshWindow() throws Exception {
        File file = newLogFile(INIT_LINES);
        scan(newService(), file);
        File indexDir = DiskIndexStore.getIndexDir(newConfig(LINE_REGEX), file);
        String base = baseNameOf(file);

        DiskIndexStore.sweepIndexDir(indexDir, 3600_000L, Collections.singleton(file));
        assertTrue(groupFiles(indexDir, base).size() > 0, "窗口内索引应保留");

        DiskIndexStore.sweepIndexDir(indexDir, 3600_000L, Collections.emptySet());
        assertTrue(file.isFile(), "测试应保持源日志存在");
        assertEquals(0, groupFiles(indexDir, base).size(), "普通日志超出刷新窗口后应立即过期删除，与ZIP一致");
    }

    @Test
    void testSweepRemovesCrashLeftoversAboveCurrentGen() throws Exception {
        File file = newLogFile(INIT_LINES);
        scan(newService(), file);
        File indexDir = DiskIndexStore.getIndexDir(newConfig(LINE_REGEX), file);
        String base = baseNameOf(file);

        // 模拟flush中断残留：meta临时文件与超代际文件(均拨到2小时前)
        File metaTmp = new File(indexDir, base + ".meta.tmp");
        File staleGen = new File(indexDir, base + ".time.g99");
        assertTrue(metaTmp.createNewFile());
        assertTrue(staleGen.createNewFile());
        long past = System.currentTimeMillis() - 2 * 3600_000L;
        assertTrue(metaTmp.setLastModified(past));
        assertTrue(staleGen.setLastModified(past));

        DiskIndexStore.sweepIndexDir(indexDir, 3600_000L);
        assertFalse(metaTmp.exists(), "meta临时文件应被清扫");
        assertFalse(staleGen.exists(), "超代际残留文件应被清扫");
        assertTrue(new File(indexDir, base + ".meta").exists(), "有效meta应保留");
        assertTrue(new File(indexDir, base + ".time.g1").exists(), "当前代际文件应保留");
    }

    @Test
    @Timeout(5)
    void testSingleTagValueFlushedExactlyOnce() throws Exception {
        LogCollectConfig config = newConfig(LINE_REGEX).withTagsToIndex(Collections.singleton("url"));
        File file = newLogFile(TAG_LINES);
        LogIndexService service = new LogIndexService(config, new RangeService(config));
        service.updateAndGetIndexes(msgs::add, file);

        LogIndexes restored = LogIndexes.restore(config, file);
        assertNotNull(restored, "索引恢复失败:" + msgs);
        List<String> values = new ArrayList<>();
        restored.store.forEachTag("url", (value, uids) -> {
            values.add(value);
            assertEquals(Collections.singleton("u1"), uids);
        });
        assertEquals(Collections.singletonList("/test"), values, "单个tag值只能写一条记录");

        File indexDir = DiskIndexStore.getIndexDir(config, file);
        String base = baseNameOf(file);
        assertEquals(26L, new File(indexDir, base + ".tag.g1").length(), "tag记录应只写入一次");
        assertEquals(8L, new File(indexDir, base + ".tagoff.g1").length(), "tag偏移应只有一条");
    }

    @Test
    void testTagFlushMergesMultipleValuesAndKeys() throws Exception {
        LogCollectConfig config = newConfig(LINE_REGEX).withTagsToIndex(Arrays.asList("url", "method"));
        File file = newLogFile(new String[]{
                "2026-11-11 16:00:01 INFO t1 u1 {c}-TAG-border_start-",
                "2026-11-11 16:00:02 INFO t1 u1 {c}-TAG-url-/b",
                "2026-11-11 16:00:03 INFO t1 u1 {c}-TAG-url-/a",
                "2026-11-11 16:00:04 INFO t1 u1 {c}-TAG-method-get",
                "2026-11-11 16:00:05 INFO t1 u1 {c}-TAG-border_end-",
        });
        LogIndexService service = new LogIndexService(config, new RangeService(config));
        service.updateAndGetIndexes(msgs::add, file);
        writeLines(file, new String[]{
                "2026-11-11 16:00:06 INFO t2 u2 {c}-TAG-border_start-",
                "2026-11-11 16:00:07 INFO t2 u2 {c}-TAG-url-/c",
                "2026-11-11 16:00:08 INFO t2 u2 {c}-TAG-url-/a",
                "2026-11-11 16:00:09 INFO t2 u2 {c}-TAG-method-post",
                "2026-11-11 16:00:10 INFO t2 u2 {c}-TAG-border_end-",
        }, true);
        service.updateAndGetIndexes(msgs::add, file);

        LogIndexes restored = LogIndexes.restore(config, file);
        assertNotNull(restored, "索引恢复失败:" + msgs);
        Map<String, Set<String>> urls = new LinkedHashMap<>();
        restored.store.forEachTag("url", urls::put);
        Map<String, Set<String>> expectedUrls = new LinkedHashMap<>();
        expectedUrls.put("/a", new HashSet<>(Arrays.asList("u1", "u2")));
        expectedUrls.put("/b", Collections.singleton("u1"));
        expectedUrls.put("/c", Collections.singleton("u2"));
        assertEquals(expectedUrls, urls, "tag值应按顺序归并且同值uid不重复");

        Map<String, Set<String>> methods = new LinkedHashMap<>();
        restored.store.forEachTag("method", methods::put);
        Map<String, Set<String>> expectedMethods = new LinkedHashMap<>();
        expectedMethods.put("get", Collections.singleton("u1"));
        expectedMethods.put("post", Collections.singleton("u2"));
        assertEquals(expectedMethods, methods, "切换tag key后应继续写入后续值");

        File indexDir = DiskIndexStore.getIndexDir(config, file);
        String base = baseNameOf(file);
        assertEquals(24L, new File(indexDir, base + ".tagoff.g1").length(), "首次flush应写3条标签偏移");
        assertEquals(24L, new File(indexDir, base + ".tagoff.g2").length(), "第二次flush应追加自身3条标签偏移");
        assertEquals(2, restored.store.segmentCount(), "未达到归并阈值时应保留独立增量段");
    }

    @Test
    void testSweepDeletesStaleGroupWithoutMeta() throws Exception {
        File indexDir = new File(dir, "logpicker-index");
        assertTrue((indexDir.mkdirs() || indexDir.isDirectory()));
        String base = baseNameOf(new File(dir, "ghost.log"));
        // 无meta的半成品组：全部过期时删除；存在新鲜文件时保留
        File staleFile = new File(indexDir, base + ".time.g1");
        assertTrue(staleFile.createNewFile());
        assertTrue(staleFile.setLastModified(System.currentTimeMillis() - 2 * 3600_000L));

        DiskIndexStore.sweepIndexDir(indexDir, 3600_000L);
        assertFalse(staleFile.exists(), "无meta且全部过期的半成品组应被清扫");

        File freshFile = new File(indexDir, base + ".uid.g1");
        assertTrue(freshFile.createNewFile());
        DiskIndexStore.sweepIndexDir(indexDir, 3600_000L);
        assertTrue(freshFile.exists(), "组内存在新鲜文件时不应清扫(可能正在首次flush)");
        assertTrue(freshFile.delete());
    }

    @Test
    void testIndexMigratedAfterRollingRename() throws Exception {
        File a = newLogFile(INIT_LINES);
        writeLines(a, APPEND_LINES, true);
        scan(newService(), a);
        File indexDir = DiskIndexStore.getIndexDir(newConfig(LINE_REGEX), a);
        String oldBase = baseNameOf(a);

        // 模拟跨天滚动：当天文件a重命名为历史文件b，内容一字不变
        File b = new File(dir, "test.log.2026-11-12.log");
        assertTrue(a.renameTo(b), "模拟滚动重命名应成功");

        LogIndexes restored = LogIndexes.restore(newConfig(LINE_REGEX), b);
        assertNotNull(restored, "rename后应把旧索引组迁移到新文件名，避免全量重建");
        assertEquals(b.length(), restored.scannedBytes, "扫描进度应完整保留");
        assertTrue(restored.hasUid("u1"), "迁移后的索引应含完整uid索引");
        assertEquals(5, restored.store.timeCount(), "迁移后的索引应含全部时间记录");
        assertFalse(new File(indexDir, oldBase + ".meta").exists(), "旧组meta应已被迁走");
        assertTrue(new File(indexDir, baseNameOf(b) + ".meta").isFile(), "新组应使用日志日期前缀");
    }

    @Test
    void testMigrationWhenOldPathReoccupied() throws Exception {
        File a = newLogFile(INIT_LINES);
        writeLines(a, APPEND_LINES, true);
        scan(newService(), a);
        File b = new File(dir, "test.log.2026-11-12.log");
        assertTrue(a.renameTo(b));
        // logback滚动后新建同名当天文件
        writeLines(a, new String[]{"2026-11-13 08:00:01 INFO t9 u9 {c}-TAG-border_start-"}, false);

        assertNotNull(LogIndexes.restore(newConfig(LINE_REGEX), b), "旧路径被新文件占用时仍应迁移索引");
        assertNull(LogIndexes.restore(newConfig(LINE_REGEX), a), "新建的当天文件不应命中旧索引");
    }

    @Test
    void testNoMigrationOnContentMismatch() throws Exception {
        File a = newLogFile(INIT_LINES);
        writeLines(a, APPEND_LINES, true);
        scan(newService(), a);
        File b = new File(dir, "test.log.2026-11-12.log");
        assertTrue(a.renameTo(b));
        // 内容被覆盖(首行与长度都不同)，不应误认领旧索引
        writeLines(b, new String[]{"2026-11-13 08:00:01 INFO t9 u9 {c}-TAG-border_start-"}, false);

        assertNull(LogIndexes.restore(newConfig(LINE_REGEX), b), "内容不匹配时不应迁移旧索引");
    }

    // ********************内部工具********************

    private static String[] concat(String[] a, String[] b) {
        String[] result = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, result, a.length, b.length);
        return result;
    }

}
