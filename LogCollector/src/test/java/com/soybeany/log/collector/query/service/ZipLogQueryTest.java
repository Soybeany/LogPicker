package com.soybeany.log.collector.query.service;

import com.soybeany.log.collector.LogCollector;
import com.soybeany.log.collector.common.data.LogCollectConfig;
import com.soybeany.log.collector.common.model.LogFileRef;
import com.soybeany.log.collector.query.data.QueryResult;
import com.soybeany.log.collector.query.exporter.DirectReadLogExporter;
import com.soybeany.log.collector.query.provider.FileProvider;
import com.soybeany.log.core.model.LogException;
import com.soybeany.log.core.model.ResultInfo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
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
    void testCorruptZipIsReportedWithoutBlockingResult() throws Exception {
        File zip = new File(dir, "broken.zip");
        Files.write(zip.toPath(), "not a zip file".getBytes(StandardCharsets.UTF_8));
        service = newService(zip);

        String msg = service.simpleQueryWithMultiValueParam(param(true, 10),
                result -> String.join("\n", result.context.msgList));

        assertTrue(msg.contains("初始化失败"), "损坏ZIP应转化为可诊断的文件初始化失败:" + msg);
        assertTrue(msg.contains("broken.zip"));
    }

    private QueryService newService(File zip) {
        LogCollectConfig config = new LogCollectConfig(LINE_REGEX, TAG_REGEX, TIME_FORMAT)
                .withLogCharset("UTF-8");
        FileProvider provider = param -> Collections.singleton(zip);
        return LogCollector.query(config).build(provider);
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
