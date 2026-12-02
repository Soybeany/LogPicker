package com.soybeany.log.collector.query.service;

import com.soybeany.log.collector.LogCollector;
import com.soybeany.log.collector.common.data.LogCollectConfig;
import com.soybeany.log.collector.query.exporter.LogExporter;
import com.soybeany.log.collector.query.provider.FileProvider;
import com.soybeany.log.core.model.ResultInfo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * msg 分节布局基线：逐行锁定 前/中/后/异常 的行序、行名与口径。<br/>
 * 数字、时间、临时目录与分页id归一化成占位符，其余任何文案改动都会在此失败
 */
class QueryMsgBaselineTest {

    private static final String LINE_REGEX = "^(?<time>\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}) (?<level>INFO|WARN|ERROR) (?<thread>\\S+) (?<uid>\\S+) \\{(?<pos>.+?)}-(?<content>.*)";
    private static final String TAG_REGEX = "^TAG-(?<key>.+?)-(?<value>.*)";
    private static final String TIME_FORMAT = "yyyy-MM-dd HH:mm:ss";

    /**
     * 各类诊断行的固定骨架，出现新行、缺行或换序都会打破断言
     */
    private static final String TIMING_FIRST_PAGE = "[后] 耗时:{总=<N>ms, 前.文件发现=<N>ms, 前.索引准备=<N>ms, "
            + "中.日志读取=<N>ms, 中.过滤=<N>ms, 中.结果整理=<N>ms, 落盘=<N>ms, 其他=<N>ms}";
    private static final String READ_STATS = "[中] 读取:{加载包=<N>, 查询字节=<N>B, 过滤检查=<N>, 过滤掉=<N>}";
    private static final String REMAINING = "[后] 剩余:{UID=<N>, 范围文件=<N>, 范围段=<N>, 未用结果=<N>, 临时记录=<N>}";

    @TempDir
    File dir;

    private QueryService service;

    @AfterEach
    void tearDown() throws Exception {
        if (null != service) {
            service.close();
            service = null;
        }
    }

    @Test
    void testNormalHitLayout() throws Exception {
        File a = newLogFile("a.log", pack("u1", "/pay", "hit-a"));
        File b = newLogFile("b.log", pack("u2", "/pay", "hit-b"));
        service = newService(Arrays.asList(a, b));
        service.refreshIndexes(1);
        Map<String, String[]> param = base();
        param.put("tags-url", new String[]{"/pay"});

        assertEquals(Arrays.asList(
                "[前] 参数-请求:{countLimit=<N>, fromTime=<TIME>, tags-url=/pay, toTime=<TIME>}",
                "[前] 参数-生效:{fromTime=<TIME>, toTime=<TIME>, countLimit=<N>, uidCount=<N>, syncScan=false, logFiles=<N>}",
                "[前] 文件:{选中=<N>, 未匹配=<N>, 可查范围=<N>}",
                "[前] 索引:{命中=<N>, 缺失=<N>, 后台补建=<N>, 同步补扫=<N>, 异常=<N>}",
                "[前] 索引-明细:{文件=“a.log”, 状态=已加载, 进度=<N>B/<N>B(<N>%), 覆盖=<TIME>~<TIME>}",
                "[前] 索引-明细:{文件=“b.log”, 状态=已加载, 进度=<N>B/<N>B(<N>%), 覆盖=<TIME>~<TIME>}",
                READ_STATS,
                "[后] 结果:{本页=<N>, 上限=<N>, 下一页=false}",
                REMAINING,
                "[后] 结论:{判定=候选数据已穷尽}",
                TIMING_FIRST_PAGE,
                "[异常] 参数:{未识别=tags-url=/pay, 说明=仅支持 fromTime/toTime/countLimit/logFiles/uidList/syncScan/resultId 与 tag-*/filter-*/exporter-*}"),
                render(param));
    }

