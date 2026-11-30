package com.soybeany.log.collector.query.service;

import com.soybeany.log.collector.LogCollector;
import com.soybeany.log.collector.common.data.LogCollectConfig;
import com.soybeany.log.collector.common.model.LogFileRef;
import com.soybeany.log.collector.query.data.QueryResult;
import com.soybeany.log.collector.query.exporter.DirectReadLogExporter;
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
import java.time.LocalDate;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ZipLogQueryTest {

    private static final String LINE_REGEX = "^(?<time>\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}) (?<level>INFO|WARN|ERROR) (?<thread>\\S+) (?<uid>\\S+) \\{(?<pos>.+?)}-(?<content>.*)";
    private static final String TAG_REGEX = "^TAG-(?<key>.+?)-(?<value>.*)";
    private static final String TIME_FORMAT = "yyyy-MM-dd HH:mm:ss";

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
    void testZipQueryPaginationAndIndexReuseAcrossCacheInstances() throws Exception {
        File zip = writeZip(new String[]{
                "2026-11-25 12:00:01 INFO t u1 {c}-TAG-border_start-",
                "2026-11-25 12:00:02 INFO t u1 {c}-first",
                "2026-11-25 12:00:03 INFO t u1 {c}-TAG-border_end-",
                "2026-11-25 12:00:04 INFO t u2 {c}-TAG-border_start-",
                "2026-11-25 12:00:05 INFO t u2 {c}-second",
                "2026-11-25 12:00:06 INFO t u2 {c}-TAG-border_end-",
                "2026-11-25 12:00:07 INFO t u3 {c}-TAG-border_start-",
                "2026-11-25 12:00:08 INFO t u3 {c}-third",
                "2026-11-25 12:00:09 INFO t u3 {c}-TAG-border_end-",
        });
        QueryResult[] first = new QueryResult[1];
        File[] firstData = new File[1];
        service = newService(zip);

        String nextId = service.simpleQueryWithMultiValueParam(param(true, 1), result -> {
            first[0] = result;
            LogFileRef ref = result.context.logFileRefs.get(zip);
            assertNotNull(ref);
            assertTrue(ref.isArchive());
            firstData[0] = ref.dataFile;
            assertTrue(firstData[0].isFile());
            return result.nextId;
        });
        assertNotNull(nextId, "ZIP查询应支持分页");

        Map<String, String[]> replayParam = new HashMap<>();
        replayParam.put("resultId", new String[]{first[0].id});
        String replay = service.simpleQueryWithMultiValueParam(replayParam, new DirectReadLogExporter());
        assertTrue(replay.contains("first"));
        assertFalse(replay.contains("second"));

        Map<String, String[]> nextParam = new HashMap<>();
        nextParam.put("resultId", new String[]{nextId});
        String second = service.simpleQueryWithMultiValueParam(nextParam, new DirectReadLogExporter());
        assertTrue(second.contains("second"), "ZIP续页应重新解压并读取临时文件:" + second);
        assertFalse(second.contains("first"));

        service.close();
        assertFalse(firstData[0].exists(), "服务关闭后应清理解压缓存");
        service = newService(zip);
        QueryResult[] reloaded = new QueryResult[1];
        String restarted = service.simpleQueryWithMultiValueParam(param(false, 10), result -> {
            reloaded[0] = result;
            LogFileRef ref = result.context.logFileRefs.get(zip);
            assertNotNull(ref);
            assertNotEquals(firstData[0], ref.dataFile, "新服务实例应重新解压到新临时路径");
            assertTrue(ref.dataFile.isFile());
            return new DirectReadLogExporter().export(result);
        });
        assertTrue(restarted.contains("first") && restarted.contains("second") && restarted.contains("third"));
        assertTrue(reloaded[0].context.msgList.stream().anyMatch(msg -> msg.contains("索引已从磁盘加载")),
                "新缓存路径应复用源ZIP的磁盘索引:" + reloaded[0].msgList);
    }

    @Test
    void testRefreshBuildsZipIndexForLaterQueries() throws Exception {
        File zip = writeZip(new String[]{
                "2026-11-25 12:00:01 INFO t u1 {c}-TAG-border_start-",
                "2026-11-25 12:00:02 INFO t u1 {c}-from-refresh",
                "2026-11-25 12:00:03 INFO t u1 {c}-TAG-border_end-",
        });
        service = newService(zip);

        service.refreshIndexes(3);
        QueryResult[] result = new QueryResult[1];
        String content = service.simpleQueryWithMultiValueParam(param(false, 10), queryResult -> {
            result[0] = queryResult;
            return new DirectReadLogExporter().export(queryResult);
        });

        assertTrue(content.contains("from-refresh"));
        assertTrue(result[0].context.msgList.stream().anyMatch(msg -> msg.contains("索引已从磁盘加载")),
                "定时刷新建立的ZIP索引应被后续查询复用:" + result[0].context.msgList);
    }

    @Test
    void testChangedZipIsRejectedOnContinuation() throws Exception {
        File zip = writeZip(new String[]{
                "2026-11-25 12:00:01 INFO t u1 {c}-TAG-border_start-",
                "2026-11-25 12:00:02 INFO t u1 {c}-first",
                "2026-11-25 12:00:03 INFO t u1 {c}-TAG-border_end-",
                "2026-11-25 12:00:04 INFO t u2 {c}-TAG-border_start-",
                "2026-11-25 12:00:05 INFO t u2 {c}-second",
                "2026-11-25 12:00:06 INFO t u2 {c}-TAG-border_end-",
        });
        service = newService(zip);
        String nextId = service.simpleQueryWithMultiValueParam(param(true, 1), result -> result.nextId);
        assertNotNull(nextId);

        long modified = zip.lastModified();
        writeZip(zip, new String[]{
                "2026-11-25 12:00:01 INFO t u1 {c}-TAG-border_start-",
                "2026-11-25 12:00:02 INFO t u1 {c}-first",
                "2026-11-25 12:00:03 INFO t u1 {c}-TAG-border_end-",
                "2026-11-25 12:00:04 INFO t u2 {c}-TAG-border_start-",
                "2026-11-25 12:00:05 INFO t u2 {c}-changed",
                "2026-11-25 12:00:06 INFO t u2 {c}-TAG-border_end-",
        });
        assertTrue(zip.setLastModified(modified + 2000));
        Map<String, String[]> nextParam = new HashMap<>();
        nextParam.put("resultId", new String[]{nextId});

        LogException error = assertThrows(LogException.class,
                () -> service.simpleQueryWithMultiValueParam(nextParam, new DirectReadLogExporter()));
        assertTrue(error.getMessage().contains("已发生变化"), "源ZIP变化后不能沿用旧字节范围:" + error);
    }

    @Test
    void testRecentZipIsIndexedAndSweptAfterSourceDeletion() throws Exception {
        LocalDate date = LocalDate.now().minusDays(1);
        String time = date + " 12:00:00";
        File zip = writeZip(new File(dir, "app.log." + date + ".log.zip"), new String[]{
                time + " INFO t u1 {c}-TAG-border_start-",
                time + " INFO t u1 {c}-automatic-zip",
                time + " INFO t u1 {c}-TAG-border_end-",
        });
        LogCollectConfig config = newConfig();
        DayBasedRollingFileProvider provider = new DayBasedRollingFileProvider(dir.getAbsolutePath(),
                "app.log", "app.log.<?yyyy-MM-dd?>.log", config);
        service = LogCollector.query(config).build(provider);
        File indexDir = provider.onGetIndexDirs().iterator().next();

        service.refreshIndexes(3);
        assertEquals(1, indexMetas(indexDir).length, "近3天刷新应自动解压ZIP并建立索引");
        service.sweepFiles(3);
        assertEquals(1, indexMetas(indexDir).length, "刷新窗口内的ZIP索引应保留");

        File[] extracted = new File[1];
        Map<String, String[]> queryParam = new HashMap<>();
        queryParam.put("fromTime", new String[]{time});
        queryParam.put("toTime", new String[]{date + " 12:01:00"});
        String content = service.simpleQueryWithMultiValueParam(queryParam, result -> {
            extracted[0] = result.context.logFileRefs.get(zip).dataFile;
            return new DirectReadLogExporter().export(result);
        });
        assertTrue(content.contains("automatic-zip"));
        assertTrue(extracted[0].isFile(), "查询应使用自动刷新解压出的文件");

        assertTrue(zip.delete(), "模拟历史ZIP被日志框架删除");
        service.sweepFiles(3);
        assertEquals(1, indexMetas(indexDir).length, "源ZIP删除后仍应等待与普通日志一致的meta阈值");
        File meta = indexMetas(indexDir)[0];
        assertTrue(meta.setLastModified(System.currentTimeMillis() - 3_600_001L));
        service.sweepFiles(3);
        assertEquals(0, indexMetas(indexDir).length, "meta超过1小时后应清扫失效ZIP索引");
        service.close();
        assertFalse(extracted[0].exists(), "服务关闭后应清理解压产物");
    }

    @Test
    void testZipIndexIsRetainedOutsideRefreshWindowLikePlainLogs() throws Exception {
        LocalDate date = LocalDate.now().minusDays(4);
        File zip = writeZip(new File(dir, "app.log." + date + ".log.zip"), new String[]{
                date + " 12:00:00 INFO t u1 {c}-TAG-border_start-",
                date + " 12:00:01 INFO t u1 {c}-old-zip",
                date + " 12:00:02 INFO t u1 {c}-TAG-border_end-",
        });
        LogCollectConfig config = newConfig();
        DayBasedRollingFileProvider provider = new DayBasedRollingFileProvider(dir.getAbsolutePath(),
                "app.log", "app.log.<?yyyy-MM-dd?>.log", config);
        service = LogCollector.query(config).build(provider);
        File indexDir = provider.onGetIndexDirs().iterator().next();

        service.refreshIndexes(5);
        assertEquals(1, indexMetas(indexDir).length, "扩大刷新窗口应能建立历史ZIP索引");

        service.sweepFiles(3);
        assertTrue(zip.isFile(), "测试应保持源ZIP存在");
        assertEquals(1, indexMetas(indexDir).length, "ZIP超出刷新窗口但源文件存在时应与普通日志一样保留索引");
    }

    @Test
    void testCorruptZipIsReportedWithoutBlockingResult() throws Exception {
        File zip = new File(dir, "broken.zip");
        Files.write(zip.toPath(), "not a zip file".getBytes(StandardCharsets.UTF_8));
        service = newService(zip);

        String msg = service.simpleQueryWithMultiValueParam(param(true, 10),
                result -> String.join("\n", result.context.msgList));

        assertTrue(msg.contains("初始化失败"), "损坏ZIP应转化为可诊断的文件初始化失败:" + msg);
        assertTrue(msg.contains("broken.zip"));
    }

    @Test
    void testConfiguredTempDirectoryAndCacheRetention() throws Exception {
        File zip = writeZip(new String[]{
                "2026-11-25 12:00:01 INFO t u1 {c}-TAG-border_start-",
                "2026-11-25 12:00:02 INFO t u1 {c}-configured-temp",
                "2026-11-25 12:00:03 INFO t u1 {c}-TAG-border_end-",
        });
        File tempDir = new File(dir, "configured-temp");
        LogCollectConfig config = newConfig()
                .withLogTempDir(tempDir.getAbsolutePath())
                .withZipCacheRetainSec(60);
        FileProvider provider = param -> Collections.singleton(zip);
        service = LogCollector.query(config).build(provider);

        String content = service.simpleQueryWithMultiValueParam(param(true, 10), result -> {
            File dataFile = result.context.logFileRefs.get(zip).dataFile;
            assertTrue(dataFile.toPath().startsWith(tempDir.toPath().resolve("logpicker-zip-cache")));
            return new DirectReadLogExporter().export(result);
        });

        assertTrue(content.contains("configured-temp"));
        File queryDir = new File(tempDir, "logpicker-query");
        File[] queryInstances = queryDir.listFiles();
        assertNotNull(queryInstances);
        assertEquals(1, queryInstances.length);
        File[] pages = queryInstances[0].listFiles(file -> file.getName().endsWith(".page"));
        assertNotNull(pages);
        assertEquals(1, pages.length);

        service.close();
        assertFalse(queryInstances[0].exists(), "关闭服务后应删除查询结果实例目录");
        File[] zipInstances = new File(tempDir, "logpicker-zip-cache").listFiles();
        assertNotNull(zipInstances);
        assertEquals(0, zipInstances.length, "关闭服务后应清空ZIP解压目录");
    }

    private QueryService newService(File zip) {
        LogCollectConfig config = newConfig();
        FileProvider provider = param -> Collections.singleton(zip);
        return LogCollector.query(config).build(provider);
    }

    private LogCollectConfig newConfig() {
        return new LogCollectConfig(LINE_REGEX, TAG_REGEX, TIME_FORMAT)
                .withLogCharset("UTF-8");
    }

    private File[] indexMetas(File indexDir) {
        File[] files = indexDir.listFiles(file -> file.isFile() && file.getName().endsWith(".meta"));
        return null == files ? new File[0] : files;
    }

    private Map<String, String[]> param(boolean syncScan, int countLimit) {
        Map<String, String[]> param = new HashMap<>();
        param.put("fromTime", new String[]{"2026-11-25 12:00:00"});
        param.put("toTime", new String[]{"2026-11-25 12:01:00"});
        param.put("syncScan", new String[]{String.valueOf(syncScan)});
        param.put("countLimit", new String[]{String.valueOf(countLimit)});
        return param;
    }

    private File writeZip(String[] lines) throws Exception {
        return writeZip(new File(dir, "history.zip"), lines);
    }

    private File writeZip(File file, String[] lines) throws Exception {
        StringBuilder content = new StringBuilder();
        for (String line : lines) {
            content.append(line).append("\r\n");
        }
        try (ZipOutputStream output = new ZipOutputStream(Files.newOutputStream(file.toPath()))) {
            output.putNextEntry(new ZipEntry("payload.log"));
            output.write(content.toString().getBytes(StandardCharsets.UTF_8));
            output.closeEntry();
        }
        return file;
    }

}
