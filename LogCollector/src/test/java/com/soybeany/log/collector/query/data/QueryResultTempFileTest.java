package com.soybeany.log.collector.query.data;

import com.soybeany.log.core.model.LogException;
import com.soybeany.log.core.model.LogLine;
import com.soybeany.log.core.model.LogPack;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 查询结果临时文件存储的单元测试
 */
class QueryResultTempFileTest {

    @TempDir
    File tempDir;

    private QueryTempFileStore store;

    @BeforeEach
    void setUp() {
        store = new QueryTempFileStore(1800_000);
    }

    @AfterEach
    void tearDown() {
        store.close();
    }

    @Test
    void testWriteAndStreamReadPacks() throws IOException {
        List<LogPack> packs = newPacks(3, 5);
        File file = store.getFile("page.packs");
        QueryResultFiles.writePacks(file, packs);

        FileStoredLogPacks stored = new FileStoredLogPacks(file, packs.size());
        assertEquals(3, stored.size());
        // 流式迭代应与原列表逐条相等
        List<LogPack> loaded = new ArrayList<>(stored);
        assertEquals(packs.size(), loaded.size());
        for (int i = 0; i < packs.size(); i++) {
            assertEquals(packs.get(i).uid, loaded.get(i).uid);
            assertEquals(packs.get(i).logLines.size(), loaded.get(i).logLines.size());
            assertEquals(packs.get(i).logLines.get(0).content, loaded.get(i).logLines.get(0).content);
        }
        // 每次独立迭代都应可重复读取
        assertEquals(3, new ArrayList<>(stored).size());
        // get(i)随机访问
        assertEquals(packs.get(1).uid, stored.get(1).uid);
        // 越界
        assertThrows(IndexOutOfBoundsException.class, () -> stored.get(3));
        // 不可变
        assertThrows(UnsupportedOperationException.class, () -> stored.add(packs.get(0)));
    }

    @Test
    void testStreamingIteratorDoesNotLoadAllAtOnce() throws IOException {
        // 无法直接断言内存，但可断言迭代器语义：耗尽后hasNext为false且再次next抛异常
        List<LogPack> packs = newPacks(2, 2);
        File file = store.getFile("page.packs");
        QueryResultFiles.writePacks(file, packs);
        Iterator<LogPack> iterator = new FileStoredLogPacks(file, packs.size()).iterator();
        assertTrue(iterator.hasNext());
        assertTrue(iterator.hasNext());
        iterator.next();
        iterator.next();
        assertFalse(iterator.hasNext());
        assertThrows(NoSuchElementException.class, iterator::next);
    }

    @Test
    void testRandomAccessUsesRecordOffsets() throws IOException {
        List<LogPack> packs = newPacks(50, 5);
        File file = store.getFile("indexed.packs");
        QueryResultFiles.writePacks(file, packs);
        FileStoredLogPacks stored = new FileStoredLogPacks(file, packs.size());

        assertEquals(packs.get(49).uid, stored.get(49).uid);
        assertEquals(packs.get(0).uid, stored.get(0).uid);
        assertEquals(packs.get(25).logLines.get(4).content, stored.get(25).logLines.get(4).content);
    }

    @Test
    void testCarryOverStateRoundTrip() {
        List<LogPack> unused = new LinkedList<>(newPacks(2, 3));
        Map<String, LogPack> uidTempMap = new HashMap<>();
        LogPack incomplete = newPack("u-temp", 2);
        incomplete.endTag = null;
        uidTempMap.put("u-temp", incomplete);

        File stateFile = store.getFile("next.state");
        QueryResultState state = new QueryResultState();
        state.id = "next";
        state.unusedFilteredResults = unused;
        state.uidTempMap = uidTempMap;
        QueryResultFiles.writeState(stateFile, state);

        QueryResultState restored = QueryResultFiles.readState(stateFile);

        assertEquals("next", restored.id);
        assertEquals(2, restored.unusedFilteredResults.size());
        assertEquals("u0", restored.unusedFilteredResults.get(0).uid);
        assertEquals(1, restored.uidTempMap.size());
        assertEquals("u-temp", restored.uidTempMap.get("u-temp").uid);
        // 复用文件二次读取(内容保持完整)
        QueryResultState restoredAgain = QueryResultFiles.readState(stateFile);
        assertEquals(2, restoredAgain.unusedFilteredResults.size());
    }

    @Test
    void testCorruptStateReadFailsClearly() throws IOException {
        File stateFile = store.getFile("broken.state");
        Files.write(stateFile.toPath(), new byte[]{1, 2, 3});
        LogException error = assertThrows(LogException.class, () -> QueryResultFiles.readState(stateFile));
        assertTrue(error.getMessage().contains("跨页状态临时文件读取异常"));
    }