    @Test
    void testPendingIndexLayout() throws Exception {
        File c = newLogFile("c.log", pack("u1", "/pay", "hit-c"));
        service = newService(Collections.singletonList(c));

        assertEquals(Arrays.asList(
                "[前] 参数-请求:{countLimit=<N>, fromTime=<TIME>, toTime=<TIME>}",
                "[前] 参数-生效:{fromTime=<TIME>, toTime=<TIME>, countLimit=<N>, uidCount=<N>, syncScan=false, logFiles=<N>}",
                "[前] 文件:{选中=<N>, 未匹配=<N>, 可查范围=<N>}",
                "[前] 索引:{命中=<N>, 缺失=<N>, 后台补建=<N>, 同步补扫=<N>, 异常=<N>}",
                "[前] 索引-明细:{文件=“c.log”, 状态=无可用索引, 进度=<N>B/<N>B(<N>%)}",
                READ_STATS,
                "[后] 结果:{本页=<N>, 上限=<N>, 下一页=false}",
                REMAINING,
                "[后] 结论:{判定=无可用索引，未执行搜索}",
                "[后] 耗时:{总=<N>ms, 前.文件发现=<N>ms, 前.索引准备=<N>ms, 中.日志读取=<N>ms, 中.结果整理=<N>ms, 落盘=<N>ms, 其他=<N>ms}",
                "[异常] 索引:{文件=“<DIR>/c.log”, 问题=无可用索引, 进度=<N>B/<N>B(<N>%), "
                        + "处理=下一轮定时刷新自动补建；急用可加 syncScan=true 或调用 POST /query/refreshIndexes?dates=yyyy-MM-dd}"),
                render(base()));
    }

    @Test
    void testSyncScanLayout() throws Exception {
        File d = newLogFile("d.log", pack("u1", "/pay", "hit-d"));
        service = newService(Collections.singletonList(d));
        Map<String, String[]> param = base();
        param.put("syncScan", new String[]{"true"});

        assertEquals(Arrays.asList(
                "[前] 参数-请求:{countLimit=<N>, fromTime=<TIME>, syncScan=true, toTime=<TIME>}",
                "[前] 参数-生效:{fromTime=<TIME>, toTime=<TIME>, countLimit=<N>, uidCount=<N>, syncScan=true, logFiles=<N>}",
                "[前] 文件:{选中=<N>, 未匹配=<N>, 可查范围=<N>}",
                "[前] 索引:{命中=<N>, 缺失=<N>, 后台补建=<N>, 同步补扫=<N>, 异常=<N>}",
                "[前] 索引-明细:{文件=“d.log”, 状态=已同步补扫, 进度=<N>B/<N>B(<N>%), 补扫=<N>ms, 覆盖=<TIME>~<TIME>}",
                READ_STATS,
                "[后] 结果:{本页=<N>, 上限=<N>, 下一页=false}",
                REMAINING,
                "[后] 结论:{判定=候选数据已穷尽}",
                TIMING_FIRST_PAGE,
                "[异常] 无"), render(param));
    }

    @Test
    void testZipLayout() throws Exception {
        File zip = writeZip(pack("u1", "/pay", "hit-zip"), pack("u2", "/pay", "hit-zip2"));
        service = newService(Collections.singletonList(zip));
        service.refreshIndexes(1);

        assertEquals(Arrays.asList(
                "[前] 参数-请求:{countLimit=<N>, fromTime=<TIME>, toTime=<TIME>}",
                "[前] 参数-生效:{fromTime=<TIME>, toTime=<TIME>, countLimit=<N>, uidCount=<N>, syncScan=false, logFiles=<N>}",
                "[前] 文件:{选中=<N>, 未匹配=<N>, 可查范围=<N>}",
                "[前] 索引:{命中=<N>, 缺失=<N>, 后台补建=<N>, 同步补扫=<N>, 异常=<N>}",
                "[前] 索引-明细:{文件=“history.zip”, 状态=已加载, 进度=<N>B/<N>B(<N>%), 解压后=<N>B, 源文件=<N>B, 覆盖=<TIME>~<TIME>}",
                READ_STATS,
                "[后] 结果:{本页=<N>, 上限=<N>, 下一页=false}",
                REMAINING,
                "[后] 结论:{判定=候选数据已穷尽}",
                TIMING_FIRST_PAGE,
                "[异常] 无"), render(base()));
    }

