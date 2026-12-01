package com.soybeany.log.collector.common.service;

import com.soybeany.config.BDCipherUtils;
import com.soybeany.log.collector.common.data.BaseUnit;
import com.soybeany.log.collector.common.data.LogCollectConfig;
import com.soybeany.log.core.model.Constants;
import com.soybeany.log.core.model.FileRange;
import com.soybeany.log.core.model.LogException;
import com.soybeany.log.core.model.LogPack;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.function.BiConsumer;
import java.util.regex.Matcher;

/**
 * 磁盘索引存储(不可变段)：<br/>
 * - 三类索引(时间/uid/标签)分别持久化为段文件，查询时按需合并，内存中不保留索引；<br/>
 * - 每次flush仅追加当前增量形成的新段，历史段不重写；段数达到阈值后再归并，控制读放大；<br/>
 * - meta原子登记当前有效段集合，保证并发读写只访问完整提交的索引。
 *
 * @author Soybeany
 * @date 2026/11/11
 */
public class DiskIndexStore {

    private static final String DIR_NAME = "logpicker-index";
    private static final String META_SUFFIX = ".meta";
    private static final String TMP_SUFFIX = ".tmp";
    private static final String TIME_SUFFIX = ".time.g";
    private static final String UID_SUFFIX = ".uid.g";
    private static final String UID_OFF_SUFFIX = ".uidoff.g";
    private static final String TAG_SUFFIX = ".tag.g";
    private static final String TAG_OFF_SUFFIX = ".tagoff.g";
    private static final int MAX_SEGMENTS = 8;
    private static final DateTimeFormatter INDEX_DATE_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final int DATE_PREFIX_LEN = 11;
    /**
     * 索引文件名由日志日期前缀和日志路径md5组成，md5定长32个字符
     */
    private static final int MD5_LEN = 32;

    private final LogCollectConfig config;
    private final File logFile;
    private final File sourceFile;
    private final String entryName;
    private final String sourceFingerprint;
    private final String baseFile;
    /**
     * 首次flush前为null
     */
    private Meta meta;

    /**
     * 扫描增量(仅扫描期间存在，flush后清空)
     */
    private final TreeMap<Long, Long> timeDelta = new TreeMap<>();
    private final Map<String, LinkedList<FileRange>> uidDelta = new HashMap<>();
    private final Map<String, Map<String, Set<String>>> tagDelta = new HashMap<>();

    private DiskIndexStore(LogCollectConfig config, File logFile, File sourceFile, String entryName,
                           String sourceFingerprint, String baseFile, Meta meta) {
        this.config = config;
        this.logFile = logFile;
        this.sourceFile = sourceFile;
        this.entryName = entryName;
        this.sourceFingerprint = sourceFingerprint;
        this.baseFile = baseFile;
        this.meta = meta;
    }

    // ********************创建与恢复********************

    public static DiskIndexStore createNew(LogCollectConfig config, File logFile) {
        return createNew(config, logFile, logFile, null);
    }

    public static DiskIndexStore createNew(LogCollectConfig config, File logFile, File sourceFile, String entryName) {
        return createNew(config, logFile, sourceFile, entryName, null);
    }

    public static DiskIndexStore createNew(LogCollectConfig config, File logFile, File sourceFile, String entryName,
                                           String sourceFingerprint) {
        return new DiskIndexStore(config, logFile, sourceFile, entryName, sourceFingerprint,
                getBaseFile(config, logFile, sourceFile, entryName), null);
    }

    /**
     * 从磁盘恢复索引，校验失败时清理文件并返回null。<br/>
     * 目标文件名下无索引时，会尝试把"重命名前"的索引组迁移过来(跨天滚动场景)。<br/>
     * 校验过程会读取日志首行，结果一并返回，供调用方避免重复IO
     */
    public static RestoreResult restore(LogCollectConfig config, File logFile) {
        return restore(config, logFile, logFile, null);
    }

    public static RestoreResult restore(LogCollectConfig config, File logFile, File sourceFile, String entryName) {
        return restore(config, logFile, sourceFile, entryName, null);
    }

    public static RestoreResult restore(LogCollectConfig config, File logFile, File sourceFile, String entryName,
                                        String sourceFingerprint) {
        String base = getBaseFile(config, logFile, sourceFile, entryName);
        File metaFile = new File(base + META_SUFFIX);
        String firstLineText;
        try {
            // 首行只读一次：迁移匹配、校验与构造共用
            firstLineText = BaseUnit.readFirstLine(logFile, config.logCharset);
        } catch (Exception e) {
            return null; // 空文件或读取失败，无法校验也无法迁移
        }
        if (!metaFile.isFile() && (null != entryName || !tryMigrateRolledIndex(config, logFile, base, firstLineText))) {
            deleteOtherIndexesForPath(sourceFile, entryName, base);
            return null;
        }
        Meta meta;
        try (ObjectInputStream in = new ObjectInputStream(new BufferedInputStream(new FileInputStream(metaFile)))) {
            meta = (Meta) in.readObject();
        } catch (Exception e) {
            // meta损坏则删除，避免每次重复失败
            deleteQuietly(metaFile);
            return null;
        }
        try {
            if (validate(meta, config, logFile, sourceFile, entryName, sourceFingerprint, firstLineText, base)) {
                return new RestoreResult(new DiskIndexStore(config, logFile, sourceFile, entryName, sourceFingerprint, base, meta), firstLineText);
            }
        } catch (Exception ignored) {
            // 校验过程异常视为失效
        }
        deleteMetaFiles(base, meta);
        deleteQuietly(metaFile);
        deleteOtherIndexesForPath(sourceFile, entryName, base);
        return null;
    }

    private static void deleteOtherIndexesForPath(File sourceFile, String entryName, String targetBase) {
        String storeKey = getStoreKey(sourceFile, entryName);
        File dir = new File(targetBase).getParentFile();
        File[] metas = null != dir ? dir.listFiles((d, name) ->
                name.endsWith(META_SUFFIX) && isIndexBaseName(name.substring(0, name.length() - META_SUFFIX.length()))
                        && name.endsWith("_" + storeKey + META_SUFFIX)) : null;
        if (null == metas) {
            return;
        }
        for (File metaFile : metas) {
            String oldBase = metaFile.getAbsolutePath().substring(0, metaFile.getAbsolutePath().length() - META_SUFFIX.length());
            if (oldBase.equals(targetBase)) {
                continue;
            }
            Meta meta = loadMetaQuietly(metaFile);
            if (null == meta || null == meta.logFilePath || !meta.logFilePath.equals(sourceFile.getAbsolutePath())
                    || !Objects.equals(meta.entryName, entryName)) {
                continue;
            }
            deleteMetaFiles(oldBase, meta);
            deleteQuietly(metaFile);
        }
    }

