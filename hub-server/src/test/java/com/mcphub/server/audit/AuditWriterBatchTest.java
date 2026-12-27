package com.mcphub.server.audit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.mcphub.server.store.AuditRepository;
import com.mcphub.server.store.AuditRow;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

/**
 * C10：审计走有界队列、后台批量写；队列满时改为调用线程同步写并计数告警；停机时刷完队列。
 */
class AuditWriterBatchTest {

    /** 记录每次批量写入大小的假仓库。 */
    private static final class RecordingRepository extends AuditRepository {
        final List<Integer> batches = new CopyOnWriteArrayList<>();
        final AtomicInteger singles = new AtomicInteger();
        final List<String> singleThreads = new CopyOnWriteArrayList<>();
        volatile CountDownLatch gate;
        // 批量写一律失败、逐条写时这些 tokenId 失败，模拟一批里有写不进去的行
        volatile boolean batchFails;
        // 批量写抛出取不到连接的异常
        volatile boolean noConnection;
        final java.util.Set<Long> badRows = java.util.concurrent.ConcurrentHashMap.newKeySet();

        RecordingRepository() {
            super(null);
        }

        @Override
        public void insertBatch(List<AuditRow> rows) {
            CountDownLatch g = gate;
            if (g != null) {
                try {
                    g.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (noConnection) {
                throw new org.springframework.jdbc.CannotGetJdbcConnectionException("模拟取不到连接");
            }
            if (batchFails) {
                throw new IllegalStateException("模拟批量写失败");
            }
            batches.add(rows.size());
        }

        @Override
        public void insert(AuditRow r) {
            if (badRows.contains(r.tokenId())) {
                throw new IllegalStateException("模拟单行写失败");
            }
            singles.incrementAndGet();
            singleThreads.add(Thread.currentThread().getName());
        }

        int total() {
            return batches.stream().mapToInt(Integer::intValue).sum() + singles.get();
        }
    }

    private final Logger log = (Logger) LoggerFactory.getLogger(AuditWriter.class);
    private final ListAppender<ILoggingEvent> captured = new ListAppender<>();

    @BeforeEach
    void setUp() {
        // 告警只收集、不打印；测试配置的根级别是 ERROR，这里放开到 WARN 才收得到
        captured.start();
        log.addAppender(captured);
        log.setAdditive(false);
        log.setLevel(Level.WARN);
    }

    @AfterEach
    void tearDown() {
        log.detachAppender(captured);
        log.setAdditive(true);
        log.setLevel(null);
    }

    private static AuditRow row(int i) {
        return new AuditRow((long) i, "u", "t", null, null, null, null, 0, null, "SUCCESS", null, null, null, null);
    }

    @Test
    void c10WritesInBatchesAndDrainsOnShutdown() {
        RecordingRepository repo = new RecordingRepository();
        AuditWriter writer = new AuditWriter(repo, 10_000, 500);
        for (int i = 0; i < 1200; i++) {
            writer.write(row(i));
        }
        writer.shutdown();
        // 停机返回时全部落库，且每批不超过 500 条，没有逐条写
        assertEquals(1200, repo.total());
        assertEquals(0, repo.singles.get());
        assertTrue(repo.batches.stream().allMatch(n -> n <= 500), repo.batches.toString());
        assertTrue(repo.batches.size() < 1200, repo.batches.toString());
    }

    @Test
    void c10FullQueueFallsBackToSynchronousWrite() {
        RecordingRepository repo = new RecordingRepository();
        repo.gate = new CountDownLatch(1);
        AuditWriter writer = new AuditWriter(repo, 5, 2);
        // 后台线程卡在第一批，队列很快写满，之后的写入在调用线程同步完成
        for (int i = 0; i < 50; i++) {
            writer.write(row(i));
        }
        assertTrue(repo.singles.get() > 0);
        assertTrue(repo.singleThreads.stream().allMatch(n -> n.equals(Thread.currentThread().getName())));
        assertEquals(repo.singles.get(), writer.overflowCount());
        assertTrue(captured.list.stream().anyMatch(e -> e.getFormattedMessage().contains("审计队列已满")));
        repo.gate.countDown();
        writer.shutdown();
        assertEquals(50, repo.total());
    }

    @Test
    void c10BatchFailureFallsBackToRowByRow() {
        RecordingRepository repo = new RecordingRepository();
        repo.batchFails = true;
        repo.badRows.add(3L);
        AuditWriter writer = new AuditWriter(repo, 100, 50);
        for (int i = 0; i < 10; i++) {
            writer.write(row(i));
        }
        writer.shutdown();
        // 批量失败后逐条重试，只丢真正写不进去的那一条
        assertEquals(9, repo.singles.get());
        assertTrue(captured.list.stream().anyMatch(e -> e.getFormattedMessage().contains("写审计失败")));
    }

    @Test
    void c10ConnectionFailureNotRetriedRowByRow() {
        RecordingRepository repo = new RecordingRepository();
        repo.noConnection = true;
        AuditWriter writer = new AuditWriter(repo, 100, 50);
        for (int i = 0; i < 10; i++) {
            writer.write(row(i));
        }
        writer.shutdown();
        // 平台库连不上时不逐条重试（否则每条都要再等一次连接超时），整批记日志并计数
        assertEquals(0, repo.singles.get());
        assertEquals(10, writer.droppedCount());
        assertTrue(captured.list.stream().anyMatch(e -> e.getFormattedMessage().contains("批量写审计失败")));
    }
}