    @Test
    void testContinuationLayout() throws Exception {
        File e = newLogFile("e.log", merge(
                pack("u1", "/pay", "first"),
                pack("u2", "/pay", "second"),
                pack("u3", "/pay", "third")));
        service = newService(Collections.singletonList(e));
        Map<String, String[]> param = base();
        param.put("countLimit", new String[]{"1"});
        param.put("syncScan", new String[]{"true"});

        List<String> firstPage = new ArrayList<>();
        String nextId = service.simpleQueryWithMultiValueParam(param, result -> {
            ResultInfo info = new ResultInfo();
            LogExporter.setupResultInfo(result, info);
            firstPage.addAll(normalize(info.msg));
            return info.nextResultId;
        });
        assertNotNull(nextId, "首页应可续查");
        assertEquals(Arrays.asList(
                "[前] 参数-请求:{countLimit=<N>, fromTime=<TIME>, syncScan=true, toTime=<TIME>}",
                "[前] 参数-生效:{fromTime=<TIME>, toTime=<TIME>, countLimit=<N>, uidCount=<N>, syncScan=true, logFiles=<N>}",
                "[前] 文件:{选中=<N>, 未匹配=<N>, 可查范围=<N>}",
                "[前] 索引:{命中=<N>, 缺失=<N>, 后台补建=<N>, 同步补扫=<N>, 异常=<N>}",
                "[前] 索引-明细:{文件=“e.log”, 状态=已同步补扫, 进度=<N>B/<N>B(<N>%), 补扫=<N>ms, 覆盖=<TIME>~<TIME>}",
                READ_STATS,
                "[后] 结果:{本页=<N>, 上限=<N>, 下一页=true}",
                REMAINING,
                "[后] 结论:{判定=已达结果上限且仍有候选数据(可用 nextResultId 续查)}",
                TIMING_FIRST_PAGE,
                "[异常] 无"), firstPage);

        // 续页不再执行文件发现与索引准备，耗时行只统计本页真实发生的阶段
        Map<String, String[]> next = new HashMap<>();
        next.put("resultId", new String[]{nextId});
        assertEquals(Arrays.asList(
                "[前] 参数-请求:{countLimit=<N>, fromTime=<TIME>, syncScan=true, toTime=<TIME>}",
                "[前] 参数-生效:{fromTime=<TIME>, toTime=<TIME>, countLimit=<N>, uidCount=<N>, syncScan=true, logFiles=<N>}",
                "[前] 文件:{选中=<N>, 未匹配=<N>, 可查范围=<N>}",
                "[前] 索引:{命中=<N>, 缺失=<N>, 后台补建=<N>, 同步补扫=<N>, 异常=<N>}",
                "[前] 索引-明细:{文件=“e.log”, 状态=已同步补扫, 进度=<N>B/<N>B(<N>%), 补扫=<N>ms, 覆盖=<TIME>~<TIME>}",
                READ_STATS,
                "[后] 结果:{本页=<N>, 上限=<N>, 下一页=true}",
                REMAINING,
                "[后] 结论:{判定=已达结果上限且仍有候选数据(可用 nextResultId 续查)}",
                "[后] 耗时:{总=<N>ms, 前.状态恢复=<N>ms, 中.日志读取=<N>ms, 中.过滤=<N>ms, 中.结果整理=<N>ms, 落盘=<N>ms, 其他=<N>ms}",
                "[异常] 无"), render(next));
    }

    @Test
    void testSkippedEmptyFileLayout() throws Exception {
        File empty = new File(dir, "empty.log");
        assertTrueCreated(empty);
        File good = newLogFile("good.log", pack("u1", "/pay", "hit-good"));
        service = newService(Arrays.asList(empty, good));
        service.refreshIndexes(1);

        assertEquals(Arrays.asList(
                "[前] 参数-请求:{countLimit=<N>, fromTime=<TIME>, toTime=<TIME>}",
                "[前] 参数-生效:{fromTime=<TIME>, toTime=<TIME>, countLimit=<N>, uidCount=<N>, syncScan=false, logFiles=<N>}",
                "[前] 文件:{选中=<N>, 未匹配=<N>, 可查范围=<N>}",
                "[前] 索引:{命中=<N>, 缺失=<N>, 后台补建=<N>, 同步补扫=<N>, 异常=<N>}",
                "[前] 索引-明细:{文件=“good.log”, 状态=已加载, 进度=<N>B/<N>B(<N>%), 覆盖=<TIME>~<TIME>}",
                READ_STATS,
                "[后] 结果:{本页=<N>, 上限=<N>, 下一页=false}",
                REMAINING,
                "[后] 结论:{判定=候选数据已穷尽}",
                TIMING_FIRST_PAGE,
                "[异常] 文件:{文件=“<DIR>/empty.log”, 问题=空文件(<N>B), 处理=本次已跳过该文件}"), render(base()));
    }

