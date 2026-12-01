package com.soybeany.log.collector.common.service;

import com.soybeany.log.collector.common.data.BaseUnit;
import com.soybeany.log.collector.common.data.LogCollectConfig;
import com.soybeany.log.collector.common.model.loader.LogLineHolder;
import com.soybeany.log.core.model.LogPack;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BaseScanServiceScanLockTest {

    private static final String LINE_REGEX = "^(?<time>\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}) (?<level>INFO) (?<thread>\\S+) (?<uid>\\S+) \\{(?<pos>.+?)}-(?<content>.*)";
    private static final String LOG_LINE = "2026-11-11 16:00:01 INFO t1 u1 {c}-scan-lock-test\r\n";

    @TempDir
    File dir;

    @Test
    void testSameFileScansAreSerialized() throws Exception {
        File file = newLogFile("same.log");
        CountDownLatch firstReached = new CountDownLatch(1);
        CountDownLatch secondReached = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        RecordingScanService service = new RecordingScanService(firstReached, secondReached, release);
        AtomicReference<Throwable> firstError = new AtomicReference<>();
        AtomicReference<Throwable> secondError = new AtomicReference<>();

        Thread first = new Thread(() -> run(service, file, firstError));
        Thread second = new Thread(() -> run(service, file, secondError));
        first.start();
        assertTrue(firstReached.await(5, TimeUnit.SECONDS), "第一个扫描应进入文件处理");
        second.start();
        assertFalse(secondReached.await(300, TimeUnit.MILLISECONDS), "同一文件扫描期间第二个请求不能进入处理");

        release.countDown();
        first.join(10_000L);
        second.join(10_000L);
        assertFalse(first.isAlive());
        assertFalse(second.isAlive());
        assertNull(firstError.get());
        assertNull(secondError.get());
        assertEquals(1, service.maxActive.get(), "同一文件不应出现并行扫描");
    }

    @Test
    void testDifferentFilesCanScanConcurrently() throws Exception {
        File firstFile = newLogFile("first.log");
        File secondFile = newLogFile("second.log");
        CountDownLatch firstReached = new CountDownLatch(1);
        CountDownLatch secondReached = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        RecordingScanService service = new RecordingScanService(firstReached, secondReached, release);
        AtomicReference<Throwable> firstError = new AtomicReference<>();
        AtomicReference<Throwable> secondError = new AtomicReference<>();

        Thread first = new Thread(() -> run(service, firstFile, firstError));
        Thread second = new Thread(() -> run(service, secondFile, secondError));
        first.start();
        second.start();
        assertTrue(firstReached.await(5, TimeUnit.SECONDS));
        assertTrue(secondReached.await(5, TimeUnit.SECONDS), "不同文件不应被同一文件锁串行化");

        release.countDown();
        first.join(10_000L);
        second.join(10_000L);
        assertNull(firstError.get());
        assertNull(secondError.get());
        assertEquals(2, service.maxActive.get());
    }

    private static void run(RecordingScanService service, File file, AtomicReference<Throwable> error) {
        try {
            service.update(file);
        } catch (Throwable e) {
            error.set(e);
        }
    }

    private File newLogFile(String name) throws IOException {
        File file = new File(dir, name);
        Files.write(file.toPath(), LOG_LINE.getBytes(StandardCharsets.UTF_8));
        return file;
    }

    private static LogCollectConfig newConfig() {
        return new LogCollectConfig(LINE_REGEX, "^TAG-(?<key>.+?)-(?<value>.*)", "yyyy-MM-dd HH:mm:ss")
                .withLogCharset("UTF-8");
    }

    private static final class RecordingScanService extends BaseScanService<BaseUnit> {

        private final AtomicInteger active = new AtomicInteger();
        private final AtomicInteger maxActive = new AtomicInteger();
        private final AtomicInteger reached = new AtomicInteger();
        private final CountDownLatch firstReached;
        private final CountDownLatch secondReached;
        private final CountDownLatch release;

        private RecordingScanService(CountDownLatch firstReached, CountDownLatch secondReached, CountDownLatch release) {
            super(newConfig());
            this.firstReached = firstReached;
            this.secondReached = secondReached;
            this.release = release;
        }

        @Override
        public BaseUnit onGetNewUnit(LogCollectConfig logCollectConfig, File logFile) {
            return new BaseUnit(logCollectConfig, logFile);
        }

        @Override
        public void onHandleLogLine(BaseUnit unit, LogLineHolder holder) {
            int current = active.incrementAndGet();
            maxActive.updateAndGet(previous -> Math.max(previous, current));
            int reachedCount = reached.incrementAndGet();
            if (1 == reachedCount) {
                firstReached.countDown();
            } else if (2 == reachedCount) {
                secondReached.countDown();
            }
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                active.decrementAndGet();
            }
        }

        @Override
        public void onHandleLogPack(BaseUnit unit, LogPack logPack) {
        }

        private void update(File file) throws IOException {
            updateAndGetUnit("测试", msg -> { }, file);
        }
    }

}
