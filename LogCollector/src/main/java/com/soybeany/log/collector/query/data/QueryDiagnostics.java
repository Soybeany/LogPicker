package com.soybeany.log.collector.query.data;

import com.soybeany.log.core.util.TimeUtils;

import java.io.Serializable;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.StringJoiner;

/**
 * 查询诊断信息：msg 的唯一事实来源。<br/>
 * 各处理阶段只登记事实，渲染时统一按 前/中/后/异常 分节输出；每行均为“标签:{k=v, …}”形态，
 * 保证顺序稳定、口径一致且可被程序解析
 */
public class QueryDiagnostics implements Serializable {

    private static final long serialVersionUID = 1L;

    private static final DateTimeFormatter TIME_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    /**
     * 索引滞后判定：未覆盖字节超过1MB，或覆盖比例低于99%
     */
    private static final long LAG_BYTES_THRESHOLD = 1024L * 1024;
    private static final int LAG_PERCENT_THRESHOLD = 99;
    /**
     * 耗时行的固定阶段顺序，未列出的阶段追加在末尾
     */
    private static final String[] PRE_STAGE_ORDER = {"前.文件发现", "前.状态恢复", "前.索引准备"};
    private static final String[] MID_STAGE_ORDER = {"中.日志读取", "中.过滤", "中.结果整理"};

    private static final String CATEGORY_PARAM = "参数";
    private static final String CATEGORY_FILE = "文件";
    private static final String CATEGORY_INDEX = "索引";
    private static final String CATEGORY_READ = "读取";
    private static final String CATEGORY_SAVE = "落盘";

    private static final String INDEX_ACTION = "下一轮定时刷新自动补建；急用可加 syncScan=true 或调用 POST /query/refreshIndexes?dates=yyyy-MM-dd";
    private static final String PARAM_ACTION = "仅支持 fromTime/toTime/countLimit/logFiles/uidList/syncScan/resultId 与 tag-*/filter-*/exporter-*";

    // ********************[前] 事实********************

    private String requestParamsText;
    private String effectiveParamsText;
    private final List<String> unrecognizedParams = new ArrayList<>();
    private final List<String> indexedTagKeys = new ArrayList<>();
    private final List<String> filteredTagKeys = new ArrayList<>();
    private int selectedFiles;
    private int missingFiles;
    private int rangeFiles;
    private final List<IndexFileInfo> indexFiles = new ArrayList<>();

    // ********************[中] 事实********************

    private long loadedLogPacks;
    private long filterChecks;
    private long filteredLogPacks;
    private long queryBytes;

    // ********************[后] 事实********************

    private int pageSize;
    private int countLimit;
    private boolean hasNext;
    private int remainingUids;
    private int remainingRangeFiles;
    private int remainingRanges;
    private int unusedResults;
    private int tempPacks;

    // ********************异常与计时********************

    private final Map<String, List<String>> anomalies = new LinkedHashMap<>();
    private final Map<String, Long> preStages = new LinkedHashMap<>();
    private final Map<String, Long> midStages = new LinkedHashMap<>();
    private transient long anchorNanos;
    private long preNanos;
    private long midNanos;
    private long saveNanos;

    // ****************************************[前]登记****************************************

    public void setRequestParams(String requestParamsText, String effectiveParamsText) {
        this.requestParamsText = requestParamsText;
        this.effectiveParamsText = effectiveParamsText;
    }

    public void addUnrecognizedParam(String description) {
        unrecognizedParams.add(description);
    }

    public void addIndexedTags(List<String> keys) {
        indexedTagKeys.addAll(keys);
    }

    public void addFilteredTags(List<String> keys) {
        filteredTagKeys.addAll(keys);
    }

    public void setSelectedFiles(int selectedFiles) {
        this.selectedFiles = selectedFiles;
    }