    /**
     * 跨天滚动时，把重命名前的索引组迁移到当前日志文件名对应的key。<br/>
     * 索引组仍按日志绝对路径标识，因此 a 重命名为 b 后 b 找不到原索引；
     * 这里按"配置 + 首行 + 已扫描到文件末尾 + 原路径已消失/被替换"四项匹配来认领，
     * 条件不足时宁可不迁移(退回全量重建)，避免误用别的文件的索引。
     */
    private static boolean tryMigrateRolledIndex(LogCollectConfig config, File logFile, String targetBase, String firstLineText) {
        synchronized (flushLockFor(targetBase)) {
            if (new File(targetBase + META_SUFFIX).isFile()) {
                return true; // 并发下已被其他实例迁移完成
            }
            File dir = new File(targetBase).getParentFile();
            File[] metas = null != dir ? dir.listFiles((d, name) ->
                    name.endsWith(META_SUFFIX) && isIndexBaseName(name.substring(0, name.length() - META_SUFFIX.length()))) : null;
            if (null == metas) {
                return false;
            }
            String configMd5;
            try {
                configMd5 = calcConfigMd5(config);
            } catch (Exception e) {
                return false;
            }
            for (File metaFile : metas) {
                Meta meta = loadMetaQuietly(metaFile);
                if (null == meta || null == meta.logFilePath || null != meta.entryName || meta.gen < 1
                        || null == meta.segments || meta.segments.isEmpty() || meta.scannedBytes != logFile.length()
                        || !configMd5.equals(meta.configMd5) || !firstLineText.equals(meta.firstLineText)) {
                    continue;
                }
                if (isOriginalFileStillPresent(meta, config)) {
                    continue; // 旧路径仍是原来的文件，说明该组并未被滚动走
                }
                String path = metaFile.getAbsolutePath();
                String oldBase = path.substring(0, path.length() - META_SUFFIX.length());
                if (oldBase.equals(targetBase)) {
                    continue;
                }
                if (migrateGroup(oldBase, targetBase, meta, logFile)) {
                    return true;
                }
            }
            return false;
        }
    }

