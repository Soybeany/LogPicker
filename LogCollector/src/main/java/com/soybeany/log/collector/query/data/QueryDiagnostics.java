package com.soybeany.log.collector.query.data;

import java.io.Serializable;
import java.util.*;

/**
 * 查询诊断信息：查询级统计跨分页保留，页面级统计每页重置
 */
public class QueryDiagnostics implements Serializable {

    private static final long serialVersionUID = 1L;

    private static final String[] QUERY_STAGE_NAMES = {"文件发现", "索引准备", "同步补扫"};
    private static final String[] PAGE_STAGE_NAMES = {"日志读取", "过滤", "结果整理"};

    private final Map<String, Long> queryStages = new HashMap<>();
    private final Map<String, Long> pageStages = new HashMap<>();
    private final Map<String, String> fileIssues = new LinkedHashMap<>();
    private final List<String> missingCandidates = new ArrayList<>();

    private int selectedFiles;
    private int rangeFiles;
    private int diskIndexHits;
    private int indexMisses;
    private int pendingIndexes;
    private int syncIndexScans;
    private int indexErrors;
    private long loadedLogPacks;
    private long filterChecks;
    private long filteredLogPacks;

    public void setSelectedFiles(int selectedFiles) {
        this.selectedFiles = selectedFiles;
    }

    public void setMissingCandidates(Collection<String> values) {
        missingCandidates.clear();
        missingCandidates.addAll(values);
    }

    public void setRangeFiles(int rangeFiles) {
        this.rangeFiles = rangeFiles;
    }

    public void diskIndexHit() {
        diskIndexHits++;
    }

    public void indexMiss() {
        indexMisses++;
    }

    public void pendingIndex() {
        pendingIndexes++;
    }

    public void syncIndexScan() {
        syncIndexScans++;
    }

    public void indexError() {
        indexErrors++;
    }

    public void fileIssue(String filePath, String reason) {
        fileIssues.merge(filePath, reason, (oldReason, newReason) ->
                oldReason.contains(newReason) ? oldReason : oldReason + "；" + newReason);
    }

    public void recordQueryStage(String name, long nanos) {
        queryStages.merge(name, nanos, Long::sum);
    }

    public void recordPageStage(String name, long nanos) {
        pageStages.merge(name, nanos, Long::sum);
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

    public void resetPageStats() {
        pageStages.clear();
        loadedLogPacks = 0;
        filterChecks = 0;
        filteredLogPacks = 0;
    }

    public void appendQueryMessages(List<String> messages) {
        messages.add("查询概况:{选中文件=" + selectedFiles
                + ", 未匹配文件=" + missingCandidates.size()
                + ", 可查范围文件=" + rangeFiles
                + ", 索引命中=" + diskIndexHits
                + ", 索引缺失=" + indexMisses
                + ", 后台补建=" + pendingIndexes
                + ", 同步补扫=" + syncIndexScans
                + ", 索引异常=" + indexErrors + "}");
        StringJoiner issues = new StringJoiner(", ", "{", "}");
        fileIssues.forEach((path, reason) -> issues.add("“" + path + "”=" + reason));
        messages.add("异常文件:" + (fileIssues.isEmpty() ? "无" : issues.toString()));
        if (!missingCandidates.isEmpty()) {
            int showCount = Math.min(10, missingCandidates.size());
            String details = String.join(", ", missingCandidates.subList(0, showCount));
            if (missingCandidates.size() > showCount) {
                details += " ... 等共" + missingCandidates.size() + "项";
            }
            messages.add("未匹配文件:" + details);
        }
    }

    public void appendPageMessages(List<String> messages, int pageSize, int countLimit, boolean hasNext,
                                   int remainingUids, int remainingRangeFiles, int remainingRanges,
                                   int unusedResults, int tempPacks) {
        messages.add("阶段耗时:{" + formatStages(QUERY_STAGE_NAMES, queryStages)
                + ", " + formatStages(PAGE_STAGE_NAMES, pageStages) + "}");
        messages.add("读取统计:{加载日志包=" + loadedLogPacks
                + ", 过滤检查=" + filterChecks
                + ", 过滤掉=" + filteredLogPacks + "}");
        messages.add("截断详情:{" + truncationReason(pageSize, countLimit, hasNext,
                remainingUids, remainingRangeFiles, remainingRanges, unusedResults, tempPacks)
                + ", 本页结果=" + pageSize
                + ", 结果上限=" + countLimit
                + ", 有下一页=" + hasNext
                + ", 剩余UID=" + remainingUids
                + ", 剩余范围文件=" + remainingRangeFiles
                + ", 剩余范围段=" + remainingRanges
                + ", 未使用结果=" + unusedResults
                + ", 未完成临时记录=" + tempPacks + "}");
    }

    private static String formatStages(String[] names, Map<String, Long> stages) {
        StringJoiner joiner = new StringJoiner(", ");
        for (String name : names) {
            double millis = stages.getOrDefault(name, 0L) / 1_000_000.0;
            joiner.add(name + "=" + String.format(Locale.ROOT, "%.1fms", millis));
        }
        return joiner.toString();
    }

    private static String truncationReason(int pageSize, int countLimit, boolean hasNext,
                                           int remainingUids, int remainingRangeFiles, int remainingRanges,
                                           int unusedResults, int tempPacks) {
        boolean hasRemaining = remainingUids > 0 || remainingRangeFiles > 0 || remainingRanges > 0
                || unusedResults > 0 || tempPacks > 0;
        boolean limitReached = pageSize >= countLimit;
        if (limitReached && hasRemaining) {
            return "原因=已达结果上限且仍有候选数据";
        }
        if (limitReached) {
            return "原因=已达结果上限，候选数据已穷尽";
        }
        if (hasRemaining) {
            return "原因=仍有候选数据，已生成下一页";
        }
        return "原因=候选数据已穷尽";
    }

}