    /**
     * 查询范围内没有匹配到日志文件的一天
     */
    public void addMissingFile(String description) {
        missingFiles++;
        addAnomaly(CATEGORY_FILE, fields().add("问题", "无匹配的日志文件").add("说明", description).build());
    }

    public void setRangeFiles(int rangeFiles) {
        this.rangeFiles = rangeFiles;
    }

    public void recordPreStage(String name, long nanos) {
        preStages.merge(name, nanos, Long::sum);
    }

    /**
     * 开始登记一个文件的索引事实；未进入索引阶段的文件不要登记
     */
    public IndexFileInfo beginIndexFile(String name, String path) {
        IndexFileInfo info = new IndexFileInfo(name, path);
        indexFiles.add(info);
        return info;
    }

    // ****************************************[中]登记****************************************

    public void recordMidStage(String name, long nanos) {
        midStages.merge(name, nanos, Long::sum);
    }

    public void loadedLogPack() {
        loadedLogPacks++;
    }

    public void filterCheck(boolean filtered) {
        filterChecks++;
        if (filtered) {
            filteredLogPacks++;
        }
    }

    public void setQueryBytes(long queryBytes) {
        this.queryBytes = queryBytes;
    }

    public void addFileAnomaly(String path, String problem, String action) {
        addAnomaly(CATEGORY_FILE, fields().add("文件", quoted(path)).add("问题", problem).add("处理", action).build());
    }

    public void addIndexAnomaly(String path, String problem, String action) {
        addAnomaly(CATEGORY_INDEX, fields().add("文件", quoted(path)).add("问题", problem).add("处理", action).build());
    }

    public void addReadAnomaly(String path, String problem, String action) {
        addAnomaly(CATEGORY_READ, fields().add("文件", quoted(path)).add("问题", problem).add("处理", action).build());
    }

    public void addSaveAnomaly(String problem, String action) {
        addAnomaly(CATEGORY_SAVE, fields().add("问题", problem).add("处理", action).build());
    }

    // ****************************************[后]登记****************************************

    /**
     * 以进入查询的时刻为锚点，结束[前]段计时
     */
    public void markRequestStart(long entryNanos) {
        anchorNanos = entryNanos;
        preNanos = System.nanoTime() - entryNanos;
    }

    public void completeMidTiming() {
        if (anchorNanos > 0) {
            midNanos = System.nanoTime() - anchorNanos - preNanos;
        }
    }

    public void completeSaveTiming() {
        if (anchorNanos > 0) {
            saveNanos = System.nanoTime() - anchorNanos - preNanos - midNanos;
        }
    }

    public void setPageResult(int pageSize, int countLimit, boolean hasNext, int remainingUids,
                              int remainingRangeFiles, int remainingRanges, int unusedResults, int tempPacks) {
        this.pageSize = pageSize;
        this.countLimit = countLimit;
        this.hasNext = hasNext;
        this.remainingUids = remainingUids;
        this.remainingRangeFiles = remainingRangeFiles;
        this.remainingRanges = remainingRanges;
        this.unusedResults = unusedResults;
        this.tempPacks = tempPacks;
    }

    /**
     * 续查请求没有重新执行文件发现与索引准备，需丢弃上一页留下的阶段耗时，
     * 否则本页总耗时会小于累计阶段耗时，等式无法闭合
     */
    public void resetPreStages() {
        preStages.clear();
    }

    /**
     * 页面级事实每页重算：[中]的采样、页面结果数值、页面级计时与异常；[前]的事实跨页保留
     */
    public void resetPageStats() {
        loadedLogPacks = 0;
        filterChecks = 0;
        filteredLogPacks = 0;
        queryBytes = 0;
        midStages.clear();
        midNanos = 0;
        saveNanos = 0;
        pageSize = 0;
        hasNext = false;
        anomalies.remove(CATEGORY_READ);
        anomalies.remove(CATEGORY_SAVE);
    }

    // ****************************************渲染****************************************

