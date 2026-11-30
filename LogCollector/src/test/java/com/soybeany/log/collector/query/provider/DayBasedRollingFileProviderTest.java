package com.soybeany.log.collector.query.provider;

import com.soybeany.log.collector.common.data.LogCollectConfig;
import com.soybeany.log.collector.query.data.FileParam;
import com.soybeany.log.core.model.LogException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.Collections;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DayBasedRollingFileProviderTest {

    private static final String LINE_REGEX = "^(?<time>\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}) (?<level>INFO|WARN|ERROR) (?<thread>\\S+) (?<uid>\\S+) \\{(?<pos>.+?)}-(?<content>.*)";
    private static final String TIME_FORMAT = "yyyy-MM-dd HH:mm:ss";
    private static final String TODAY_FILE = "app.log";
    private static final String HISTORY_TEMPLATE = "app.log.<?yyyy-MM-dd?>.log";

    @TempDir
    File dir;

    @Test
    void testSelectsMultiDayFileByActualTimeRange() throws Exception {
        File multiDay = writeLog("app.log.2027-01-01.log",
                "2027-01-01 23:59:58 INFO t u1 {c}-day1",
                "2027-01-02 12:00:00 INFO t u2 {c}-day2",
                "2027-01-03 23:59:58 INFO t u3 {c}-day3");
        writeLog("app.log.2027-01-04.log", "2027-01-04 12:00:00 INFO t u4 {c}-day4");
        writeLog(TODAY_FILE, "2027-01-04 12:00:00 INFO t u4 {c}-fixed-rolling-name");
        writeLog("app.log.2026-12-20.log", "2026-12-20 12:00:00 INFO t u20 {c}-old");
        writeLog("other.log.2027-01-01.log", "2027-01-02 12:00:00 INFO t other {c}-other");

        Set<File> files = newProvider().onGetFiles(param("2027-01-02 00:00:00", "2027-01-02 23:59:59"));

        assertEquals(Collections.singleton(multiDay), files, "应按实际日志时间补选跨日文件，并排除仅覆盖其它日期的文件");
    }

    @Test
    void testRenamedMultiDayFileStillDiscovered() throws Exception {
        File original = writeLog("app.log.2026-11-25.log",
                "2026-11-25 23:59:58 INFO t u25 {c}-day25",
                "2026-11-27 23:59:58 INFO t u27 {c}-day27");
        DayBasedRollingFileProvider provider = newProvider();
        FileParam range = param("2026-11-26 00:00:00", "2026-11-26 23:59:59");
        assertEquals(Collections.singleton(original), provider.onGetFiles(range));

        File renamed = new File(dir, "app.log.2026-11-24.log");
        assertTrue(original.renameTo(renamed), "模拟日志框架重命名");

        assertEquals(Collections.singleton(renamed), provider.onGetFiles(range), "重命名后仍应按实际日志时间发现");
    }

    @Test
    void testExplicitFilesSkipDirectoryDiscovery() throws Exception {
        File explicit = writeLog("app.log.2026-11-20.log", "2026-11-20 12:00:00 INFO t u20 {c}-old");
        writeLog("app.log.2026-11-25.log",
                "2026-11-25 23:59:58 INFO t u25 {c}-day25",
                "2026-11-27 23:59:58 INFO t u27 {c}-day27");
        FileParam param = param("2026-11-26 00:00:00", "2026-11-26 23:59:59");
        param.setLogFiles(explicit.getAbsolutePath());

        Set<File> files = newProvider().onGetFiles(param);

        assertEquals(Collections.singleton(explicit), files, "显式指定文件时应保持原语义");
    }

    @Test
    void testCoverageCacheRefreshesAfterAppend() throws Exception {
        File multiDay = writeLog("app.log.2026-11-25.log",
                "2026-11-25 23:59:58 INFO t u25 {c}-day25",
                "2026-11-26 23:59:58 INFO t u26 {c}-day26");
        DayBasedRollingFileProvider provider = newProvider();

        assertTrue(provider.onGetFiles(param("2026-11-27 00:00:00", "2026-11-27 23:59:59")).isEmpty(),
                "尚未覆盖27日时不应选中");

        Files.write(multiDay.toPath(),
                "2026-11-27 23:59:58 INFO t u27 {c}-day27\r\n".getBytes(StandardCharsets.UTF_8),
                StandardOpenOption.APPEND);

        assertEquals(Collections.singleton(multiDay),
                provider.onGetFiles(param("2026-11-27 00:00:00", "2026-11-27 23:59:59")),
                "文件追加后应重新计算覆盖范围");
    }

    @Test
    void testFindsLastRecordAcrossTailBlocks() throws Exception {
        File multiDay = writeLog("app.log.2026-11-25.log",
                "2026-11-25 23:59:58 INFO t u25 {c}-day25",
                "2026-11-27 23:59:58 INFO t u27 {c}-day27");
        StringBuilder noise = new StringBuilder();
        for (int i = 0; i < 70000; i++) {
            noise.append("not a log line\r\n");
        }
        Files.write(multiDay.toPath(), noise.toString().getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);

        Set<File> files = newProvider().onGetFiles(param("2026-11-27 23:59:00", "2026-11-27 23:59:59"));

        assertEquals(Collections.singleton(multiDay), files, "末尾存在大量非日志行时仍应找到最后一条可解析记录");
    }

    @Test
    void testFindsHistoricalZipByArchiveNameWithoutExtracting() throws Exception {
        File zip = new File(dir, "app.log.2026-11-25.log.zip");
        try (ZipOutputStream output = new ZipOutputStream(Files.newOutputStream(zip.toPath()))) {
            output.putNextEntry(new ZipEntry("payload.log"));
            output.write("2026-11-25 12:00:00 INFO t u25 {c}-zip\r\n".getBytes(StandardCharsets.UTF_8));
            output.closeEntry();
        }

        Set<File> files = newProvider().onGetFiles(param("2026-11-25 00:00:00", "2026-11-25 23:59:59"));

        assertEquals(Collections.singleton(zip), files, "应按压缩包文件名日期发现ZIP，发现阶段不应解压");
    }

    @Test
    void testOnlyQueryPathEnforcesFileLimit() throws Exception {
        for (int day = 1; day <= 11; day++) {
            String date = String.format("2027-01-%02d", day);
            writeLog("app.log." + date + ".log", date + " 12:00:00 INFO t u" + day + " {c}-file" + day);
        }
        DayBasedRollingFileProvider provider = newProvider();
        FileParam background = param("2027-01-01 00:00:00", "2027-01-11 23:59:59");

        assertEquals(11, provider.onGetFiles(background).size(), "刷新和清扫不应受查询文件数上限阻断");
        assertThrows(LogException.class, () -> provider.onGetFiles(
                param("2027-01-01 00:00:00", "2027-01-11 23:59:59").asQuery()));
    }

    @Test
    void testListsMissingDailyCandidates() throws Exception {
        writeLog("app.log.2026-11-25.log", "2026-11-25 12:00:00 INFO t u25 {c}-day25");
        DayBasedRollingFileProvider provider = newProvider();
        FileParam range = param("2026-11-25 00:00:00", "2026-11-27 23:59:59");
        Set<File> selected = provider.onGetFiles(range);

        assertEquals(Collections.singleton(new File(dir, "app.log.2026-11-25.log")), selected);
        assertEquals(java.util.Arrays.asList(
                "2026-11-26: app.log.2026-11-26.log / app.log.2026-11-26.log.zip",
                "2026-11-27: app.log.2026-11-27.log / app.log.2026-11-27.log.zip"),
                provider.onGetMissingFiles(range, selected));
    }

    @Test
    void testProvidesIndexDirWithoutMatchingLogFiles() {
        DayBasedRollingFileProvider provider = newProvider();

        assertEquals(Collections.singleton(new File(dir, "logpicker-index")), provider.onGetIndexDirs(),
                "没有命中日志文件时也应能发现索引目录，以便清扫窗口外索引");
    }

    @Test
    void testProvidesConfiguredIndexDir() {
        File snapshotDir = new File(dir, "snapshots");
        LogCollectConfig config = new LogCollectConfig(LINE_REGEX, "^TAG-(?<key>.+?)-(?<value>.*)", TIME_FORMAT)
                .withLogCharset("UTF-8")
                .withIndexSnapshotDir(snapshotDir.getAbsolutePath());
        DayBasedRollingFileProvider provider = new DayBasedRollingFileProvider(dir.getAbsolutePath(),
                TODAY_FILE, HISTORY_TEMPLATE, config);

        assertEquals(Collections.singleton(snapshotDir), provider.onGetIndexDirs());
    }

    private DayBasedRollingFileProvider newProvider() {
        LogCollectConfig config = new LogCollectConfig(LINE_REGEX, "^TAG-(?<key>.+?)-(?<value>.*)", TIME_FORMAT)
                .withLogCharset("UTF-8");
        return new DayBasedRollingFileProvider(dir.getAbsolutePath(), TODAY_FILE, HISTORY_TEMPLATE, config);
    }

    private FileParam param(String fromTime, String toTime) {
        FileParam param = new FileParam();
        param.setFromTime(fromTime, false);
        param.setToTime(toTime, false);
        return param;
    }

    private File writeLog(String name, String... lines) throws Exception {
        File file = new File(dir, name);
        StringBuilder content = new StringBuilder();
        for (String line : lines) {
            content.append(line).append("\r\n");
        }
        Files.write(file.toPath(), content.toString().getBytes(StandardCharsets.UTF_8));
        return file;
    }
}