    /**
     * 旧路径下是否仍是原文件：路径不存在、或首行已变(被新建同名文件占用)，都视为原文件已被滚动走
     */
    private static boolean isOriginalFileStillPresent(Meta meta, LogCollectConfig config) {
        File old = new File(meta.logFilePath);
        if (!old.isFile()) {
            return false;
        }
        try {
            return meta.firstLineText.equals(BaseUnit.readFirstLine(old, config.logCharset));
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 把旧key前缀的所有索引文件搬到新key前缀，最后写入更新了日志路径的meta。<br/>
     * 中途失败时两组都不完整，交由清扫与下次重建兜底，不会产生错误结果
     */
    private static boolean migrateGroup(String oldBase, String targetBase, Meta meta, File logFile) {
        File dir = new File(oldBase).getParentFile();
        String oldName = new File(oldBase).getName();
        File[] group = null != dir ? dir.listFiles((d, name) ->
                name.startsWith(oldName) && name.length() > MD5_LEN) : null;
        if (null == group) {
            return false;
        }
        for (File file : group) {
            String suffix = file.getName().substring(oldName.length());
            if (suffix.startsWith(META_SUFFIX)) {
                continue; // meta与meta临时文件最后单独处理
            }
            try {
                Files.move(file.toPath(), new File(targetBase + suffix).toPath(), StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) {
                return false;
            }
        }
        meta.logFilePath = logFile.getAbsolutePath();
        try {
            writeMetaTo(targetBase, meta);
        } catch (IOException e) {
            return false;
        }
        deleteQuietly(new File(oldBase + META_SUFFIX));
        return true;
    }

    /**
     * 恢复结果：磁盘索引store与其校验时读取的首行文本
     */
    public static class RestoreResult {
        public final DiskIndexStore store;
        public final String firstLineText;

        RestoreResult(DiskIndexStore store, String firstLineText) {
            this.store = store;
            this.firstLineText = firstLineText;
        }
    }

    // ********************扫描写入(需持有unit锁)********************

    public void indexTime(long time, long fromByte) {
        timeDelta.putIfAbsent(time, fromByte);
    }

    public void indexUidRanges(RangeService service, String uid, List<FileRange> ranges) {
        LinkedList<FileRange> deltaRanges = uidDelta.computeIfAbsent(uid, k -> new LinkedList<>());
        for (FileRange range : ranges) {
            service.append(deltaRanges, range.from, range.to);
        }
    }

    public void indexTag(String key, String value, String uid) {
        tagDelta.computeIfAbsent(key, k -> new HashMap<>())
                .computeIfAbsent(value.toLowerCase(), k -> new LinkedHashSet<>())
                .add(uid);
    }

    /**
     * 将增量流式归并进磁盘索引文件，成功后释放增量内存。<br/>
     * 同一索引文件的全局锁保证多实例(刷新与查询路径)并发flush时不会写坏同一代文件
     */
    public void flush(long scannedBytes, String firstLineText, Map<String, LogPack> uidTempMap) throws IOException {
        synchronized (flushLockFor(baseFile)) {
            doFlush(scannedBytes, firstLineText, uidTempMap);
        }
    }

    private void doFlush(long scannedBytes, String firstLineText, Map<String, LogPack> uidTempMap) throws IOException {
        // flush前从磁盘重同步meta，避免多个store实例基于旧段列表追加
        Meta diskMeta = loadMetaQuietly();
        if (null != diskMeta && (null == meta || diskMeta.gen > meta.gen)) {
            this.meta = diskMeta;
        }
        Meta oldMeta = this.meta;
        // 确保索引目录存在
        File parentDir = new File(baseFile).getParentFile();
        if (null != parentDir && !parentDir.isDirectory() && !parentDir.mkdirs()) {
            throw new IOException("索引目录创建失败:" + parentDir.getAbsolutePath());
        }
        int currentGen = currentGen(oldMeta);
        List<Segment> segments = copySegments(oldMeta);
        boolean compactedOld = false;
        if (segments.size() >= MAX_SEGMENTS) {
            int compactGen = currentGen + 1;
            Segment compactedSegment = compactSegments(segments, compactGen);
            segments = new ArrayList<>();
            segments.add(compactedSegment);
            currentGen = compactGen;
            compactedOld = true;
        }
        int nextGen = currentGen + 1;
        Segment newSegment = writeSegment(nextGen);
        if (!hasSegmentRecords(newSegment)) {
            deleteStoreFiles(baseFile, nextGen);
            newSegment = null;
        } else {
            segments.add(newSegment);
            currentGen = nextGen;
        }
        Meta newMeta = new Meta();
        newMeta.gen = currentGen;
        newMeta.segments = segments;
        newMeta.scannedBytes = scannedBytes;
        newMeta.configMd5 = calcConfigMd5();
        newMeta.firstLineText = firstLineText;
        newMeta.logFilePath = sourceFile.getAbsolutePath();
        newMeta.entryName = entryName;
        newMeta.sourceFingerprint = sourceFingerprint;
        newMeta.uidTempMap = new HashMap<>(uidTempMap);
        writeMeta(newMeta);
        this.meta = newMeta;
        // 持久化完成，释放增量内存
        timeDelta.clear();
        uidDelta.clear();
        tagDelta.clear();
        if (compactedOld) {
            deleteOldSegments(oldMeta, newMeta);
        }
    }

    private static List<Segment> copySegments(Meta meta) {
        if (null == meta || null == meta.segments) {
            return new ArrayList<>();
        }
        List<Segment> result = new ArrayList<>(meta.segments.size() + 1);
        for (Segment segment : meta.segments) {
            if (null != segment && hasSegmentRecords(segment)) {
                Segment copy = new Segment();
                copy.gen = segment.gen;
                copy.timeCount = segment.timeCount;
                copy.uidCount = segment.uidCount;
                copy.tagCount = segment.tagCount;
                result.add(copy);
            }
        }
        return result;
    }

    private static boolean hasSegmentRecords(Segment segment) {
        return null != segment && (segment.timeCount > 0 || segment.uidCount > 0 || segment.tagCount > 0);
    }

    private static int currentGen(Meta meta) {
        if (null == meta) {
            return 0;
        }
        int result = meta.gen;
        if (null != meta.segments) {
            for (Segment segment : meta.segments) {
                if (null != segment) {
                    result = Math.max(result, segment.gen);
                }
            }
        }
        return result;
    }

    private void deleteOldSegments(Meta oldMeta, Meta newMeta) {
        if (null == oldMeta || null == oldMeta.segments || null == newMeta.segments) {
            return;
        }
        Set<Integer> retained = new HashSet<>();
        for (Segment segment : newMeta.segments) {
            retained.add(segment.gen);
        }
        for (Segment segment : oldMeta.segments) {
            if (!retained.contains(segment.gen)) {
                deleteStoreFiles(baseFile, segment.gen);
            }
        }
    }

    // ********************查询读取(纯磁盘，需持有unit锁)********************

    public long getScannedBytes() {
        resyncMeta();
        return null != meta ? meta.scannedBytes : 0;
    }

    public Map<String, LogPack> getUidTempMap() {
        resyncMeta();
        return null != meta ? meta.uidTempMap : Collections.emptyMap();
    }

    public int timeCount() {
        resyncMeta();
        return diskTimeCount() + timeDelta.size();
    }

    public boolean timeIndexEmpty() {
        return 0 == timeCount();
    }

    public Long timeFirstKey() {
        resyncMeta();
        Long deltaKey = timeDelta.isEmpty() ? null : timeDelta.firstKey();
        Long diskKey = diskTimeCount() > 0 ? readFromDisk(this::diskTimeFirstKey) : null;
        return minOf(deltaKey, diskKey);
    }

    public Long timeLastKey() {
        resyncMeta();
        Long deltaKey = timeDelta.isEmpty() ? null : timeDelta.lastKey();
        Long diskKey = diskTimeCount() > 0 ? readFromDisk(this::diskTimeLastKey) : null;
        return maxOf(deltaKey, diskKey);
    }

    /**
     * @return 最小的不小于time的key对应的字节偏移，不存在则返回null
     */
    public Long timeCeiling(long time) {
        resyncMeta();
        Map.Entry<Long, Long> deltaEntry = timeDelta.ceilingEntry(time);
        long[] disk = diskTimeCount() > 0 ? readFromDisk(() -> diskTimeCeiling(time)) : null;
        if (null == disk) {
            return null != deltaEntry ? deltaEntry.getValue() : null;
        }
        if (null == deltaEntry) {
            return disk[1];
        }
        // delta与disk取key更小的一个(即ceiling语义)
        return disk[0] < deltaEntry.getKey() ? disk[1] : deltaEntry.getValue();
    }

    public boolean containUid(String uid) {
        resyncMeta();
        return uidDelta.containsKey(uid) || (diskUidCount() > 0 && readFromDisk(() -> diskContainUid(uid)));
    }

    /**
     * 批量筛选存在的uid：增量部分直接判断，每个磁盘段单次打开索引文件完成全部二分查找
     */
    public Set<String> filterExistingUids(Collection<String> uids) {
        resyncMeta();
        Set<String> result = new LinkedHashSet<>();
        List<String> diskCandidates = new LinkedList<>();
        for (String uid : uids) {
            if (uidDelta.containsKey(uid)) {
                result.add(uid);
            } else {
                diskCandidates.add(uid);
            }
        }
        if (diskUidCount() > 0 && !diskCandidates.isEmpty()) {
            readFromDisk(() -> diskFilterExistingUids(diskCandidates, result));
        }
        return result;
    }

    /**
     * @return uid对应的范围列表(各磁盘段与增量合并)，不存在时返回null
     */
    public LinkedList<FileRange> getUidRanges(String uid) {
        resyncMeta();
        LinkedList<FileRange> result = new LinkedList<>();
        // 磁盘段可能已被并发flush推进，读取失败会自动重读meta并重试一次
        if (diskUidCount() > 0) {
            readFromDisk(() -> {
                diskAddUidRanges(uid, result);
                return null;
            });
        }
        // 增量部分(flush后为空)
        LinkedList<FileRange> deltaRanges = uidDelta.get(uid);
        if (null != deltaRanges) {
            result.addAll(deltaRanges);
        }
        return result.isEmpty() ? null : result;
    }

    public void forEachTag(String tagKey, BiConsumer<String, Set<String>> consumer) {
        resyncMeta();
        Map<String, LinkedHashSet<String>> merged = new LinkedHashMap<>();
        if (diskTagCount() > 0) {
            readFromDisk(() -> {
                forEachTagOnDisk(tagKey, (value, uids) -> merged.computeIfAbsent(value, k -> new LinkedHashSet<>()).addAll(uids));
                return null;
            });
        }
        Map<String, Set<String>> deltaValues = tagDelta.get(tagKey);
        if (null != deltaValues) {
            deltaValues.forEach((value, uids) -> merged.computeIfAbsent(value, k -> new LinkedHashSet<>()).addAll(uids));
        }
        merged.forEach(consumer);
    }

    public int segmentCount() {
        return null == meta || null == meta.segments ? 0 : meta.segments.size();
    }

    // ********************内部方法：flush********************

    private Segment writeSegment(int gen) throws IOException {
        Segment segment = new Segment();
        segment.gen = gen;
        if (timeDelta.isEmpty() && uidDelta.isEmpty() && tagDelta.isEmpty()) {
            return segment;
        }
        segment.timeCount = writeDeltaSegmentTime(gen);
        segment.uidCount = writeDeltaSegmentUid(gen);
        segment.tagCount = writeDeltaSegmentTag(gen);
        return segment;
    }

    private int writeDeltaSegmentTime(int gen) throws IOException {
        try (DataOutputStream out = newOut(timeFile(gen))) {
            for (Map.Entry<Long, Long> entry : timeDelta.entrySet()) {
                out.writeLong(entry.getKey());
                out.writeLong(entry.getValue());
            }
        }
        return timeDelta.size();
    }

    private int writeDeltaSegmentUid(int gen) throws IOException {
        int count = 0;
        TreeMap<String, LinkedList<FileRange>> sortedDelta = new TreeMap<>(uidDelta);
        try (CountingOutputStream cs = new CountingOutputStream(new BufferedOutputStream(new FileOutputStream(uidFile(gen))));
             DataOutputStream out = new DataOutputStream(cs);
             DataOutputStream offOut = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(uidOffFile(gen))))) {
            for (Map.Entry<String, LinkedList<FileRange>> entry : sortedDelta.entrySet()) {
                offOut.writeLong(cs.count);
                writeUidRecord(out, entry.getKey(), entry.getValue());
                count++;
            }
        }
        return count;
    }

    private int writeDeltaSegmentTag(int gen) throws IOException {
        int count = 0;
        TreeMap<String, TreeMap<String, Set<String>>> sortedDelta = new TreeMap<>();
        tagDelta.forEach((key, values) -> sortedDelta.computeIfAbsent(key, k -> new TreeMap<>()).putAll(values));
        try (CountingOutputStream cs = new CountingOutputStream(new BufferedOutputStream(new FileOutputStream(tagFile(gen))));
             DataOutputStream out = new DataOutputStream(cs);
             DataOutputStream offOut = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(tagOffFile(gen))))) {
            for (Map.Entry<String, TreeMap<String, Set<String>>> keyEntry : sortedDelta.entrySet()) {
                for (Map.Entry<String, Set<String>> valueEntry : keyEntry.getValue().entrySet()) {
                    offOut.writeLong(cs.count);
                    writeTagRecord(out, keyEntry.getKey(), valueEntry.getKey(), valueEntry.getValue());
                    count++;
                }
            }
        }
        return count;
    }

    private Segment compactSegments(List<Segment> segments, int gen) throws IOException {
        Segment result = new Segment();
        result.gen = gen;
        result.timeCount = compactTime(segments, gen);
        result.uidCount = compactUid(segments, gen);
        result.tagCount = compactTag(segments, gen);
        return result;
    }

    private int compactTime(List<Segment> segments, int gen) throws IOException {
        int count = 0;
        List<DataInputStream> inputs = new ArrayList<>();
        PriorityQueue<TimeCursor> queue = new PriorityQueue<>((left, right) -> {
            int cmp = Long.compare(left.key, right.key);
            return 0 != cmp ? cmp : Integer.compare(left.source, right.source);
        });
        try {
            for (int i = 0; i < segments.size(); i++) {
                Segment segment = segments.get(i);
                if (null == segment || segment.timeCount <= 0) {
                    continue;
                }
                DataInputStream in = newDiskStream(timeFile(segment.gen));
                inputs.add(in);
                long[] first = readTimeRecord(in);
                if (null != first) {
                    TimeCursor cursor = new TimeCursor();
                    cursor.in = in;
                    cursor.source = i;
                    cursor.key = first[0];
                    cursor.value = first[1];
                    queue.add(cursor);
                }
            }
            try (DataOutputStream out = newOut(timeFile(gen))) {
                while (!queue.isEmpty()) {
                    TimeCursor cursor = queue.poll();
                    long key = cursor.key;
                    writeTimeRecord(out, new long[]{key, cursor.value});
                    count++;
                    advanceTimeCursor(cursor, queue);
                    while (!queue.isEmpty() && queue.peek().key == key) {
                        advanceTimeCursor(queue.poll(), queue);
                    }
                }
            }
        } finally {
            for (DataInputStream in : inputs) {
                closeQuietly(in);
            }
        }
        return count;
    }

    private int compactUid(List<Segment> segments, int gen) throws IOException {
        int count = 0;
        List<DataInputStream> inputs = new ArrayList<>();
        PriorityQueue<UidCursor> queue = new PriorityQueue<>((left, right) -> {
            int cmp = left.uid.compareTo(right.uid);
            return 0 != cmp ? cmp : Integer.compare(left.source, right.source);
        });
        try {
            for (int i = 0; i < segments.size(); i++) {
                Segment segment = segments.get(i);
                if (null == segment || segment.uidCount <= 0) {
                    continue;
                }
                DataInputStream in = newDiskStream(uidFile(segment.gen));
                inputs.add(in);
                UidCursor cursor = createUidCursor(in, i);
                if (null != cursor) {
                    queue.add(cursor);
                }
            }
            try (CountingOutputStream cs = new CountingOutputStream(new BufferedOutputStream(new FileOutputStream(uidFile(gen))));
                 DataOutputStream out = new DataOutputStream(cs);
                 DataOutputStream offOut = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(uidOffFile(gen))))) {
                while (!queue.isEmpty()) {
                    UidCursor cursor = queue.poll();
                    String uid = cursor.uid;
                    LinkedList<FileRange> ranges = new LinkedList<>(cursor.ranges);
                    advanceUidCursor(cursor, queue);
                    while (!queue.isEmpty() && uid.equals(queue.peek().uid)) {
                        UidCursor duplicate = queue.poll();
                        ranges.addAll(duplicate.ranges);
                        advanceUidCursor(duplicate, queue);
                    }
                    offOut.writeLong(cs.count);
                    writeUidRecord(out, uid, ranges);
                    count++;
                }
            }
        } finally {
            for (DataInputStream in : inputs) {
                closeQuietly(in);
            }
        }
        return count;
    }

    private int compactTag(List<Segment> segments, int gen) throws IOException {
        int count = 0;
        List<DataInputStream> inputs = new ArrayList<>();
        PriorityQueue<TagCursor> queue = new PriorityQueue<>((left, right) -> {
            int cmp = left.key.compareTo(right.key);
            if (0 != cmp) {
                return cmp;
            }
            cmp = left.value.compareTo(right.value);
            return 0 != cmp ? cmp : Integer.compare(left.source, right.source);
        });
        try {
            for (int i = 0; i < segments.size(); i++) {
                Segment segment = segments.get(i);
                if (null == segment || segment.tagCount <= 0) {
                    continue;
                }
                DataInputStream in = newDiskStream(tagFile(segment.gen));
                inputs.add(in);
                TagCursor cursor = createTagCursor(in, i);
                if (null != cursor) {
                    queue.add(cursor);
                }
            }
            try (CountingOutputStream cs = new CountingOutputStream(new BufferedOutputStream(new FileOutputStream(tagFile(gen))));
                 DataOutputStream out = new DataOutputStream(cs);
                 DataOutputStream offOut = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(tagOffFile(gen))))) {
                while (!queue.isEmpty()) {
                    TagCursor cursor = queue.poll();
                    String key = cursor.key, value = cursor.value;
                    Set<String> uids = new LinkedHashSet<>(cursor.uids);
                    advanceTagCursor(cursor, queue);
                    while (!queue.isEmpty() && key.equals(queue.peek().key) && value.equals(queue.peek().value)) {
                        TagCursor duplicate = queue.poll();
                        uids.addAll(duplicate.uids);
                        advanceTagCursor(duplicate, queue);
                    }
                    offOut.writeLong(cs.count);
                    writeTagRecord(out, key, value, uids);
                    count++;
                }
            }
        } finally {
            for (DataInputStream in : inputs) {
                closeQuietly(in);
            }
        }
        return count;
    }

    private void advanceTimeCursor(TimeCursor cursor, PriorityQueue<TimeCursor> queue) throws IOException {
        long[] next = readTimeRecord(cursor.in);
        if (null == next) {
            return;
        }
        cursor.key = next[0];
        cursor.value = next[1];
        queue.add(cursor);
    }

    private UidCursor createUidCursor(DataInputStream in, int source) throws IOException {
        UidCursor cursor = new UidCursor();
        cursor.in = in;
        cursor.source = source;
        if (!readUidRecord(in, cursor.uidHolder, cursor.ranges)) {
            return null;
        }
        cursor.uid = cursor.uidHolder[0];
        return cursor;
    }

    private void advanceUidCursor(UidCursor cursor, PriorityQueue<UidCursor> queue) throws IOException {
        if (readUidRecord(cursor.in, cursor.uidHolder, cursor.ranges)) {
            cursor.uid = cursor.uidHolder[0];
            queue.add(cursor);
        }
    }

    private TagCursor createTagCursor(DataInputStream in, int source) throws IOException {
        TagCursor cursor = new TagCursor();
        cursor.in = in;
        cursor.source = source;
        if (!readTagRecord(in, cursor.keyHolder, cursor.valueHolder, cursor.uids)) {
            return null;
        }
        cursor.key = cursor.keyHolder[0];
        cursor.value = cursor.valueHolder[0];
        return cursor;
    }

    private void advanceTagCursor(TagCursor cursor, PriorityQueue<TagCursor> queue) throws IOException {
        if (readTagRecord(cursor.in, cursor.keyHolder, cursor.valueHolder, cursor.uids)) {
            cursor.key = cursor.keyHolder[0];
            cursor.value = cursor.valueHolder[0];
            queue.add(cursor);
        }
    }

    private static final class TimeCursor {
        DataInputStream in;
        int source;
        long key;
        long value;
    }

    private static final class UidCursor {
        DataInputStream in;
        int source;
        String uid;
        String[] uidHolder = new String[1];
        LinkedList<FileRange> ranges = new LinkedList<>();
    }

    private static final class TagCursor {
        DataInputStream in;
        int source;
        String key, value;
        String[] keyHolder = new String[1], valueHolder = new String[1];
        Set<String> uids = new LinkedHashSet<>();
    }

    private void writeMeta(Meta meta) throws IOException {
        writeMetaTo(baseFile, meta);
    }

    /**
     * 写入meta到指定key(供flush与索引迁移共用)，带并发占用重试
     */
    private static void writeMetaTo(String base, Meta meta) throws IOException {
        File metaFile = new File(base + META_SUFFIX);
        File tmpFile = new File(metaFile.getParentFile(), metaFile.getName() + TMP_SUFFIX);
        try (ObjectOutputStream out = new ObjectOutputStream(new BufferedOutputStream(new FileOutputStream(tmpFile)))) {
            out.writeObject(meta);
        }
        IOException failure = null;
        for (int i = 0; i < 3; i++) {
            try {
                Files.move(tmpFile.toPath(), metaFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                return;
            } catch (IOException e) {
                failure = e;
                try {
                    Files.move(tmpFile.toPath(), metaFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
                    return;
                } catch (IOException e2) {
                    failure = e2;
                    try {
                        Thread.sleep(50); // 并发读占用时短暂等待重试
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new IOException("meta写入被中断", ie);
                    }
                }
            }
        }
        throw failure;
    }

    // ********************内部方法：磁盘读取********************

    private long[] readTimeRecord(DataInputStream in) throws IOException {
        if (null == in) {
            return null;
        }
        try {
            return new long[]{in.readLong(), in.readLong()};
        } catch (EOFException e) {
            return null;
        }
    }

    private void writeTimeRecord(DataOutputStream out, long[] record) throws IOException {
        out.writeLong(record[0]);
        out.writeLong(record[1]);
    }

    private boolean readUidRecord(DataInputStream in, String[] uidHolder, List<FileRange> rangesHolder) throws IOException {
        if (null == in) {
            return false;
        }
        try {
            String uid = readString(in);
            int rangeCount = in.readInt();
            rangesHolder.clear();
            for (int i = 0; i < rangeCount; i++) {
                rangesHolder.add(new FileRange(in.readLong(), in.readLong()));
            }
            uidHolder[0] = uid;
            return true;
        } catch (EOFException e) {
            return false;
        }
    }

    private void writeUidRecord(DataOutputStream out, String uid, List<FileRange> ranges) throws IOException {
        writeString(out, uid);
        out.writeInt(ranges.size());
        for (FileRange range : ranges) {
            out.writeLong(range.from);
            out.writeLong(range.to);
        }
    }

    private boolean readTagRecord(DataInputStream in, String[] keyHolder, String[] valueHolder, Set<String> uidHolder) throws IOException {
        if (null == in) {
            return false;
        }
        try {
            keyHolder[0] = readString(in);
            valueHolder[0] = readString(in);
            uidHolder.clear();
            uidHolder.addAll(readUidSet(in));
            return true;
        } catch (EOFException e) {
            return false;
        }
    }

    private void writeTagRecord(DataOutputStream out, String key, String value, Set<String> uids) throws IOException {
        writeString(out, key);
        writeString(out, value);
        out.writeInt(uids.size());
        for (String uid : uids) {
            writeString(out, uid);
        }
    }

    private int diskTimeCount() {
        int result = 0;
        for (Segment segment : segments()) {
            result += segment.timeCount;
        }
        return result;
    }

    private int diskUidCount() {
        int result = 0;
        for (Segment segment : segments()) {
            result += segment.uidCount;
        }
        return result;
    }

    private int diskTagCount() {
        int result = 0;
        for (Segment segment : segments()) {
            result += segment.tagCount;
        }
        return result;
    }

    private List<Segment> segments() {
        return null == meta || null == meta.segments ? Collections.emptyList() : meta.segments;
    }

    private Long diskTimeFirstKey() throws IOException {
        Long result = null;
        for (Segment segment : segments()) {
            if (segment.timeCount <= 0) {
                continue;
            }
            result = minOf(result, readTimeKeyAt(segment, 0));
        }
        return result;
    }

    private Long diskTimeLastKey() throws IOException {
        Long result = null;
        for (Segment segment : segments()) {
            if (segment.timeCount <= 0) {
                continue;
            }
            result = maxOf(result, readTimeKeyAt(segment, segment.timeCount - 1));
        }
        return result;
    }

    /**
     * @return 二分找到的ceiling记录 [key, value]，不存在时返回null
     */
    private long[] diskTimeCeiling(long time) throws IOException {
        long[] result = null;
        for (Segment segment : segments()) {
            long[] current = diskTimeCeiling(segment, time);
            if (null != current && (null == result || current[0] < result[0])) {
                result = current;
            }
        }
        return result;
    }

    private long[] diskTimeCeiling(Segment segment, long time) throws IOException {
        int index = diskTimeCeilingIndex(segment, time);
        if (index < 0) {
            return null;
        }
        try (RandomAccessFile raf = new RandomAccessFile(timeFile(segment.gen), "r")) {
            raf.seek((long) index * 16);
            return new long[]{raf.readLong(), raf.readLong()};
        }
    }

    private int diskTimeCeilingIndex(Segment segment, long time) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(timeFile(segment.gen), "r")) {
            int lo = 0, hi = segment.timeCount - 1, ans = -1;
            while (lo <= hi) {
                int mid = (lo + hi) >>> 1;
                raf.seek((long) mid * 16);
                long key = raf.readLong();
                if (key >= time) {
                    ans = mid;
                    hi = mid - 1;
                } else {
                    lo = mid + 1;
                }
            }
            return ans;
        }
    }

    private long readTimeKeyAt(Segment segment, int index) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(timeFile(segment.gen), "r")) {
            raf.seek((long) index * 16);
            return raf.readLong();
        }
    }

    private boolean diskContainUid(String uid) throws IOException {
        for (Segment segment : segments()) {
            if (segment.uidCount <= 0) {
                continue;
            }
            try (RandomAccessFile offRaf = new RandomAccessFile(uidOffFile(segment.gen), "r");
                 RandomAccessFile uidRaf = new RandomAccessFile(uidFile(segment.gen), "r")) {
                if (findUidIndex(uid, segment, offRaf, uidRaf) >= 0) {
                    return true;
                }
            }
        }
        return false;
    }

    private Void diskFilterExistingUids(List<String> uids, Set<String> result) throws IOException {
        List<String> remaining = new ArrayList<>(uids);
        for (Segment segment : segments()) {
            if (segment.uidCount <= 0 || remaining.isEmpty()) {
                continue;
            }
            try (RandomAccessFile offRaf = new RandomAccessFile(uidOffFile(segment.gen), "r");
                 RandomAccessFile uidRaf = new RandomAccessFile(uidFile(segment.gen), "r")) {
                Iterator<String> iterator = remaining.iterator();
                while (iterator.hasNext()) {
                    String uid = iterator.next();
                    if (findUidIndex(uid, segment, offRaf, uidRaf) >= 0) {
                        result.add(uid);
                        iterator.remove();
                    }
                }
            }
        }
        return null;
    }

    private Void diskAddUidRanges(String uid, LinkedList<FileRange> result) throws IOException {
        for (Segment segment : segments()) {
            if (segment.uidCount <= 0) {
                continue;
            }
            try (RandomAccessFile offRaf = new RandomAccessFile(uidOffFile(segment.gen), "r");
                 RandomAccessFile uidRaf = new RandomAccessFile(uidFile(segment.gen), "r")) {
                int index = findUidIndex(uid, segment, offRaf, uidRaf);
                if (index >= 0) {
                    result.addAll(readUidRangesAt(segment, index, offRaf, uidRaf));
                }
            }
        }
        return null;
    }

    private int findUidIndex(String uid, Segment segment, RandomAccessFile offRaf, RandomAccessFile uidRaf) throws IOException {
        int lo = 0, hi = segment.uidCount - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            offRaf.seek((long) mid * 8);
            long offset = offRaf.readLong();
            uidRaf.seek(offset);
            String cur = readStringFromRaf(uidRaf);
            int cmp = cur.compareTo(uid);
            if (0 == cmp) {
                return mid;
            }
            if (cmp < 0) {
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        return -1;
    }

    private LinkedList<FileRange> readUidRangesAt(Segment segment, int index, RandomAccessFile offRaf, RandomAccessFile uidRaf) throws IOException {
        offRaf.seek((long) index * 8);
        uidRaf.seek(offRaf.readLong());
        readStringFromRaf(uidRaf); // 跳过uid
        int rangeCount = uidRaf.readInt();
        LinkedList<FileRange> ranges = new LinkedList<>();
        for (int i = 0; i < rangeCount; i++) {
            ranges.add(new FileRange(uidRaf.readLong(), uidRaf.readLong()));
        }
        return ranges;
    }

    /**
     * 找到首个key不小于tagKey的记录下标
     */
    private int findTagStartIndex(String tagKey, Segment segment, RandomAccessFile offRaf, RandomAccessFile tagRaf) throws IOException {
        int lo = 0, hi = segment.tagCount - 1, ans = segment.tagCount;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            offRaf.seek((long) mid * 8);
            tagRaf.seek(offRaf.readLong());
            String key = readStringFromRaf(tagRaf);
            if (key.compareTo(tagKey) >= 0) {
                ans = mid;
                hi = mid - 1;
            } else {
                lo = mid + 1;
            }
        }
        return ans;
    }

    private long readTagOffsetAt(int index, RandomAccessFile offRaf) throws IOException {
        offRaf.seek((long) index * 8);
        return offRaf.readLong();
    }

    /**
     * 依次扫描各段中定位到的同key标签记录；不同段可能出现同一(key,value)，调用方按Set合并uid
     */
    private Void forEachTagOnDisk(String tagKey, BiConsumer<String, Set<String>> consumer) throws IOException {
        for (Segment segment : segments()) {
            if (segment.tagCount <= 0) {
                continue;
            }
            try (RandomAccessFile offRaf = new RandomAccessFile(tagOffFile(segment.gen), "r");
                 RandomAccessFile tagRaf = new RandomAccessFile(tagFile(segment.gen), "r")) {
                int index = findTagStartIndex(tagKey, segment, offRaf, tagRaf);
                if (index >= segment.tagCount) {
                    continue;
                }
                tagRaf.seek(readTagOffsetAt(index, offRaf));
                for (int i = index; i < segment.tagCount; i++) {
                    String key = readStringFromRaf(tagRaf);
                    if (!key.equals(tagKey)) {
                        break;
                    }
                    String value = readStringFromRaf(tagRaf);
                    consumer.accept(value, readUidSetFromRaf(tagRaf));
                }
            }
        }
        return null;
    }

    /**
     * 基于单字节read()实现的字符串读取，新JDK(如25)的readFully会绕过缓冲类的read()导致读取错误
     */
    private static String readStringFromRaf(RandomAccessFile raf) throws IOException {
        int len = raf.readInt();
        byte[] bytes = new byte[len];
        for (int i = 0; i < len; i++) {
            int b = raf.read();
            if (b < 0) {
                throw new EOFException();
            }
            bytes[i] = (byte) b;
        }
        return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
    }

    private Set<String> readUidSetFromRaf(RandomAccessFile raf) throws IOException {
        int count = raf.readInt();
        Set<String> uids = new LinkedHashSet<>();
        for (int i = 0; i < count; i++) {
            uids.add(readStringFromRaf(raf));
        }
        return uids;
    }

    private Set<String> readUidSet(DataInput in) throws IOException {
        int count = in.readInt();
        Set<String> uids = new LinkedHashSet<>();
        for (int i = 0; i < count; i++) {
            uids.add(readString(in));
        }
        return uids;
    }

    // ********************内部方法：杂项********************

    /**
     * 按索引文件路径的全局flush锁，串行化多实例对同一索引文件的写入
     */
    private static final Map<String, Object> FLUSH_LOCKS = new java.util.concurrent.ConcurrentHashMap<>();

    private static Object flushLockFor(String baseFile) {
        return FLUSH_LOCKS.computeIfAbsent(baseFile, k -> new Object());
    }

    private interface DiskReadTask<T> {
        T run() throws IOException;
    }

    /**
     * 执行磁盘读取；每次读取先同步最新meta，使旧store在并发flush后自动看到新增/归并段。<br/>
     * 若读取仍因并发删除失败，则再重读meta并重试一次
     */
    private <T> T readFromDisk(DiskReadTask<T> task) {
        resyncMeta();
        try {
            return task.run();
        } catch (IOException e) {
            Meta latest = loadMetaQuietly();
            if (null != latest && latest.gen != meta.gen) {
                this.meta = latest;
                try {
                    return task.run();
                } catch (IOException e2) {
                    throw new LogException("磁盘索引读取异常(重试失败):" + e2.getMessage());
                }
            }
            throw new LogException("磁盘索引读取异常:" + e.getMessage());
        }
    }

    private void resyncMeta() {
        if (null == meta) {
            return;
        }
        Meta latest = loadMetaQuietly();
        if (null != latest && latest.gen != meta.gen) {
            this.meta = latest;
        }
    }

    private Meta loadMetaQuietly() {
        return loadMetaQuietly(new File(baseFile + META_SUFFIX));
    }

    private static Meta loadMetaQuietly(File metaFile) {
        try (ObjectInputStream in = new ObjectInputStream(new BufferedInputStream(new FileInputStream(metaFile)))) {
            return (Meta) in.readObject();
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean validate(Meta meta, LogCollectConfig config, File logFile, File sourceFile,
                                    String entryName, String sourceFingerprint, String firstLineText,
                                    String baseFile) throws Exception {
        if (!meta.logFilePath.equals(sourceFile.getAbsolutePath())
                || !Objects.equals(meta.entryName, entryName)
                || !Objects.equals(meta.sourceFingerprint, sourceFingerprint)
                || !meta.configMd5.equals(calcConfigMd5(config))
                || !meta.firstLineText.equals(firstLineText)
                || meta.scannedBytes < 0 || meta.scannedBytes > logFile.length()
                || meta.gen < 1 || null == meta.segments) {
            return false;
        }
        for (Segment segment : meta.segments) {
            if (null == segment || segment.gen < 1 || segment.gen > meta.gen
                    || (segment.timeCount > 0 && timeFile(baseFile, segment.gen).length() != (long) segment.timeCount * 16)
                    || (segment.uidCount > 0 && uidOffFile(baseFile, segment.gen).length() != (long) segment.uidCount * 8)
                    || (segment.tagCount > 0 && tagOffFile(baseFile, segment.gen).length() != (long) segment.tagCount * 8)) {
                return false;
            }
        }
        return true;
    }

    private static String calcConfigMd5(LogCollectConfig config) {
        try {
            return config.getConfigMd5();
        } catch (Exception e) {
            throw new LogException("getConfigMd5:" + e.getMessage());
        }
    }

    private String calcConfigMd5() {
        return calcConfigMd5(config);
    }

    /**
     * 索引组key：日志绝对路径的md5；日期仅用于文件名展示，跨天滚动通过索引迁移复用
     */
    public static String getStoreKey(File logFile) {
        return getStoreKey(logFile, null);
    }

    public static String getStoreKey(File sourceFile, String entryName) {
        try {
            String identity = sourceFile.getAbsolutePath();
            if (null != entryName) {
                identity += "\n" + entryName;
            }
            return BDCipherUtils.calculateMd5(identity);
        } catch (Exception e) {
            throw new LogException(e);
        }
    }

    public static String getIndexBaseName(LogCollectConfig config, File logFile) {
        return getIndexBaseName(config, logFile, logFile, null);
    }

    public static String getIndexBaseName(LogCollectConfig config, File logFile, File sourceFile, String entryName) {
        return readIndexDate(config, logFile) + "_" + getStoreKey(sourceFile, entryName);
    }

    private static String getBaseFile(LogCollectConfig config, File logFile, File sourceFile, String entryName) {
        return new File(getIndexDir(config, sourceFile), getIndexBaseName(config, logFile, sourceFile, entryName)).getAbsolutePath();
    }

    private static String readIndexDate(LogCollectConfig config, File logFile) {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(new FileInputStream(logFile), config.logCharset))) {
            String line;
            while (null != (line = reader.readLine())) {
                Matcher matcher = config.lineParsePattern.matcher(line);
                if (!matcher.find()) {
                    continue;
                }
                try {
                    return LocalDateTime.parse(matcher.group(Constants.PARSER_KEY_TIME), config.lineTimeFormatter)
                            .toLocalDate().format(INDEX_DATE_FORMAT);
                } catch (Exception ignored) {
                    // 首条无法解析时间的行不作为日期来源
                }
            }
        } catch (Exception ignored) {
            // 读取失败时使用文件修改日期兜底
        }
        long modified = logFile.lastModified();
        return LocalDateTime.ofInstant(Instant.ofEpochMilli(modified > 0 ? modified : System.currentTimeMillis()), ZoneId.systemDefault())
                .toLocalDate().format(INDEX_DATE_FORMAT);
    }

    private static boolean isIndexBaseName(String name) {
        if (name.length() != DATE_PREFIX_LEN + MD5_LEN || name.charAt(DATE_PREFIX_LEN - 1) != '_') {
            return false;
        }
        try {
            LocalDate.parse(name.substring(0, 10), INDEX_DATE_FORMAT);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 获取索引文件所在目录：配置了快照目录时全局共用，否则为日志文件同级的logpicker-index
     */
    public static File getIndexDir(LogCollectConfig config, File logFile) {
        if (null != config.indexSnapshotDir && !config.indexSnapshotDir.isEmpty()) {
            return new File(config.indexSnapshotDir);
        }
        File parent = logFile.getParentFile();
        return new File(null != parent ? parent : new File("."), DIR_NAME);
    }

    private static File timeFile(String base, int gen) {
        return new File(base + TIME_SUFFIX + gen);
    }

    private static File uidFile(String base, int gen) {
        return new File(base + UID_SUFFIX + gen);
    }

    private static File uidOffFile(String base, int gen) {
        return new File(base + UID_OFF_SUFFIX + gen);
    }

    private static File tagFile(String base, int gen) {
        return new File(base + TAG_SUFFIX + gen);
    }

    private static File tagOffFile(String base, int gen) {
        return new File(base + TAG_OFF_SUFFIX + gen);
    }

    private File timeFile(int gen) {
        return timeFile(baseFile, gen);
    }

    private File uidFile(int gen) {
        return uidFile(baseFile, gen);
    }

    private File uidOffFile(int gen) {
        return uidOffFile(baseFile, gen);
    }

    private File tagFile(int gen) {
        return tagFile(baseFile, gen);
    }

    private File tagOffFile(int gen) {
        return tagOffFile(baseFile, gen);
    }

    private DataInputStream newDiskStream(File file) throws IOException {
        return new DataInputStream(new BufferedInputStream(new FileInputStream(file)));
    }

    private DataOutputStream newOut(File file) throws IOException {
        return new DataOutputStream(new BufferedOutputStream(new FileOutputStream(file)));
    }

    private static void writeString(DataOutput out, String value) throws IOException {
        byte[] bytes = value.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private static String readString(DataInput in) throws IOException {
        int len = in.readInt();
        byte[] bytes = new byte[len];
        in.readFully(bytes);
        return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
    }

    private int compareKeyValue(String key1, String value1, String key2, String value2) {
        int cmp = key1.compareTo(key2);
        return 0 != cmp ? cmp : value1.compareTo(value2);
    }

    private Long minOf(Long a, Long b) {
        if (null == a) {
            return b;
        }
        if (null == b) {
            return a;
        }
        return a < b ? a : b;
    }

    private Long maxOf(Long a, Long b) {
        if (null == a) {
            return b;
        }
        if (null == b) {
            return a;
        }
        return a > b ? a : b;
    }

    private static void closeQuietly(Closeable closeable) {
        if (null != closeable) {
            try {
                closeable.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static void deleteQuietly(File file) {
        try {
            Files.deleteIfExists(file.toPath());
        } catch (IOException ignored) {
        }
    }

    /**
     * 删除指定段的索引文件(不包含meta)，更早的崩溃残留交给sweepIndexDir按阈值清理
     */
    private static void deleteStoreFiles(String base, int gen) {
        if (gen < 1) {
            return;
        }
        deleteQuietly(timeFile(base, gen));
        deleteQuietly(uidFile(base, gen));
        deleteQuietly(uidOffFile(base, gen));
        deleteQuietly(tagFile(base, gen));
        deleteQuietly(tagOffFile(base, gen));
    }

    private static void deleteMetaFiles(String base, Meta meta) {
        if (null == meta || null == meta.segments) {
            deleteAllIndexFiles(base);
            return;
        }
        for (Segment segment : meta.segments) {
            if (null != segment) {
                deleteStoreFiles(base, segment.gen);
            }
        }
    }

    private static void deleteAllIndexFiles(String base) {
        File parent = new File(base).getParentFile();
        String name = new File(base).getName();
        File[] files = null != parent ? parent.listFiles((d, fileName) -> fileName.startsWith(name)) : null;
        if (null == files) {
            return;
        }
        for (File file : files) {
            deleteQuietly(file);
        }
    }

    // ********************孤儿清理********************

    /**
     * 清扫索引目录中的孤儿文件，供定时/手动刷新周期调用：<br/>
     * 1.不在保留文件集合(刷新窗口)中的整组索引；保留集合内源文件已不存在且meta过阈值的整组索引；<br/>
     * 2.无有效meta且全部文件超过阈值的残留(首次flush中断的半成品)；<br/>
     * 3.超过当前代际且超过阈值的崩溃残留文件与meta临时文件。<br/>
     * 普通日志与ZIP索引使用相同标准：窗口外索引立即过期，孤儿文件按1小时阈值清理。
     */
    public static void sweepIndexDir(File indexDir, long staleThresholdMs) {
        sweepIndexDir(indexDir, staleThresholdMs, null);
    }

    public static void sweepIndexDir(File indexDir, long staleThresholdMs, Set<File> retainedFiles) {
        Set<String> retainedPaths = null;
        if (null != retainedFiles) {
            retainedPaths = new HashSet<>();
            for (File file : retainedFiles) {
                retainedPaths.add(file.getAbsolutePath());
            }
        }
        File[] files = indexDir.listFiles(File::isFile);
        if (null == files || 0 == files.length) {
            return;
        }
        long deadline = System.currentTimeMillis() - staleThresholdMs;
        // 按完整基础文件名分组，一组即一个日志文件的全部索引文件
        Map<String, List<File>> groups = new LinkedHashMap<>();
        for (File file : files) {
            String baseName = indexBaseNameOfFile(file.getName());
            if (null != baseName) {
                groups.computeIfAbsent(baseName, k -> new LinkedList<>()).add(file);
            }
        }
        for (Map.Entry<String, List<File>> entry : groups.entrySet()) {
            try {
                sweepGroup(entry.getKey(), entry.getValue(), deadline, retainedPaths);
            } catch (Exception ignored) {
                // 单组清理失败不影响其他组
            }
        }
    }

    private static void sweepGroup(String baseName, List<File> files, long deadline, Set<String> retainedPaths) {
        File metaFile = new File(files.get(0).getParentFile(), baseName + META_SUFFIX);
        Meta meta = metaFile.isFile() ? loadMetaQuietly(metaFile) : null;
        if (null == meta) {
            // 无有效meta：全部文件都已过阈值时视为flush中断的半成品，整组删除
            boolean allStale = true;
            for (File file : files) {
                if (file.lastModified() >= deadline) {
                    allStale = false;
                    break;
                }
            }
            if (allStale) {
                files.forEach(DiskIndexStore::deleteQuietly);
            }
            return;
        }
        if (null != retainedPaths && !retainedPaths.contains(meta.logFilePath)) {
            String base = new File(metaFile.getParentFile(), baseName).getAbsolutePath();
            synchronized (flushLockFor(base)) {
                Meta latest = loadMetaQuietly(metaFile);
                if (null != latest && !retainedPaths.contains(latest.logFilePath)) {
                    File[] latestFiles = metaFile.getParentFile().listFiles((d, name) -> name.startsWith(baseName));
                    if (null != latestFiles) {
                        for (File file : latestFiles) {
                            deleteQuietly(file);
                        }
                    }
                }
            }
            return;
        }
        // 日志文件已不存在时整组索引失效；meta本身过阈值才删，避免日志短暂不可见(如网络盘抖动)时误删
        if (!new File(meta.logFilePath).isFile() && metaFile.lastModified() < deadline) {
            files.forEach(DiskIndexStore::deleteQuietly);
            return;
        }
        // 有meta且日志存在：仅清理超过当前代际的崩溃残留与meta临时文件
        for (File file : files) {
            if (file.lastModified() >= deadline) {
                continue;
            }
            String name = file.getName();
            if (name.equals(baseName + META_SUFFIX)) {
                continue;
            }
            if (name.equals(metaFile.getName() + TMP_SUFFIX) || isGenAbove(name, meta.gen)) {
                deleteQuietly(file);
            }
        }
    }

    private static String indexBaseNameOfFile(String fileName) {
        String baseName;
        if (fileName.endsWith(META_SUFFIX + TMP_SUFFIX)) {
            baseName = fileName.substring(0, fileName.length() - META_SUFFIX.length() - TMP_SUFFIX.length());
        } else if (fileName.endsWith(META_SUFFIX)) {
            baseName = fileName.substring(0, fileName.length() - META_SUFFIX.length());
        } else {
            String[] suffixes = {TIME_SUFFIX, UID_SUFFIX, UID_OFF_SUFFIX, TAG_SUFFIX, TAG_OFF_SUFFIX};
            baseName = null;
            for (String suffix : suffixes) {
                int index = fileName.lastIndexOf(suffix);
                if (index <= 0) {
                    continue;
                }
                try {
                    Integer.parseInt(fileName.substring(index + suffix.length()));
                    baseName = fileName.substring(0, index);
                    break;
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return null != baseName && isIndexBaseName(baseName) ? baseName : null;
    }

    /**
     * 判断文件名是否携带高于当前代际的代数(如.time.g5且当前gen为4)
     */
    private static boolean isGenAbove(String name, int currentGen) {
        int index = name.lastIndexOf(".g");
        if (index < 0) {
            return false;
        }
        try {
            return Integer.parseInt(name.substring(index + 2)) > currentGen;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    // ********************内部类********************

    private static class Meta implements Serializable {
        private static final long serialVersionUID = 1L;

        int gen;
        List<Segment> segments = new ArrayList<>();
        long scannedBytes;
        String configMd5;
        String firstLineText;
        String logFilePath;
        String entryName;
        String sourceFingerprint;
        Map<String, LogPack> uidTempMap;
    }

    private static class Segment implements Serializable {
        private static final long serialVersionUID = 1L;

        int gen;
        int timeCount;
        int uidCount;
        int tagCount;
    }

    private static class CountingOutputStream extends FilterOutputStream {
        long count;

        CountingOutputStream(OutputStream out) {
            super(out);
        }

        @Override
        public void write(int b) throws IOException {
            out.write(b);
            count++;
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            out.write(b, off, len);
            count += len;
        }
    }

}