    public List<String> render() {
        List<String> lines = new ArrayList<>();
        renderPre(lines);
        renderMid(lines);
        renderPost(lines);
        renderAnomalies(lines);
        return lines;
    }

    // ********************[前]渲染********************

    private void renderPre(List<String> lines) {
        if (null != requestParamsText) {
            lines.add("[前] 参数-请求:" + requestParamsText);
        }
        if (null != effectiveParamsText) {
            lines.add("[前] 参数-生效:" + effectiveParamsText);
        }
        if (!indexedTagKeys.isEmpty() || !filteredTagKeys.isEmpty()) {
            lines.add("[前] 标签:" + fields().add("索引型", renderKeys(indexedTagKeys))
                    .add("过滤型", renderKeys(filteredTagKeys)).build());
        }
        lines.add("[前] 文件:" + fields().add("选中", selectedFiles).add("未匹配", missingFiles)
                .add("可查范围", rangeFiles).build());
        lines.add("[前] 索引:" + renderIndexSummary());
        for (IndexFileInfo info : indexFiles) {
            if (IndexStatus.ERROR != info.status) {
                lines.add("[前] 索引-明细:" + info.renderDetail());
            }
        }
    }

    private String renderIndexSummary() {
        int hits = 0, misses = 0, pending = 0, sync = 0, errors = 0;
        for (IndexFileInfo info : indexFiles) {
            switch (info.status) {
                case LOADED:
                    hits++;
                    break;
                case SYNC_BUILT:
                    hits++;
                    sync++;
                    break;
                case NO_INDEX:
                    misses++;
                    if (info.pending) {
                        pending++;
                    }
                    break;
                case ERROR:
                    errors++;
                    break;
                default:
            }
        }
        return fields().add("命中", hits).add("缺失", misses).add("后台补建", pending)
                .add("同步补扫", sync).add("异常", errors).build();
    }

    private static String renderKeys(List<String> keys) {
        return keys.isEmpty() ? "无" : keys.toString();
    }

    // ********************[中]渲染********************

    private void renderMid(List<String> lines) {
        lines.add("[中] 读取:" + fields().add("加载包", loadedLogPacks).add("查询字节", formatBytes(queryBytes))
                .add("过滤检查", filterChecks).add("过滤掉", filteredLogPacks).build());
    }

    // ********************[后]渲染********************

    private void renderPost(List<String> lines) {
        lines.add("[后] 结果:" + fields().add("本页", pageSize).add("上限", countLimit)
                .add("下一页", hasNext).build());
        lines.add("[后] 剩余:" + fields().add("UID", remainingUids).add("范围文件", remainingRangeFiles)
                .add("范围段", remainingRanges).add("未用结果", unusedResults).add("临时记录", tempPacks).build());
        lines.add("[后] 结论:" + renderConclusion());
        lines.add("[后] 耗时:" + renderTimings());
    }

    private String renderConclusion() {
        String verdict;
        if (0 == pageSize && countFilesWithoutIndex() > 0) {
            verdict = "无可用索引，未执行搜索";
        } else if (0 == pageSize && 0 == rangeFiles) {
            verdict = "无可用查询范围";
        } else if (0 == pageSize && filteredLogPacks > 0) {
            verdict = "命中项全部被过滤条件排除";
        } else if (hasNext) {
            verdict = "已达结果上限且仍有候选数据(可用 nextResultId 续查)";
        } else {
            verdict = "候选数据已穷尽";
        }
        return fields().add("判定", verdict).build();
    }

    private String renderTimings() {
        long total = 0 == anchorNanos ? 0 : System.nanoTime() - anchorNanos;
        long other = Math.max(0, total - preNanos - midNanos - saveNanos);
        Fields fields = fields().add("总", formatMillis(total));
        appendStages(fields, PRE_STAGE_ORDER, preStages);
        appendStages(fields, MID_STAGE_ORDER, midStages);
        return fields.add("落盘", formatMillis(saveNanos)).add("其他", formatMillis(other)).build();
    }

