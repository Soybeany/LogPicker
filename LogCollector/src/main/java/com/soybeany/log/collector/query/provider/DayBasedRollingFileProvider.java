package com.soybeany.log.collector.query.provider;

import com.soybeany.log.collector.common.data.LogCollectConfig;
import com.soybeany.log.collector.common.service.DiskIndexStore;
import com.soybeany.log.collector.query.data.FileParam;
import com.soybeany.log.core.model.Constants;
import com.soybeany.log.core.model.LogException;
import com.soybeany.log.core.util.TimeUtils;

import java.io.*;
import java.nio.charset.Charset;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * @author Soybeany
 * @date 2021/3/23
 */
public class DayBasedRollingFileProvider implements FileProvider {

    private static final Pattern LOG_FILE_TIME_PATTERN = Pattern.compile("<\\?(.+)\\?>");

    private final String dirToScan;
    private final String logTodayFileName;
    private final String logHistoryFileName;
    private final LogCollectConfig config;
    private final Pattern logHistoryFileNamePattern;
    private final Map<String, CachedTimeRange> timeRangeCache = new ConcurrentHashMap<>();
    private int maxFilesToQuery = 10;

    /**
     * @param dirToScan          待扫描的目录
     * @param logTodayFileName   当天日志文件的命名
     * @param logHistoryFileName 历史日志文件的命名，使用<?TimeFormat?>作时间占位
     * @param config             日志解析配置，用于识别跨多日的合并文件
     */
    public DayBasedRollingFileProvider(String dirToScan, String logTodayFileName,
                                       String logHistoryFileName, LogCollectConfig config) {
        this.dirToScan = Optional.ofNullable(dirToScan).orElseThrow(() -> new LogException("dirToScan不能为null"));
        this.logTodayFileName = Optional.ofNullable(logTodayFileName).orElseThrow(() -> new LogException("logTodayFileName不能为null"));
        this.logHistoryFileName = Optional.ofNullable(logHistoryFileName).orElseThrow(() -> new LogException("logHistoryFileName不能为null"));
        this.config = Optional.ofNullable(config).orElseThrow(() -> new LogException("日志解析配置不能为null"));
        this.logHistoryFileNamePattern = toHistoryFileNamePattern(logHistoryFileName);
    }

    @Override
    public Set<File> onGetIndexDirs() {
        return Collections.singleton(DiskIndexStore.getIndexDir(config, new File(dirToScan, logTodayFileName)));
    }

    @Override
    public Set<File> onGetFiles(FileParam param) {
        // 若已指定日志文件，则不需再添加
        if (!param.getLogFiles().isEmpty()) {
            return param.getLogFiles();
        }
        // 补充日志文件
        LocalDate fDate = param.getFromTime().toLocalDate();
        LocalDate tDate = param.getToTime().toLocalDate();
        LocalDate today = LocalDate.now();
        LocalDate tempDate = fDate;
        LinkedHashSet<File> logFiles = new LinkedHashSet<>();
        while (!tempDate.isAfter(tDate)) {
            addFiles(logFiles, today, tempDate);
            tempDate = tempDate.plusDays(1);
        }
        addMultiDayFiles(logFiles, param);
        int size = logFiles.size();
        if (param.isQuery() && size > maxFilesToQuery) {
            throw new LogException("一次查询最多允许" + maxFilesToQuery + "个文件，当前为" + size + "个");
        }
        return logFiles;
    }

    @Override
    public List<String> onGetMissingFiles(FileParam param, Set<File> selectedFiles) {
        if (!param.getLogFiles().isEmpty()) {
            return Collections.emptyList();
        }
        List<String> missingCandidates = new ArrayList<>();
        LocalDate fDate = param.getFromTime().toLocalDate();
        LocalDate tDate = param.getToTime().toLocalDate();
        LocalDate today = LocalDate.now();
        for (LocalDate date = fDate; !date.isAfter(tDate); date = date.plusDays(1)) {
            List<String> candidateNames = getCandidateFileNames(today, date);
            if (!candidateNames.isEmpty() && candidateNames.stream().anyMatch(this::isLogFilePresent)) {
                continue;
            }
            if (isDateCoveredBySelectedFiles(selectedFiles, date)) {
                continue;
            }
            missingCandidates.add(date + ": " + String.join(" / ", candidateNames));
        }
        return missingCandidates;
    }

    private List<String> getCandidateFileNames(LocalDate today, LocalDate date) {
        String baseName = today.isEqual(date) ? logTodayFileName : toFileName(logHistoryFileName, date);
        List<String> candidates = new ArrayList<>();
        candidates.add(baseName);
        if (!baseName.toLowerCase(Locale.ROOT).endsWith(".zip")) {
            candidates.add(baseName + ".zip");
        }
        return candidates;
    }

    private boolean isLogFilePresent(String fileName) {
        return new File(dirToScan, fileName).isFile();
    }

    private boolean isDateCoveredBySelectedFiles(Set<File> selectedFiles, LocalDate date) {
        long dayStart = TimeUtils.toMillis(date.atStartOfDay());
        long dayEnd = TimeUtils.toMillis(date.plusDays(1).atStartOfDay()) - 1;
        for (File file : selectedFiles) {
            if (isZipFile(file)) {
                continue;
            }
            TimeRange range = getTimeRange(file);
            if (null != range && range.from <= dayEnd && range.to >= dayStart) {
                return true;
            }
        }
        return false;
    }

    /**
     * 配置单次最多能查询的文件数
     */
    public DayBasedRollingFileProvider maxFilesToQuery(int count) {
        maxFilesToQuery = count;
        return this;
    }

