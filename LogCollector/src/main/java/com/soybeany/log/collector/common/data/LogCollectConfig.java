package com.soybeany.log.collector.common.data;

import com.soybeany.log.core.model.LogException;
import com.soybeany.log.core.util.Md5Calculator;

import java.nio.charset.Charset;
import java.time.format.DateTimeFormatter;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * @author Soybeany
 * @date 2021/1/7
 */
public class LogCollectConfig implements Cloneable {

    /**
     * 日志字符集的自动判定值：按当前运行环境(操作系统/JVM编码)判断
     */
    public static final String LOG_CHARSET_AUTO = "auto";

    /**
     * 日志的字符集，默认"auto"：按当前运行环境自动判断；也可显式指定如 GBK、UTF-8。<br/>
     * 构造与withLogCharset时即解析为具体编码名，配置对象中始终保存真实编码名，
     * 使configMd5在同一环境下保持稳定、跨编码环境时自动失效重建索引
     */
    public String logCharset = resolveLogCharset(null);
    /**
     * 行解析的正则
     */
    public Pattern lineParsePattern;
    /**
     * 标签解析的正则
     */
    public Pattern tagParsePattern;
    /**
     * 没有uid时，使用的占位符
     */
    public String noUidPlaceholder = "";
    /**
     * 行的时间格式(字符串)
     */
    public String lineTimeFormat;
    /**
     * 行的时间格式(对象)
     */
    public DateTimeFormatter lineTimeFormatter;
    /**
     * 需要建立索引的标签，多个使用“;”进行分隔
     */
    public final Set<String> tagsToIndex = new LinkedHashSet<>();
    /**
     * 当新记录与旧记录间不超过指定字节数时，将新记录合并至旧记录
     */
    public int maxBytesGapToMerge = 10000;
    /**
     * 当日志行没有uid时，每条查询结果允许包含的最大行数
     */
    public int maxLinesPerResultWithNoUid = 20;
    /**
     * 默认一次查询，最多返回的结果条数
     */
    public int defaultMaxResultCount = 30;
    /**
     * 在内存中最多持有的文件索引数（当值不为正数时不保留）
     */
    public int maxFileIndexesRetain = 10;
    /**
     * 在内存中最多持有的结果数（当值不为正数时不保留）
     */
    public int maxResultRetain = 10;
    /**
     * 索引保留的时间
     */
    public int indexRetainSec = 300;
    /**
     * 查询结果保留的时间
     */
    public int resultRetainSec = 300;
    /**
     * 索引快照的存放目录；不配置时默认使用日志文件同级的 logpicker-index 目录
     */
    public String indexSnapshotDir;

    public LogCollectConfig(String lineParseRegex, String tagParseRegex,
                            String lineTimeFormat) {
        this.lineParsePattern = Pattern.compile(lineParseRegex);
        this.tagParsePattern = Pattern.compile(tagParseRegex);
        this.lineTimeFormat = lineTimeFormat;
        this.lineTimeFormatter = DateTimeFormatter.ofPattern(lineTimeFormat);
    }

    public LogCollectConfig withLogCharset(String logCharset) {
        this.logCharset = resolveLogCharset(logCharset);
        configMd5Cache = null;
        return this;
    }

    /**
     * 解析日志字符集：<br/>
     * - null/空/auto(忽略大小写)：按当前环境自动判断，优先取JDK18+的native.encoding
     *   (反映操作系统本地编码，中文Windows通常为GBK，Linux通常为UTF-8)，
     *   不可用时退回Charset.defaultCharset()(JDK18+默认UTF-8)；<br/>
     * - 显式指定的编码名统一规范化为Charset标准名，使"gbk"与auto解析出的"GBK"等价，
     *   避免仅因大小写/别名不同导致磁盘索引重建
     */
    public static String resolveLogCharset(String charset) {
        String value = null == charset ? "" : charset.trim();
        if (value.isEmpty() || LOG_CHARSET_AUTO.equalsIgnoreCase(value)) {
            return detectEnvCharset();
        }
        try {
            return Charset.forName(value).name();
        } catch (Exception e) {
            // 非法名称原样保留，由实际读取处抛出明确异常
            return value;
        }
    }

    private static String detectEnvCharset() {
        String nativeEncoding = System.getProperty("native.encoding");
        if (null != nativeEncoding) {
            String candidate = nativeEncoding.trim();
            try {
                if (Charset.isSupported(candidate)) {
                    return Charset.forName(candidate).name();
                }
            } catch (Exception ignored) {
                // 名称非法或不支持时退回JVM默认编码
            }
        }
        return Charset.defaultCharset().name();
    }

    public LogCollectConfig withNoUidPlaceholder(String noUidPlaceholder) {
        this.noUidPlaceholder = noUidPlaceholder;
        configMd5Cache = null;
        return this;
    }

    public LogCollectConfig withTagsToIndex(Collection<String> tagsToIndex) {
        this.tagsToIndex.addAll(tagsToIndex);
        configMd5Cache = null;
        return this;
    }

    public LogCollectConfig withMaxBytesGapToMerge(int maxBytesGapToMerge) {
        this.maxBytesGapToMerge = maxBytesGapToMerge;
        configMd5Cache = null;
        return this;
    }

    public LogCollectConfig withMaxLinesPerResultWithNoUid(int maxLinesPerResultWithNoUid) {
        this.maxLinesPerResultWithNoUid = maxLinesPerResultWithNoUid;
        configMd5Cache = null;
        return this;
    }

    public LogCollectConfig withDefaultMaxResultCount(int defaultMaxResultCount) {
        this.defaultMaxResultCount = defaultMaxResultCount;
        configMd5Cache = null;
        return this;
    }

    public LogCollectConfig withMaxFileIndexesRetain(int count) {
        this.maxFileIndexesRetain = count;
        configMd5Cache = null;
        return this;
    }

    public LogCollectConfig withMaxResultRetain(int count) {
        this.maxResultRetain = count;
        configMd5Cache = null;
        return this;
    }

    public LogCollectConfig withIndexRetainSec(int sec) {
        this.indexRetainSec = sec;
        configMd5Cache = null;
        return this;
    }

    public LogCollectConfig withResultRetainSec(int resultRetainSec) {
        this.resultRetainSec = resultRetainSec;
        configMd5Cache = null;
        return this;
    }

    public LogCollectConfig withIndexSnapshotDir(String indexSnapshotDir) {
        this.indexSnapshotDir = indexSnapshotDir;
        configMd5Cache = null;
        return this;
    }

    /**
     * 配置MD5缓存：配置构建完成后基本不变，避免每次校验都重算MD5；
     * 各with*构建方法会主动失效缓存
     */
    private transient volatile String configMd5Cache;

    public String getConfigMd5() throws Exception {
        String cached = configMd5Cache;
        if (null != cached) {
            return cached;
        }
        String md5 = new Md5Calculator()
                .with(logCharset).with(lineParsePattern).with(tagParsePattern).with(noUidPlaceholder)
                .with(lineTimeFormat).with(lineTimeFormatter).with(tagsToIndex)
                .calculate();
        configMd5Cache = md5;
        return md5;
    }

    @Override
    public LogCollectConfig clone() {
        try {
            return (LogCollectConfig) super.clone();
        } catch (CloneNotSupportedException e) {
            throw new LogException("无法克隆LogCollectConfig:" + e.getMessage());
        }
    }
}