    /**
     * 按固定顺序渲染阶段耗时：登记顺序受执行分支影响，直接输出会让同一名目的行在不同请求间跳动
     */
    private static void appendStages(Fields fields, String[] order, Map<String, Long> stages) {
        for (String name : order) {
            Long nanos = stages.get(name);
            if (null != nanos) {
                fields.add(name, formatMillis(nanos));
            }
        }
        stages.forEach((name, nanos) -> {
            if (!contains(order, name)) {
                fields.add(name, formatMillis(nanos));
            }
        });
    }

    private static boolean contains(String[] values, String value) {
        for (String item : values) {
            if (item.equals(value)) {
                return true;
            }
        }
        return false;
    }

    // ********************异常渲染********************

    /**
     * 异常按类别沉底：参数 → 文件 → 索引 → 读取 → 落盘，全部由已登记事实派生
     */
    private void renderAnomalies(List<String> lines) {
        if (!unrecognizedParams.isEmpty()) {
            lines.add("[异常] " + CATEGORY_PARAM + ":" + fields().add("未识别", String.join(", ", unrecognizedParams))
                    .add("说明", PARAM_ACTION).build());
        }
        appendAnomalies(lines, CATEGORY_FILE);
        for (IndexFileInfo info : indexFiles) {
            info.renderAnomalies(lines);
        }
        appendAnomalies(lines, CATEGORY_INDEX);
        appendAnomalies(lines, CATEGORY_READ);
        appendAnomalies(lines, CATEGORY_SAVE);
        if (lines.stream().noneMatch(line -> line.startsWith("[异常]"))) {
            lines.add("[异常] 无");
        }
    }

    private void appendAnomalies(List<String> lines, String category) {
        List<String> details = anomalies.get(category);
        if (null == details) {
            return;
        }
        for (String detail : details) {
            lines.add("[异常] " + category + ":" + detail);
        }
    }

    private void addAnomaly(String category, String detail) {
        anomalies.computeIfAbsent(category, key -> new ArrayList<>()).add(detail);
    }

    // ********************索引文件事实********************

    /**
     * 单个日志文件的索引事实：明细行与异常行都由它派生，避免同一事实多处登记
     */
    public static class IndexFileInfo implements Serializable {

        private static final long serialVersionUID = 1L;

        public final String name;
        public final String path;
        private boolean archive;
        private long sourceBytes;
        private long dataBytes;
        private long scannedBytes;
        private long coverFromMillis = -1L;
        private long coverToMillis = -1L;
        private long syncNanos;
        private IndexStatus status = IndexStatus.LOADED;
        private boolean pending;
        private String error;
        private String action;

        IndexFileInfo(String name, String path) {
            this.name = name;
            this.path = path;
        }

        public void setArchive(boolean archive) {
            this.archive = archive;
        }

        public void setBytes(long sourceBytes, long dataBytes) {
            this.sourceBytes = sourceBytes;
            this.dataBytes = dataBytes;
        }

        public void setScannedBytes(long scannedBytes) {
            this.scannedBytes = scannedBytes;
        }

        public void setCover(long fromMillis, long toMillis) {
            this.coverFromMillis = fromMillis;
            this.coverToMillis = toMillis;
        }

        public void setSyncNanos(long syncNanos) {
            this.syncNanos = syncNanos;
        }

        public void setStatus(IndexStatus status) {
            this.status = status;
        }

        public void setPending(boolean pending) {
            this.pending = pending;
        }

        public void setError(String error) {
            this.error = error;
        }

        /**
         * 覆盖默认的处理建议，如补建队列已满时需引导手动刷新
         */
        public void setAction(String action) {
            this.action = action;
        }