    @Test
    void testAtomicWriteLeavesNoTempFile() throws IOException {
        File file = store.getFile("page.packs");
        QueryResultFiles.writePacks(file, newPacks(1, 1));
        File[] files = store.getFile(".").listFiles();
        assertEquals(1, files.length, "写入完成后目录内应只剩最终文件");
        assertEquals("page.packs", files[0].getName());
    }

    @Test
    void testSweepDeletesOnlyStaleFiles() throws IOException, InterruptedException {
        File fresh = store.getFile("fresh.packs");
        File stale = store.getFile("stale.packs");
        QueryResultFiles.writePacks(fresh, newPacks(1, 1));
        QueryResultFiles.writePacks(stale, newPacks(1, 1));
        // 把stale的修改时间拨到过去
        assertTrue(stale.setLastModified(System.currentTimeMillis() - 3600_000));
        store.sweep(1800_000);
        assertFalse(stale.exists(), "过期文件应被清扫");
        assertTrue(fresh.exists(), "新鲜文件应保留");
    }

    @Test
    void testCloseDeletesWholeDir() throws IOException {
        File file = store.getFile("page.packs");
        QueryResultFiles.writePacks(file, newPacks(1, 1));
        File parent = file.getParentFile();
        store.close();
        assertFalse(parent.exists(), "close后整个临时目录应被删除");
        assertFalse(Files.exists(parent.toPath()));
    }

    @Test
    void testSweepDeletesOrphanDirsOfDeadInstances() throws IOException {
        // 用独立的基目录，模拟多个实例共享logpicker-query基目录
        File base = new File(tempDir, "logpicker-query");
        QueryTempFileStore alive = new QueryTempFileStore(base, 60_000);
        QueryTempFileStore dead = new QueryTempFileStore(base, 60_000);
        // dead实例写入文件后"死亡"(不再活动)：目录最后修改时间拨到2小时前
        QueryResultFiles.writePacks(dead.getFile("page.packs"), newPacks(1, 1));
        assertTrue(dead.getDir().setLastModified(System.currentTimeMillis() - 7200_000));
        // 活跃实例近期虽无新写入，但目录应保留
        QueryResultFiles.writePacks(alive.getFile("page.packs"), newPacks(1, 1));
        QueryTempFileStore sweeper = new QueryTempFileStore(base, 60_000);
        try {
            sweeper.sweep(1800_000);
            assertFalse(dead.getDir().exists(), "死亡实例的孤儿目录应被清扫");
            assertTrue(alive.getDir().exists(), "活跃实例的目录应保留");
            assertTrue(sweeper.getDir().exists(), "清扫者自身的目录应保留");
        } finally {
            alive.close();
            dead.close();
            sweeper.close();
        }
    }

    @Test
    void testSweepKeepsFreshOrphanDirs() throws IOException {
        File base = new File(tempDir, "logpicker-query-fresh");
        QueryTempFileStore sweeper = new QueryTempFileStore(base, 60_000);
        // 其他实例的目录足够新鲜(即使它已死亡不久)，不应被清扫
        File foreign = new File(base, UUID.randomUUID().toString());
        assertTrue(foreign.mkdirs());
        QueryTempFileStore victim = new QueryTempFileStore(base, 60_000);
        try {
            sweeper.sweep(0);
            assertTrue(foreign.exists(), "新鲜的目录不应被清扫");
            assertTrue(victim.getDir().exists(), "清扫者自身的目录应保留");
        } finally {
            sweeper.close();
            victim.close();
        }
    }

    // ********************内部工具********************

    private static List<LogPack> newPacks(int packCount, int lineCount) {
        List<LogPack> result = new ArrayList<>();
        for (int i = 0; i < packCount; i++) {
            result.add(newPack("u" + i, lineCount));
        }
        return result;
    }

    private static LogPack newPack(String uid, int lineCount) {
        LogPack pack = new LogPack();
        pack.uid = uid;
        pack.thread = "thread-" + uid;
        LocalDateTime base = LocalDateTime.of(2026, 11, 12, 10, 0, 0);
        for (int i = 0; i < lineCount; i++) {
            LogLine line = new LogLine();
            line.time = base.plusSeconds(i);
            line.uid = uid;
            line.thread = pack.thread;
            line.level = "INFO";
            line.content = "content-" + uid + "-" + i;
            line.pos = "pos-" + i;
            pack.logLines.add(line);
        }
        return pack;
    }

}