    @Test
    void testRecognizedTagsLayout() throws Exception {
        File g = newLogFile("g.log", merge(
                pack("u1", "/pay", "hit-g"),
                pack("u2", "/refund", "miss-g")));
        service = newService(Collections.singletonList(g));
        service.refreshIndexes(1);
        Map<String, String[]> param = base();
        param.put("tag-url", new String[]{"/pay"});
        param.put("tags-user", new String[]{"bob"});

        assertEquals(Arrays.asList(
                "[前] 参数-请求:{countLimit=<N>, fromTime=<TIME>, tag-url=/pay, tags-user=bob, toTime=<TIME>}",
                "[前] 参数-生效:{fromTime=<TIME>, toTime=<TIME>, countLimit=<N>, uidCount=<N>, syncScan=false, logFiles=<N>}",
                "[前] 标签:{索引型=无, 过滤型=[url]}",
                "[前] 文件:{选中=<N>, 未匹配=<N>, 可查范围=<N>}",
                "[前] 索引:{命中=<N>, 缺失=<N>, 后台补建=<N>, 同步补扫=<N>, 异常=<N>}",
                "[前] 索引-明细:{文件=“g.log”, 状态=已加载, 进度=<N>B/<N>B(<N>%), 覆盖=<TIME>~<TIME>}",
                READ_STATS,
                "[后] 结果:{本页=<N>, 上限=<N>, 下一页=false}",
                REMAINING,
                "[后] 结论:{判定=候选数据已穷尽}",
                TIMING_FIRST_PAGE,
                "[异常] 参数:{未识别=tags-user=bob, 说明=仅支持 fromTime/toTime/countLimit/logFiles/uidList/syncScan/resultId 与 tag-*/filter-*/exporter-*}"),
                render(param));
    }

    // ********************内部工具********************

    private List<String> render(Map<String, String[]> param) {
        return service.simpleQueryWithMultiValueParam(param, result -> {
            ResultInfo info = new ResultInfo();
            LogExporter.setupResultInfo(result, info);
            return normalize(info.msg);
        });
    }

    private List<String> normalize(List<String> messages) {
        List<String> result = new ArrayList<>();
        String windowsDir = dir.getAbsolutePath().replace('\\', '/');
        for (String message : messages) {
            String text = message.replace(dir.getAbsolutePath(), "<DIR>").replace(windowsDir, "<DIR>")
                    .replace('\\', '/');
            text = text.replaceAll("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}", "<TIME>");
            text = text.replaceAll("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}", "<UUID>");
            text = text.replaceAll("(?i)service-temp-[0-9a-zA-Z-]+", "<TEMP>");
            text = text.replaceAll("(?i)[0-9a-f]{32}", "<ID>");
            text = text.replaceAll("\\d+(\\.\\d+)?", "<N>");
            result.add(text);
        }
        return result;
    }

    private Map<String, String[]> base() {
        Map<String, String[]> param = new HashMap<>();
        param.put("fromTime", new String[]{"2026-11-11 16:00:00"});
        param.put("toTime", new String[]{"2026-11-11 16:01:00"});
        param.put("countLimit", new String[]{"10"});
        return param;
    }

    private String[] pack(String uid, String url, String content) {
        return new String[]{
                "2026-11-11 16:00:01 INFO t1 " + uid + " {c}-TAG-border_start-",
                "2026-11-11 16:00:01 INFO t1 " + uid + " {c}-TAG-url-" + url,
                "2026-11-11 16:00:02 INFO t1 " + uid + " {c}-" + content,
                "2026-11-11 16:00:03 INFO t1 " + uid + " {c}-TAG-border_end-",
        };
    }

    private String[] merge(String[]... packs) {
        List<String> all = new ArrayList<>();
        for (String[] pack : packs) {
            all.addAll(Arrays.asList(pack));
        }
        return all.toArray(new String[0]);
    }

    private void assertTrueCreated(File file) {
        try {
            Files.createFile(file.toPath());
        } catch (Exception e) {
            throw new IllegalStateException("无法创建空文件:" + file, e);
        }
    }

    private File newLogFile(String name, String[] lines) throws Exception {
        StringBuilder builder = new StringBuilder();
        for (String line : lines) {
            builder.append(line).append("\r\n");
        }
        File file = new File(dir, name);
        Files.write(file.toPath(), builder.toString().getBytes(StandardCharsets.UTF_8));
        return file;
    }

    private File writeZip(String[]... packs) throws Exception {
        StringBuilder content = new StringBuilder();
        for (String[] pack : packs) {
            for (String line : pack) {
                content.append(line).append("\r\n");
            }
        }
        File file = new File(dir, "history.zip");
        try (ZipOutputStream output = new ZipOutputStream(Files.newOutputStream(file.toPath()))) {
            output.putNextEntry(new ZipEntry("payload.log"));
            output.write(content.toString().getBytes(StandardCharsets.UTF_8));
            output.closeEntry();
        }
        return file;
    }

    private QueryService newService(Iterable<File> files) {
        LogCollectConfig config = new LogCollectConfig(LINE_REGEX, TAG_REGEX, TIME_FORMAT)
                .withLogCharset("UTF-8")
                .withLogTempDir(new File(dir, "service-temp-" + UUID.randomUUID()).getAbsolutePath());
        FileProvider provider = param -> {
            LinkedHashSet<File> set = new LinkedHashSet<>();
            files.forEach(set::add);
            return set;
        };
        return LogCollector.query(config).build(provider);
    }

}
