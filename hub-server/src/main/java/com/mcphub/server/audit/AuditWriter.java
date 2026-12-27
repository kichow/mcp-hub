package com.mcphub.server.audit;

import com.mcphub.server.store.AuditRepository;
import com.mcphub.server.store.AuditRow;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.stereotype.Component;

/**
 * 审计写入：放进有界队列，由后台线程按批写库，调用线程不等待落库。
 * 队列满时改为在调用线程同步写（审计不丢，代价是这次调用多等一次写库）并计数告警；停机时把队列写完。
 * 写入失败只记错误日志，不影响工具调用。
 */
@Component
public class AuditWriter {

    private static final Logger LOG = LoggerFactory.getLogger(AuditWriter.class);
    // 队列容量
    static final int CAPACITY = 10_000;
    // 每批最多条数
    static final int BATCH = 500;
    // 后台线程等待新审计的最长时间，也是停机检查的间隔
    private static final Duration POLL = Duration.ofMillis(200);
    // 停机时等待后台线程写完的上限
    private static final Duration SHUTDOWN_WAIT = Duration.ofSeconds(10);
    // 队列满的告警频率：第 1 次和之后每 1000 次记一条
    private static final long WARN_EVERY = 1000;

    private final AuditRepository repository;
    private final BlockingQueue<AuditRow> queue;
    private final int capacity;
    private final int batch;
    private final Thread worker;
    // 队列满后改为同步写的累计次数
    private final AtomicLong overflow = new AtomicLong();
    // 写库失败丢掉的累计条数
    private final AtomicLong dropped = new AtomicLong();
    private volatile boolean running = true;

    @Autowired
    public AuditWriter(AuditRepository repository) {
        this(repository, CAPACITY, BATCH);
    }

    AuditWriter(AuditRepository repository, int capacity, int batch) {
        this.repository = repository;
        this.queue = new ArrayBlockingQueue<>(capacity);
        this.capacity = capacity;
        this.batch = batch;
        this.worker = Thread.ofVirtual().name("audit-writer").start(this::loop);
    }

    /**
     * 提交一条审计；statement、error_message 的截断由 {@link AuditRepository#insertBatch} 完成。
     *
     * @param row 审计记录
     */
    public void write(AuditRow row) {
        if (!running) {
            // 停机后不再排队，直接同步写
            writeNow(row);
            return;
        }
        if (!queue.offer(row)) {
            long n = overflow.incrementAndGet();
            if (n == 1 || n % WARN_EVERY == 0) {
                LOG.warn("审计队列已满（容量 {}），改为同步写入，累计 {} 次", capacity, n);
            }
            writeNow(row);
            return;
        }
        // 与停机竞争：入队后发现已停机，后台线程可能已经退出，自己把队列写完
        if (!running) {
            drainNow();
        }
    }

    /**
     * 队列满后改为同步写入的累计次数。
     *
     * @return 次数
     */
    public long overflowCount() {
        return overflow.get();
    }

    /**
     * 写库失败丢掉的审计累计条数。
     *
     * @return 条数
     */
    public long droppedCount() {
        return dropped.get();
    }

    /**
     * 停止时让后台线程写完队列，超时后剩余的由当前线程写完。
     */
    @PreDestroy
    void shutdown() {
        running = false;
        try {
            worker.join(SHUTDOWN_WAIT);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        drainNow();
    }

    // 后台线程：等到第一条后把队列里已有的一起取出，按批写库；停机后写完剩余再退出
    private void loop() {
        List<AuditRow> buffer = new ArrayList<>(batch);
        while (running || !queue.isEmpty()) {
            AuditRow first;
            try {
                first = queue.poll(POLL.toMillis(), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if (first == null) {
                continue;
            }
            buffer.add(first);
            queue.drainTo(buffer, batch - 1);
            flush(buffer);
            buffer.clear();
        }
    }

    private void drainNow() {
        List<AuditRow> buffer = new ArrayList<>(batch);
        while (queue.drainTo(buffer, batch) > 0) {
            flush(buffer);
            buffer.clear();
        }
    }

    // 先整批写；整批失败（如某一行超出列长度）时退回逐条写，只丢真正写不进去的行。
    // 取不到平台库连接时逐条重试只会把等待时间放大，这一批直接记日志并计数
    private void flush(List<AuditRow> rows) {
        try {
            repository.insertBatch(List.copyOf(rows));
        } catch (DataAccessResourceFailureException e) {
            dropped.addAndGet(rows.size());
            // 不记语句原文，只记条数和第一条的定位字段
            AuditRow r = rows.getFirst();
            LOG.error("批量写审计失败（平台库不可用），{} 条丢失，累计丢失 {} 条: 首条 tool={}, datasource={}, user={}",
                    rows.size(), dropped.get(), r.tool(), r.datasourceCode(), r.userName(), e);
        } catch (RuntimeException e) {
            rows.forEach(this::writeNow);
        }
    }

    private void writeNow(AuditRow row) {
        try {
            repository.insert(row);
        } catch (RuntimeException e) {
            dropped.incrementAndGet();
            // 不记语句原文，只记定位用的字段
            LOG.error("写审计失败: tool={}, datasource={}, user={}", row.tool(), row.datasourceCode(),
                    row.userName(), e);
        }
    }
}
