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
 * 磁盘索引存储(类LSM)：<br/>
 * - 三类索引(时间/uid/标签)持久化为有序文件，查询时通过二分查找/前缀扫描按需读取少量数据，内存中不保留索引；<br/>
 * - 扫描产生的增量仅暂存于内存，flush时流式归并进磁盘文件后立即释放；<br/>
 * - 通过meta文件做代际(generation)原子切换，保证读写并发时的数据一致性。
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
        deleteStoreFiles(base, meta.gen);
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
            deleteStoreFiles(oldBase, meta.gen);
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
                if (null == meta || null == meta.logFilePath || null != meta.entryName || meta.gen < 1 || meta.scannedBytes != logFile.length()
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
        // flush前从磁盘重同步meta代际，避免持有旧meta的实例写出重复的代际文件
        Meta diskMeta = loadMetaQuietly();
        if (null != diskMeta && (null == meta || diskMeta.gen > meta.gen)) {
            this.meta = diskMeta;
        }
        // 确保索引目录存在
        File parentDir = new File(baseFile).getParentFile();
        if (null != parentDir && !parentDir.isDirectory() && !parentDir.mkdirs()) {
            throw new IOException("索引目录创建失败:" + parentDir.getAbsolutePath());
        }
        int newGen = (null == meta ? 0 : meta.gen) + 1;
        int newTimeCount = flushTime(newGen);
        int newUidCount = flushUid(newGen);
        int newTagCount = flushTag(newGen);
        Meta newMeta = new Meta();
        newMeta.gen = newGen;
        newMeta.timeCount = newTimeCount;
        newMeta.uidCount = newUidCount;
        newMeta.tagCount = newTagCount;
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
        // 旧代文件清理(尽力而为，可能有并发读仍在使用)
        deleteStoreFiles(baseFile, newGen - 1);
    }

    // ********************查询读取(纯磁盘，需持有unit锁)********************

    public long getScannedBytes() {
        return null != meta ? meta.scannedBytes : 0;
    }

    public Map<String, LogPack> getUidTempMap() {
        return null != meta ? meta.uidTempMap : Collections.emptyMap();
    }

    public int timeCount() {
        return (null != meta ? meta.timeCount : 0) + timeDelta.size();
    }

    public boolean timeIndexEmpty() {
        return 0 == timeCount();
    }

    public Long timeFirstKey() {
        Long deltaKey = timeDelta.isEmpty() ? null : timeDelta.firstKey();
        Long diskKey = null != meta && meta.timeCount > 0 ? readFromDisk(() -> readTimeKeyAt(0)) : null;
        return minOf(deltaKey, diskKey);
    }

    public Long timeLastKey() {
        Long deltaKey = timeDelta.isEmpty() ? null : timeDelta.lastKey();
        Long diskKey = null != meta && meta.timeCount > 0 ? readFromDisk(() -> readTimeKeyAt(meta.timeCount - 1)) : null;
        return maxOf(deltaKey, diskKey);
    }

    /**
     * @return 最小的不小于time的key对应的字节偏移，不存在则返回null
     */
    public Long timeCeiling(long time) {
        Map.Entry<Long, Long> deltaEntry = timeDelta.ceilingEntry(time);
        long[] disk = null != meta && meta.timeCount > 0 ? readFromDisk(() -> diskTimeCeiling(time)) : null;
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
        if (uidDelta.containsKey(uid)) {
            return true;
        }
        return null != meta && meta.uidCount > 0 && readFromDisk(() -> {
            try (RandomAccessFile offRaf = new RandomAccessFile(uidOffFile(meta.gen), "r");
                 RandomAccessFile uidRaf = new RandomAccessFile(uidFile(meta.gen), "r")) {
                return findUidIndex(uid, offRaf, uidRaf) >= 0;
            }
        });
    }

    /**
     * 批量筛选存在的uid：增量部分直接判断，磁盘部分单次打开索引文件完成全部二分查找
     */
    public Set<String> filterExistingUids(Collection<String> uids) {
        Set<String> result = new LinkedHashSet<>();
        List<String> diskCandidates = new LinkedList<>();
        for (String uid : uids) {
            if (uidDelta.containsKey(uid)) {
                result.add(uid);
            } else {
                diskCandidates.add(uid);
            }
        }
        if (null != meta && meta.uidCount > 0 && !diskCandidates.isEmpty()) {
            readFromDisk(() -> {
                try (RandomAccessFile offRaf = new RandomAccessFile(uidOffFile(meta.gen), "r");
                     RandomAccessFile uidRaf = new RandomAccessFile(uidFile(meta.gen), "r")) {
                    for (String uid : diskCandidates) {
                        if (findUidIndex(uid, offRaf, uidRaf) >= 0) {
                            result.add(uid);
                        }
                    }
                }
                return null;
            });
        }
        return result;
    }

    /**
     * @return uid对应的范围列表(磁盘与增量合并)，不存在时返回null
     */
    public LinkedList<FileRange> getUidRanges(String uid) {
        LinkedList<FileRange> result = new LinkedList<>();
        // 磁盘部分(可能已被并发flush推进代际，读取失败会自动重读meta重试)
        if (null != meta && meta.uidCount > 0) {
            LinkedList<FileRange> diskRanges = readFromDisk(() -> {
                try (RandomAccessFile offRaf = new RandomAccessFile(uidOffFile(meta.gen), "r");
                     RandomAccessFile uidRaf = new RandomAccessFile(uidFile(meta.gen), "r")) {
                    int index = findUidIndex(uid, offRaf, uidRaf);
                    return index < 0 ? null : readUidRangesAt(index, offRaf, uidRaf);
                }
            });
            if (null != diskRanges) {
                result.addAll(diskRanges);
            }
        }
        // 增量部分(flush后为空)
        LinkedList<FileRange> deltaRanges = uidDelta.get(uid);
        if (null != deltaRanges) {
            result.addAll(deltaRanges);
        }
        return result.isEmpty() ? null : result;
    }

    public void forEachTag(String tagKey, BiConsumer<String, Set<String>> consumer) {
        // 磁盘部分：定位到首个key>=tagKey的记录，顺序扫描同key记录
        if (null != meta && meta.tagCount > 0) {
            readFromDisk(() -> {
                forEachTagOnDisk(tagKey, consumer);
                return null;
            });
        }
        // 增量部分(flush后为空)
        Map<String, Set<String>> deltaValues = tagDelta.get(tagKey);
        if (null != deltaValues) {
            deltaValues.forEach(consumer);
        }
    }

    // ********************内部方法：flush********************

    private int flushTime(int newGen) throws IOException {
        int count = 0;
        DataInputStream in = null != meta && meta.timeCount > 0 ? newDiskStream(timeFile(meta.gen)) : null;
        try (DataOutputStream out = newOut(timeFile(newGen))) {
            long[] disk = readTimeRecord(in);
            for (Map.Entry<Long, Long> entry : timeDelta.entrySet()) {
                // 先写出所有小于delta key的disk记录
                while (null != disk && disk[0] < entry.getKey()) {
                    writeTimeRecord(out, disk);
                    count++;
                    disk = readTimeRecord(in);
                }
                // disk已有相同key时保留disk值(putIfAbsent语义)，跳过delta
                if (null != disk && disk[0] == entry.getKey()) {
                    writeTimeRecord(out, disk);
                    count++;
                    disk = readTimeRecord(in);
                    continue;
                }
                out.writeLong(entry.getKey());
                out.writeLong(entry.getValue());
                count++;
            }
            while (null != disk) {
                writeTimeRecord(out, disk);
                count++;
                disk = readTimeRecord(in);
            }
        } finally {
            closeQuietly(in);
        }
        return count;
    }

    private int flushUid(int newGen) throws IOException {
        int count = 0;
        DataInputStream in = null != meta && meta.uidCount > 0 ? newDiskStream(uidFile(meta.gen)) : null;
        TreeMap<String, LinkedList<FileRange>> sortedDelta = new TreeMap<>(uidDelta);
        Iterator<Map.Entry<String, LinkedList<FileRange>>> deltaIt = sortedDelta.entrySet().iterator();
        Map.Entry<String, LinkedList<FileRange>> deltaEntry = deltaIt.hasNext() ? deltaIt.next() : null;
        try (CountingOutputStream cs = new CountingOutputStream(new BufferedOutputStream(new FileOutputStream(uidFile(newGen))));
             DataOutputStream out = new DataOutputStream(cs);
             DataOutputStream offOut = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(uidOffFile(newGen))))) {
            String[] diskUid = new String[1];
            LinkedList<FileRange> diskRanges = new LinkedList<>();
            boolean diskHas = readUidRecord(in, diskUid, diskRanges);
            while (diskHas || null != deltaEntry) {
                int cmp;
                if (!diskHas) {
                    cmp = 1;
                } else if (null == deltaEntry) {
                    cmp = -1;
                } else {
                    cmp = diskUid[0].compareTo(deltaEntry.getKey());
                }
                if (cmp < 0) {
                    offOut.writeLong(cs.count);
                    writeUidRecord(out, diskUid[0], diskRanges);
                    count++;
                    diskHas = readUidRecord(in, diskUid, diskRanges);
                } else if (cmp > 0) {
                    offOut.writeLong(cs.count);
                    writeUidRecord(out, deltaEntry.getKey(), deltaEntry.getValue());
                    count++;
                    deltaEntry = deltaIt.hasNext() ? deltaIt.next() : null;
                } else {
                    // 合并disk与delta的范围
                    LinkedList<FileRange> merged = new LinkedList<>(diskRanges);
                    merged.addAll(deltaEntry.getValue());
                    offOut.writeLong(cs.count);
                    writeUidRecord(out, diskUid[0], merged);
                    count++;
                    diskHas = readUidRecord(in, diskUid, diskRanges);
                    deltaEntry = deltaIt.hasNext() ? deltaIt.next() : null;
                }
            }
        } finally {
            closeQuietly(in);
        }
        return count;
    }

    private int flushTag(int newGen) throws IOException {
        int count = 0;
        DataInputStream in = null != meta && meta.tagCount > 0 ? newDiskStream(tagFile(meta.gen)) : null;
        // 将delta整理为按(key,value)有序的结构
        TreeMap<String, TreeMap<String, Set<String>>> sortedDelta = new TreeMap<>();
        tagDelta.forEach((key, values) -> sortedDelta.computeIfAbsent(key, k -> new TreeMap<>()).putAll(values));
        Iterator<Map.Entry<String, TreeMap<String, Set<String>>>> deltaKeyIt = sortedDelta.entrySet().iterator();
        Map.Entry<String, TreeMap<String, Set<String>>> deltaKeyEntry = deltaKeyIt.hasNext() ? deltaKeyIt.next() : null;
        Iterator<Map.Entry<String, Set<String>>> deltaValIt = null;
        Map.Entry<String, Set<String>> deltaValEntry = null;
        try (CountingOutputStream cs = new CountingOutputStream(new BufferedOutputStream(new FileOutputStream(tagFile(newGen))));
             DataOutputStream out = new DataOutputStream(cs);
             DataOutputStream offOut = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(tagOffFile(newGen))))) {
            String[] diskKey = new String[1], diskValue = new String[1];
            Set<String> diskUids = new LinkedHashSet<>();
            boolean diskHas = readTagRecord(in, diskKey, diskValue, diskUids);
            while (diskHas || null != deltaKeyEntry) {
                // 前进到delta的下一个值
                while (null == deltaValEntry && null != deltaKeyEntry) {
                    if (null == deltaValIt) {
                        deltaValIt = deltaKeyEntry.getValue().entrySet().iterator();
                    }
                    if (deltaValIt.hasNext()) {
                        deltaValEntry = deltaValIt.next();
                        break;
                    }
                    deltaKeyEntry = deltaKeyIt.hasNext() ? deltaKeyIt.next() : null;
                    deltaValIt = null;
                }
                int cmp;
                if (!diskHas && null == deltaValEntry) {
                    break;
                } else if (!diskHas) {
                    cmp = 1;
                } else if (null == deltaValEntry) {
                    cmp = -1;
                } else {
                    cmp = compareKeyValue(diskKey[0], diskValue[0], deltaKeyEntry.getKey(), deltaValEntry.getKey());
                }
                if (cmp < 0) {
                    offOut.writeLong(cs.count);
                    writeTagRecord(out, diskKey[0], diskValue[0], diskUids);
                    count++;
                    diskHas = readTagRecord(in, diskKey, diskValue, diskUids);
                } else if (cmp > 0) {
                    offOut.writeLong(cs.count);
                    writeTagRecord(out, deltaKeyEntry.getKey(), deltaValEntry.getKey(), deltaValEntry.getValue());
                    count++;
                    deltaValEntry = null;
                } else {
                    Set<String> merged = new LinkedHashSet<>(diskUids);
                    merged.addAll(deltaValEntry.getValue());
                    offOut.writeLong(cs.count);
                    writeTagRecord(out, diskKey[0], diskValue[0], merged);
                    count++;
                    diskHas = readTagRecord(in, diskKey, diskValue, diskUids);
                    deltaValEntry = null;
                }
            }
        } finally {
            closeQuietly(in);
        }
        return count;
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

    /**
     * @return 二分找到的ceiling记录 [key, value]，不存在时返回null
     */
    private long[] diskTimeCeiling(long time) throws IOException {
        int index = diskTimeCeilingIndex(time);
        if (index < 0) {
            return null;
        }
        try (RandomAccessFile raf = new RandomAccessFile(timeFile(meta.gen), "r")) {
            raf.seek((long) index * 16);
            return new long[]{raf.readLong(), raf.readLong()};
        }
    }

    private int diskTimeCeilingIndex(long time) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(timeFile(meta.gen), "r")) {
            int lo = 0, hi = meta.timeCount - 1, ans = -1;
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

    private long readTimeKeyAt(int index) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(timeFile(meta.gen), "r")) {
            raf.seek((long) index * 16);
            return raf.readLong();
        }
    }

    private int findUidIndex(String uid, RandomAccessFile offRaf, RandomAccessFile uidRaf) throws IOException {
        int lo = 0, hi = meta.uidCount - 1;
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

    private LinkedList<FileRange> readUidRangesAt(int index, RandomAccessFile offRaf, RandomAccessFile uidRaf) throws IOException {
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
    private int findTagStartIndex(String tagKey, RandomAccessFile offRaf, RandomAccessFile tagRaf) throws IOException {
        int lo = 0, hi = meta.tagCount - 1, ans = meta.tagCount;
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
     * 从定位到的记录开始，顺序扫描同key的标签记录；单次打开文件对完成定位与扫描
     */
    private Void forEachTagOnDisk(String tagKey, BiConsumer<String, Set<String>> consumer) throws IOException {
        try (RandomAccessFile offRaf = new RandomAccessFile(tagOffFile(meta.gen), "r");
             RandomAccessFile tagRaf = new RandomAccessFile(tagFile(meta.gen), "r")) {
            int index = findTagStartIndex(tagKey, offRaf, tagRaf);
            if (index >= meta.tagCount) {
                return null;
            }
            tagRaf.seek(readTagOffsetAt(index, offRaf));
            for (int i = index; i < meta.tagCount; i++) {
                String key = readStringFromRaf(tagRaf);
                if (!key.equals(tagKey)) {
                    break;
                }
                String value = readStringFromRaf(tagRaf);
                consumer.accept(value, readUidSetFromRaf(tagRaf));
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
     * 执行磁盘读取；若因并发flush删除了本实例持有的旧代文件而失败，<br/>
     * 则重读磁盘上的meta文件(原子替换的提交点，始终指向最新完整代)并重试一次
     */
    private <T> T readFromDisk(DiskReadTask<T> task) {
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
                || meta.gen < 1
                || (meta.timeCount > 0 && timeFile(baseFile, meta.gen).length() != (long) meta.timeCount * 16)
                || (meta.uidCount > 0 && uidOffFile(baseFile, meta.gen).length() != (long) meta.uidCount * 8)
                || (meta.tagCount > 0 && tagOffFile(baseFile, meta.gen).length() != (long) meta.tagCount * 8)) {
            return false;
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
     * 删除指定代及以下的索引文件(不包含meta)
     */
    private static void deleteStoreFiles(String base, int maxGen) {
        for (int gen = 1; gen <= maxGen; gen++) {
            deleteQuietly(timeFile(base, gen));
            deleteQuietly(uidFile(base, gen));
            deleteQuietly(uidOffFile(base, gen));
            deleteQuietly(tagFile(base, gen));
            deleteQuietly(tagOffFile(base, gen));
        }
    }

    // ********************孤儿清理********************

    /**
     * 清扫索引目录中的孤儿文件，供定时/手动刷新周期调用：<br/>
     * 1.对应日志文件已不存在(被滚动或删除)的整组索引文件；<br/>
     * 2.无有效meta且全部文件超过阈值的残留(首次flush中断的半成品)；<br/>
     * 3.超过当前代际且超过阈值的崩溃残留文件与meta临时文件。<br/>
     * 仅清理最后修改时间早于阈值的文件，避免误删并发flush正在写入的新文件。<br/>
     * 指定保留文件集合时，ZIP索引以该集合作为刷新窗口，窗口外或源文件已删除的索引立即清扫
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
        if (null != retainedPaths && null != meta.entryName && !retainedPaths.contains(meta.logFilePath)) {
            String base = new File(metaFile.getParentFile(), baseName).getAbsolutePath();
            synchronized (flushLockFor(base)) {
                Meta latest = loadMetaQuietly(metaFile);
                if (null != latest && null != latest.entryName && !retainedPaths.contains(latest.logFilePath)) {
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
        int timeCount;
        int uidCount;
        int tagCount;
        long scannedBytes;
        String configMd5;
        String firstLineText;
        String logFilePath;
        String entryName;
        String sourceFingerprint;
        Map<String, LogPack> uidTempMap;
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
