package com.soybeany.log.demo.config;

import com.soybeany.log.collector.common.data.LogCollectConfig;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.LinkedList;
import java.util.List;

/**
 * @author Soybeany
 * @date 2021/1/7
 */
@Component
@ConfigurationProperties(prefix = "config")
public class AppConfig {

    public String dirToScan;
    public String logTodayFileName;
    public String logHistoryFileName;
    public String logCharset = "auto";
    public String lineParseRegex;
    public String tagParseRegex;
    public String noUidPlaceholder;
    public String lineTimeFormat;
    public List<String> tagsToIndex = new LinkedList<>();
    public int maxBytesGapToMerge;
    public int maxLinesPerResultWithNoUid;
    public int defaultMaxResultCount;
    public int resultRetainSec;
    public String logTempDir;
    public int zipCacheRetainSec = com.soybeany.log.collector.common.data.LogCollectConfig.DEFAULT_ZIP_CACHE_RETAIN_SEC;
    public String indexSnapshotDir;
    public int indexRefreshIntervalSec;
    public int indexRefreshDays;

    // ********************设置方法********************

    public void setDirToScan(String dirToScan) {
        this.dirToScan = dirToScan;
    }

    public void setLogTodayFileName(String logTodayFileName) {
        this.logTodayFileName = logTodayFileName;
    }

    public void setLogHistoryFileName(String logHistoryFileName) {
        this.logHistoryFileName = logHistoryFileName;
    }

    public void setLogCharset(String logCharset) {
        this.logCharset = logCharset;
    }

    public void setLineParseRegex(String regex) {
        this.lineParseRegex = regex;
    }

    public void setTagParseRegex(String regex) {
        this.tagParseRegex = regex;
    }

    public void setNoUidPlaceholder(String noUidPlaceholder) {
        this.noUidPlaceholder = noUidPlaceholder;
    }

    public void setLineTimeFormat(String lineTimeFormat) {
        this.lineTimeFormat = lineTimeFormat;
    }

    public void setTagsToIndex(String tagsToIndex) {
        Collections.addAll(this.tagsToIndex, tagsToIndex.split(";"));
    }

    public void setMaxBytesGapToMerge(int maxBytesGapToMerge) {
        this.maxBytesGapToMerge = maxBytesGapToMerge;
    }

    public void setDefaultMaxResultCount(int defaultMaxResultCount) {
        this.defaultMaxResultCount = defaultMaxResultCount;
    }

    public void setMaxLinesPerResultWithNoUid(int maxLinesPerResultWithNoUid) {
        this.maxLinesPerResultWithNoUid = maxLinesPerResultWithNoUid;
    }

    public void setResultRetainSec(int resultRetainSec) {
        this.resultRetainSec = resultRetainSec;
    }

    public void setZipCacheRetainSec(int zipCacheRetainSec) {
        this.zipCacheRetainSec = zipCacheRetainSec;
    }

    public void setLogTempDir(String logTempDir) {
        this.logTempDir = logTempDir;
    }

    public void setIndexSnapshotDir(String indexSnapshotDir) {
        this.indexSnapshotDir = indexSnapshotDir;
    }

    public void setIndexRefreshIntervalSec(int indexRefreshIntervalSec) {
        this.indexRefreshIntervalSec = indexRefreshIntervalSec;
    }

    public void setIndexRefreshDays(int indexRefreshDays) {
        this.indexRefreshDays = indexRefreshDays;
    }

    // ********************自定义方法********************

    public LogCollectConfig toLogCollectConfig() {
        return new LogCollectConfig(lineParseRegex, tagParseRegex, lineTimeFormat)
                .withLogCharset(logCharset)
                .withNoUidPlaceholder(noUidPlaceholder)
                .withTagsToIndex(tagsToIndex)
                .withMaxBytesGapToMerge(maxBytesGapToMerge)
                .withMaxLinesPerResultWithNoUid(maxLinesPerResultWithNoUid)
                .withDefaultMaxResultCount(defaultMaxResultCount)
                .withResultRetainSec(resultRetainSec)
                .withZipCacheRetainSec(zipCacheRetainSec)
                .withLogTempDir(logTempDir)
                .withIndexSnapshotDir(indexSnapshotDir);
    }

}