    // ********************内部方法********************

    private void addMultiDayFiles(Set<File> logFiles, FileParam param) {
        File dir = new File(dirToScan);
        File[] candidates = dir.listFiles(file -> file.isFile()
                && (file.getName().equals(logTodayFileName) || logHistoryFileNamePattern.matcher(file.getName()).matches()
                    || logHistoryFileNamePattern.matcher(stripZipSuffix(file.getName())).matches())
                && !isZipFile(file));
        if (null == candidates) {
            return;
        }
        long fromTime = TimeUtils.toMillis(param.getFromTime());
        long toTime = TimeUtils.toMillis(param.getToTime());
        timeRangeCache.keySet().removeIf(path -> !new File(path).isFile());
        for (File file : candidates) {
            TimeRange range = getTimeRange(file);
            if (null != range && range.from <= toTime && range.to >= fromTime) {
                logFiles.add(file);
            }
        }
    }

    private TimeRange getTimeRange(File file) {
        String path = file.getAbsolutePath();
        long length = file.length();
        long modified = file.lastModified();
        CachedTimeRange cached = timeRangeCache.get(path);
        if (null != cached && cached.length == length && cached.modified == modified) {
            return cached.range;
        }
        TimeRange range = null;
        try {
            Long from = readFirstTime(file);
            Long to = readLastTime(file);
            if (null != from && null != to) {
                range = new TimeRange(Math.min(from, to), Math.max(from, to));
            }
        } catch (Exception ignored) {
            // 文件正在滚动或读取失败时留给按天文件匹配，下一轮缓存失效后重试
        }
        timeRangeCache.put(path, new CachedTimeRange(length, modified, range));
        return range;
    }

    private Long readFirstTime(File file) throws IOException {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(new FileInputStream(file), config.logCharset))) {
            String line;
            while (null != (line = reader.readLine())) {
                Long time = parseTime(line);
                if (null != time) {
                    return time;
                }
            }
        }
        return null;
    }

    private Long readLastTime(File file) throws IOException {
        long end = file.length();
        int blockSize = 64 * 1024;
        while (end > 0) {
            long start = Math.max(0, end - blockSize);
            int count = (int) (end - start);
            byte[] bytes = new byte[count];
            try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
                raf.seek(start);
                raf.readFully(bytes);
                boolean fullFirstLine = start == 0 || bytes[0] == '\n' || bytes[0] == '\r';
                if (!fullFirstLine) {
                    raf.seek(start - 1);
                    int previous = raf.read();
                    fullFirstLine = previous == '\n' || previous == '\r';
                }
                String[] lines = new String(bytes, Charset.forName(config.logCharset)).split("\\r\\n|\\n|\\r");
                for (int i = lines.length - 1; i >= (fullFirstLine ? 0 : 1); i--) {
                    Long time = parseTime(lines[i]);
                    if (null != time) {
                        return time;
                    }
                }
            }
            end = start;
        }
        return null;
    }

    private Long parseTime(String line) {
        Matcher matcher = config.lineParsePattern.matcher(line);
        if (!matcher.find()) {
            return null;
        }
        try {
            return TimeUtils.toMillis(LocalDateTime.parse(matcher.group(Constants.PARSER_KEY_TIME), config.lineTimeFormatter));
        } catch (Exception ignored) {
            return null;
        }
    }

    private static Pattern toHistoryFileNamePattern(String template) {
        Matcher matcher = LOG_FILE_TIME_PATTERN.matcher(template);
        StringBuilder regex = new StringBuilder();
        int start = 0;
        while (matcher.find()) {
            regex.append(Pattern.quote(template.substring(start, matcher.start()))).append(".+?");
            start = matcher.end();
        }
        regex.append(Pattern.quote(template.substring(start)));
        return Pattern.compile(regex.toString());
    }

    private void addFiles(LinkedHashSet<File> logFiles, LocalDate today, LocalDate date) {
        if (today.isEqual(date)) {
            addFiles(logFiles, logTodayFileName);
        } else {
            addFiles(logFiles, toFileName(logHistoryFileName, date));
        }
    }

    private void addFiles(LinkedHashSet<File> logFiles, String fileName) {
        File file = new File(dirToScan, fileName);
        if (file.exists()) {
            logFiles.add(file);
            return;
        }
        if (!fileName.toLowerCase(Locale.ROOT).endsWith(".zip")) {
            File zipFile = new File(dirToScan, fileName + ".zip");
            if (zipFile.isFile()) {
                logFiles.add(zipFile);
            }
        }
    }

    private static boolean isZipFile(File file) {
        return file.getName().toLowerCase(Locale.ROOT).endsWith(".zip");
    }

    private static String stripZipSuffix(String name) {
        return isZipFile(new File(name)) ? name.substring(0, name.length() - 4) : name;
    }

    private String toFileName(String template, LocalDate date) {
        Matcher matcher = LOG_FILE_TIME_PATTERN.matcher(template);
        if (!matcher.find()) {
            return template;
        }
        String timeString = date.format(DateTimeFormatter.ofPattern(matcher.group(1)));
        return matcher.replaceAll(timeString);
    }

    private static class TimeRange {
        final long from;
        final long to;

        TimeRange(long from, long to) {
            this.from = from;
            this.to = to;
        }
    }

    private static class CachedTimeRange {
        final long length;
        final long modified;
        final TimeRange range;

        CachedTimeRange(long length, long modified, TimeRange range) {
            this.length = length;
            this.modified = modified;
            this.range = range;
        }
    }

}
