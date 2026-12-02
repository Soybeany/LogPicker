package com.soybeany.log.collector.query.data;

import com.soybeany.log.collector.common.data.LogCollectConfig;
import com.soybeany.log.core.model.Constants;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * @author Soybeany
 * @date 2021/1/5
 */
public class QueryParam {

    private static final String SEPARATOR = "-";
    private static final DateTimeFormatter TIME_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final String P_KEY_FROM_TIME = "fromTime";
    private static final String P_KEY_TO_TIME = "toTime";
    private static final String P_KEY_COUNT_LIMIT = "countLimit";
    private static final String P_KEY_LOG_FILES = "logFiles";
    private static final String P_KEY_UID_LIST = "uidList";
    private static final String P_KEY_SYNC_SCAN = "syncScan";
    /**
     * 固定入参：由本类直接消费
     */
    private static final Set<String> FIXED_KEYS = new HashSet<>(Arrays.asList(
            P_KEY_FROM_TIME, P_KEY_TO_TIME, P_KEY_COUNT_LIMIT, P_KEY_LOG_FILES, P_KEY_UID_LIST,
            P_KEY_SYNC_SCAN, Constants.PARAM_RESULT_ID));
    /**
     * 动态入参前缀：由标签/过滤/导出器模块消费
     */
    private static final Set<String> KV_PREFIXES = new HashSet<>(Arrays.asList("tag", "filter", "exporter"));

    private final Map<String, Map<String, String[]>> params = new HashMap<>();
    private final Map<String, String[]> requestParams = new LinkedHashMap<>();
    private final LogCollectConfig logCollectConfig;

    private Integer countLimit;
    private final FileParam fileParam = new FileParam();
    private final LinkedHashSet<String> uidSet = new LinkedHashSet<>();
    /**
     * 查询时是否同步补扫增量(含历史文件首次建索引)，默认false走只读磁盘索引
     */
    private boolean syncScan;

    public static String getResultId(Map<String, String[]> param) {
        return getSingleValue(param.get(Constants.PARAM_RESULT_ID));
    }

    public static Map<String, String[]> toMultiValueMap(Map<String, String> param) {
        Map<String, String[]> result = new HashMap<>();
        param.forEach((k, v) -> result.put(k, new String[]{v}));
        return result;
    }

    private static String getSingleValue(String[] arr) {
        if (null == arr) {
            return null;
        }
        return 0 != arr.length ? arr[0] : null;
    }

    public QueryParam(LogCollectConfig logCollectConfig, Map<String, String[]> param) {
        this.logCollectConfig = logCollectConfig;
        // 处理入参
        for (Map.Entry<String, String[]> entry : param.entrySet()) {
            String[] value = entry.getValue();
            if (null == value || 0 == value.length) {
                continue;
            }
            requestParams.put(entry.getKey(), value.clone());
            // 处理动态kv
            if (handleKv(entry)) {
                continue;
            }
            // 处理固定key
            handleFixKey(entry.getKey(), value[0]);
        }
        // 后处理参数
        postHandleTime();
        postHandleCountLimit();
    }

    // ********************公开方法********************

    public LocalDateTime getFromTime() {
        return fileParam.getFromTime();
    }

    public LocalDateTime getToTime() {
        return fileParam.getToTime();
    }

    public int getCountLimit() {
        return countLimit;
    }

    public FileParam getFileParam() {
        return fileParam;
    }

    public LinkedHashSet<String> getUidSet() {
        return uidSet;
    }

    public boolean isSyncScan() {
        return syncScan;
    }

    public Map<String, String[]> copyRequestParams() {
        Map<String, String[]> copy = new LinkedHashMap<>();
        requestParams.forEach((key, values) -> copy.put(key, values.clone()));
        return copy;
    }

    public String getRequestParamsText() {
        StringJoiner joiner = new StringJoiner(", ", "{", "}");
        new TreeMap<>(requestParams).forEach((key, values) -> joiner.add(key + "=" + String.join(",", values)));
        return joiner.toString();
    }

    public String getEffectiveParamsText() {
        return "{fromTime=" + getFromTime().format(TIME_FORMATTER)
                + ", toTime=" + getToTime().format(TIME_FORMATTER)
                + ", countLimit=" + countLimit
                + ", uidCount=" + uidSet.size()
                + ", syncScan=" + syncScan
                + ", logFiles=" + fileParam.getLogFiles().size() + "}";
    }

    /**
     * 收集本次请求中未被任何处理模块消费的参数，供诊断输出提示用户参数拼写有误
     */
    public List<String> collectUnrecognizedParams() {
        List<String> result = new ArrayList<>();
        requestParams.forEach((key, values) -> {
            if (FIXED_KEYS.contains(key)) {
                return;
            }
            int border = key.indexOf('-');
            if (border > 0 && KV_PREFIXES.contains(key.substring(0, border))) {
                return;
            }
            result.add(key + "=" + String.join(",", values));
        });
        return result;
    }

    public Map<String, String[]> getParams(String prefix) {
        return Optional.ofNullable(params.get(prefix)).orElse(Collections.emptyMap());
    }

    public String[] getParam(String prefix, String key) {
        return getParams(prefix).get(key);
    }

    public String getSingleParam(String prefix, String key) {
        return getSingleValue(getParam(prefix, key));
    }

    // ********************内部方法********************

    private void handleFixKey(String key, String value) {
        switch (key) {
            case P_KEY_FROM_TIME:
                fileParam.setFromTime(value, false);
                break;
            case P_KEY_TO_TIME:
                fileParam.setToTime(value, false);
                break;
            case P_KEY_COUNT_LIMIT:
                countLimit = Integer.parseInt(value);
                break;
            case P_KEY_LOG_FILES:
                fileParam.setLogFiles(value);
                break;
            case P_KEY_UID_LIST:
                parseAndAddUidList(value);
                break;
            case P_KEY_SYNC_SCAN:
                syncScan = Boolean.parseBoolean(value);
                break;
            default:
        }
    }

    private void postHandleTime() {
        fileParam.validateTime();
    }

    private void postHandleCountLimit() {
        if (null == countLimit) {
            countLimit = logCollectConfig.defaultMaxResultCount;
        }
    }

    /**
     * @return 是否匹配
     */
    private boolean handleKv(Map.Entry<String, String[]> entry) {
        String[] parts = entry.getKey().split(SEPARATOR);
        if (parts.length < 2) {
            return false;
        }
        Map<String, String[]> map = params.computeIfAbsent(parts[0], k -> new LinkedHashMap<>());
        map.put(parts[1], entry.getValue());
        return true;
    }

    private void parseAndAddUidList(String string) {
        uidSet.addAll(Arrays.asList(string.split("[;,]")));
    }

}