        private String renderDetail() {
            Fields fields = fields().add("文件", quoted(name)).add("状态", statusText())
                    .add("进度", progress());
            if (IndexStatus.SYNC_BUILT == status) {
                fields.add("补扫", formatMillis(syncNanos));
            }
            if (archive) {
                fields.add("解压后", formatBytes(dataBytes)).add("源文件", formatBytes(sourceBytes));
            }
            if (coverFromMillis > 0 && coverToMillis > 0) {
                fields.add("覆盖", TimeUtils.fromMillis(coverFromMillis).format(TIME_FORMATTER)
                        + "~" + TimeUtils.fromMillis(coverToMillis).format(TIME_FORMATTER));
            }
            return fields.build();
        }

        private String statusText() {
            switch (status) {
                case SYNC_BUILT:
                    return "已同步补扫";
                case NO_INDEX:
                    return "无可用索引";
                case ERROR:
                    return "初始化失败";
                default:
                    return "已加载";
            }
        }

        private void renderAnomalies(List<String> lines) {
            if (IndexStatus.ERROR == status) {
                lines.add("[异常] 索引:" + fields().add("文件", quoted(path)).add("问题", "初始化失败(" + error + ")")
                        .add("处理", "该文件本次不参与查询").build());
                return;
            }
            if (IndexStatus.NO_INDEX == status) {
                lines.add("[异常] 索引:" + fields().add("文件", quoted(path)).add("问题", "无可用索引")
                        .add("进度", progress()).add("处理", null != action ? action : INDEX_ACTION).build());
                return;
            }
            long uncovered = Math.max(0, dataBytes - scannedBytes);
            int percent = coverPercent();
            if (0 == uncovered || uncovered <= LAG_BYTES_THRESHOLD && percent >= LAG_PERCENT_THRESHOLD) {
                return;
            }
            String reason = uncovered > LAG_BYTES_THRESHOLD ? "未覆盖" + formatBytes(uncovered) + ">1MB"
                    : "覆盖" + percent + "%<" + LAG_PERCENT_THRESHOLD + "%";
            lines.add("[异常] 索引:" + fields().add("文件", quoted(path)).add("问题", "索引滞后(" + reason + ")")
                    .add("进度", progress()).add("处理", INDEX_ACTION).build());
        }

        private String progress() {
            return formatBytes(scannedBytes) + "/" + formatBytes(dataBytes) + "(" + coverPercent() + "%)";
        }

        private int coverPercent() {
            return dataBytes > 0 ? (int) Math.min(100, scannedBytes * 100 / dataBytes) : 0;
        }
    }

    public enum IndexStatus {
        LOADED, SYNC_BUILT, NO_INDEX, ERROR
    }

    // ********************工具********************

    /**
     * 无可用索引的文件数，供结束原因推导
     */
    public int countFilesWithoutIndex() {
        int count = 0;
        for (IndexFileInfo info : indexFiles) {
            if (IndexStatus.NO_INDEX == info.status) {
                count++;
            }
        }
        return count;
    }

    private static Fields fields() {
        return new Fields();
    }

    private static String quoted(String value) {
        return "“" + value + "”";
    }

    /**
     * 统一的 k=v 拼装器，保证所有诊断行的分隔与顺序一致
     */
    private static class Fields {

        private final StringJoiner joiner = new StringJoiner(", ", "{", "}");

        Fields add(String key, Object value) {
            joiner.add(key + "=" + value);
            return this;
        }

        String build() {
            return joiner.toString();
        }
    }

    private static String formatMillis(long nanos) {
        return String.format(Locale.ROOT, "%.1fms", nanos / 1000000.0);
    }

    static String formatBytes(long bytes) {
        if (bytes >= 1024L * 1024) {
            return String.format(Locale.ROOT, "%.1fMB", bytes / 1024.0 / 1024);
        }
        if (bytes >= 1024) {
            return String.format(Locale.ROOT, "%.1fKB", bytes / 1024.0);
        }
        return bytes + "B";
    }

}
