package com.mcphub.server.runtime;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.mcphub.core.Connector;
import com.mcphub.core.ConnectorHandle;
import com.mcphub.core.DatasourceDef;
import com.mcphub.core.Env;
import com.mcphub.core.FieldSpec;
import com.mcphub.core.GuardDefaults;
import com.mcphub.core.GuardOverrides;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.ToolUserException;
import com.mcphub.server.HubProperties;
import com.mcphub.server.store.DatasourceRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.health.contributor.Status;

class DatasourceRuntimeTest {

    private final List<DatasourceDef> defs = new CopyOnWriteArrayList<>();
    private final MutableClock clock = new MutableClock();
    private final FakeConnector connector = new FakeConnector();
    private DatasourceRuntime runtime;

    @BeforeEach
    void setUp() {
        runtime = runtime(Runnable::run);
    }

    // 置为 true 时模拟平台库查询失败
    private volatile boolean dbDown;

    private DatasourceRuntime runtime(Executor closer) {
        DatasourceRepository repo = mock(DatasourceRepository.class);
        when(repo.refreshEnabled(any())).thenAnswer(inv -> {
            if (dbDown) {
                throw new IllegalStateException("模拟平台库不可用");
            }
            return new DatasourceRepository.Enabled(Map.of(), List.copyOf(defs));
        });
        var guard = new GuardDefaults(200, 1000, 10, 5, 100_000, 1000, 2000, 262_144, List.of(),
                8L * 1024 * 1024, null);
        var props = new HubProperties(guard, Duration.ofSeconds(5), Duration.ofMinutes(10), Duration.ofSeconds(60), 180,
                org.springframework.util.unit.DataSize.ofMegabytes(2));
        return new DatasourceRuntime(repo, List.of(connector), props, clock, closer);
    }

    private static DatasourceDef def(long version, boolean enabled, boolean broken) {
        return new DatasourceDef(1, "ds", "ds", "fake", Env.TEST, null, Map.of(), Map.of(), GuardOverrides.none(),
                enabled, broken, version);
    }

    private DatasourceDef load(DatasourceDef d) {
        defs.clear();
        defs.add(d);
        runtime.refreshNow();
        return runtime.find(d.code()).orElse(null);
    }

    @Test
    void opensLazilyAndReuses() {
        DatasourceDef d = load(def(1, true, false));
        assertEquals(0, connector.opened.get());
        ConnectorHandle h1 = runtime.handle(d);
        ConnectorHandle h2 = runtime.handle(d);
        assertSame(h1, h2);
        assertEquals(1, connector.opened.get());
    }

    @Test
    void metadataOnlyEditsKeepTheLiveHandleButPublishEachVersion() {
        var original = load(def(1, true, false));
        var first = runtime.handle(original);
        for (int version = 2; version < 8; version++) {
            var edited = load(new DatasourceDef(1, "ds", "名称" + version, "fake", Env.TEST,
                    "备注" + version, Map.of(), Map.of(), GuardOverrides.none(), true, false, version));
            assertEquals(version, runtime.list().getFirst().version());
            assertSame(first, runtime.handle(edited));
        }
        clock.advance(Duration.ofSeconds(61));
        runtime.refreshNow();
        assertSame(first, runtime.handle(original));
        assertEquals(1, connector.opened.get());
        assertEquals(0, connector.closed.get());
    }

    @Test
    void changedDestinationNeverAcceptsAnOldInvocationEvenIfVersionWasNotUpdated() {
        var original = load(def(1, true, false));
        var first = runtime.handle(original);
        var moved = load(new DatasourceDef(1, "ds", "新名", "fake", Env.TEST, null, Map.of("host", "new"),
                Map.of(), GuardOverrides.none(), true, false, original.version()));
        assertThrows(ToolUserException.class, () -> runtime.handle(original));
        var second = runtime.handle(moved);
        assertNotSame(first, second);
        assertThrows(ToolUserException.class, () -> runtime.handle(original));
        assertSame(second, runtime.handle(moved));
        assertEquals(2, connector.opened.get());
    }

    @Test
    void staleInvocationCannotReopenDisabledOrReplacedDatasource() {
        var original = load(def(1, true, false));
        load(def(2, false, false));
        assertThrows(ToolUserException.class, () -> runtime.handle(original));
        var other = load(new DatasourceDef(2, "ds", "新数据源", "fake", Env.TEST, null, Map.of(),
                Map.of(), GuardOverrides.none(), true, false, 1));
        var live = runtime.handle(other);
        assertThrows(ToolUserException.class, () -> runtime.handle(original));
        assertSame(live, runtime.handle(other));
        assertEquals(1, connector.opened.get());
    }

    @Test
    void disablingDuringOpenDoesNotReopenOrHandOutRetiredConnection() throws Exception {
        var original = load(def(1, true, false));
        connector.gate = new CountDownLatch(1);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var waiting = pool.submit(() -> runtime.handle(original));
            try {
                assertTrue(connector.opening.await(5, TimeUnit.SECONDS));
                load(def(2, false, false));
            } finally {
                connector.gate.countDown();
            }
            var failure = assertThrows(ExecutionException.class, () -> waiting.get(5, TimeUnit.SECONDS));
            assertTrue(failure.getCause() instanceof ToolUserException);
        }
        assertEquals(1, connector.opened.get());
        clock.advance(Duration.ofSeconds(65));
        runtime.refreshNow();
        assertEquals(1, connector.closed.get());
    }

    @Test
    void refreshFailureDoesNotStopRetiredAndIdleCleanup() {
        var old = runtime.handle(load(def(1, true, false)));
        var current = runtime.handle(load(def(2, true, false)));
        clock.advance(Duration.ofMinutes(12));
        dbDown = true;
        runtime.refreshNow();
        assertFalse(runtime.refreshStatus().ok());
        assertTrue(runtime.find("ds").isPresent());
        assertTrue(((FakeHandle) old).closed);
        assertTrue(((FakeHandle) current).closed);
    }

    @Test
    void versionChangeRetiresOldHandle() {
        DatasourceDef v1 = load(def(1, true, false));
        ConnectorHandle h1 = runtime.handle(v1);
        DatasourceDef v2 = load(def(2, true, false));
        assertEquals(2, v2.version());
        ConnectorHandle h2 = runtime.handle(v2);
        assertNotSame(h1, h2);
        assertEquals(2, connector.opened.get());
        assertEquals(0, connector.closed.get());
        clock.advance(Duration.ofSeconds(61));
        runtime.refreshNow();
        assertEquals(1, connector.closed.get());
        assertTrue(((FakeHandle) h1).closed);
    }

    @Test
    void inFlightCallOnRetiredHandleStillWorks() {
        DatasourceDef v1 = load(def(1, true, false));
        FakeHandle old = (FakeHandle) runtime.handle(v1);
        load(def(2, true, false));
        clock.advance(Duration.ofSeconds(30));
        runtime.refreshNow();
        assertEquals("ok-1", old.query());
        clock.advance(Duration.ofSeconds(31));
        runtime.refreshNow();
        assertThrows(IllegalStateException.class, old::query);
    }

    @Test
    void staleDefDoesNotReplaceNewerHandle() {
        DatasourceDef v1 = load(def(1, true, false));
        DatasourceDef v2 = load(def(2, true, false));
        ConnectorHandle h2 = runtime.handle(v2);
        assertSame(h2, runtime.handle(v1));
        assertEquals(1, connector.opened.get());
    }

    @Test
    void disabledDatasourceNotFound() {
        DatasourceDef v1 = load(def(1, true, false));
        runtime.handle(v1);
        assertNull(load(def(2, false, false)));
        assertEquals(0, connector.closed.get());
        clock.advance(Duration.ofSeconds(61));
        runtime.refreshNow();
        assertEquals(1, connector.closed.get());
    }

    @Test
    void idleHandleClosed() {
        DatasourceDef d = load(def(1, true, false));
        runtime.handle(d);
        clock.advance(Duration.ofMinutes(9));
        runtime.handle(d);
        clock.advance(Duration.ofMinutes(9));
        runtime.refreshNow();
        assertEquals(0, connector.closed.get());
        clock.advance(Duration.ofMinutes(2));
        runtime.refreshNow();
        assertEquals(1, connector.closed.get());
        runtime.handle(d);
        assertEquals(2, connector.opened.get());
    }

    @Test
    void brokenSecretsRefused() {
        DatasourceDef brokenDef = load(def(1, true, true));
        var e = assertThrows(ToolUserException.class, () -> runtime.handle(brokenDef));
        assertEquals("该数据源的密码需要管理员在后台重新填写", e.getMessage());
        assertEquals(0, connector.opened.get());
    }

    @Test
    void concurrentFirstOpenOpensOnce() throws Exception {
        DatasourceDef d = load(def(1, true, false));
        connector.gate = new CountDownLatch(1);
        List<Future<ConnectorHandle>> futures = new ArrayList<>();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 16; i++) {
                futures.add(pool.submit(() -> runtime.handle(d)));
            }
            try {
                assertTrue(connector.opening.await(5, TimeUnit.SECONDS));
            } finally {
                connector.gate.countDown();
            }
            ConnectorHandle first = futures.getFirst().get(5, TimeUnit.SECONDS);
            for (Future<ConnectorHandle> f : futures) {
                assertSame(first, f.get(5, TimeUnit.SECONDS));
            }
        }
        assertEquals(1, connector.opened.get());
    }

    @Test
    void openFailureIsNotCached() {
        DatasourceDef d = load(def(1, true, false));
        connector.failNext = true;
        assertThrows(IllegalStateException.class, () -> runtime.handle(d));
        assertDoesNotThrow(() -> runtime.handle(d));
        assertEquals(2, connector.opened.get());
    }

    @Test
    void retiredHandleClosedOffTheRefreshThread() {
        List<Runnable> queued = new ArrayList<>();
        runtime = runtime(queued::add);
        DatasourceDef v1 = load(def(1, true, false));
        runtime.handle(v1);
        load(def(2, true, false));
        clock.advance(Duration.ofSeconds(61));
        runtime.refreshNow();
        assertEquals(0, connector.closed.get());
        assertEquals(1, queued.size());
        queued.forEach(Runnable::run);
        assertEquals(1, connector.closed.get());
    }

    @Test
    void c13InitialRefreshIsSynchronous() {
        defs.add(def(1, true, false));
        assertTrue(runtime.find("ds").isEmpty());
        assertFalse(runtime.refreshStatus().ok());
        // 容器初始化完成时同步刷新一次，Web 服务开始接请求前快照就绪
        runtime.afterSingletonsInstantiated();
        assertTrue(runtime.find("ds").isPresent());
        assertTrue(runtime.refreshStatus().ok());
    }

    @Test
    void c2RefreshFailureIsRecordedAndSnapshotKept() {
        Logger log = (Logger) LoggerFactory.getLogger(DatasourceRuntime.class);
        ListAppender<ILoggingEvent> captured = new ListAppender<>();
        captured.start();
        log.addAppender(captured);
        log.setAdditive(false);
        try {
            load(def(1, true, false));
            assertTrue(runtime.refreshStatus().ok());
            dbDown = true;
            assertDoesNotThrow(runtime::refreshNow);
            // 刷新失败计入状态，保留上一次的快照
            assertFalse(runtime.refreshStatus().ok());
            assertEquals("IllegalStateException", runtime.refreshStatus().error());
            assertEquals("IllegalStateException",
                    new DatasourceRefreshHealthIndicator(runtime).health().getDetails().get("error"));
            assertTrue(runtime.find("ds").isPresent());
            assertEquals(1, captured.list.size());
            dbDown = false;
            runtime.refreshNow();
            assertTrue(runtime.refreshStatus().ok());
        } finally {
            log.detachAppender(captured);
            log.setAdditive(true);
        }
    }

    @Test
    void closeFailureKeepsTheDatasourceIdButDoesNotLogDriverMessages() {
        Logger log = (Logger) LoggerFactory.getLogger(DatasourceRuntime.class);
        var captured = new ListAppender<ILoggingEvent>();
        captured.start();
        log.addAppender(captured);
        boolean additive = log.isAdditive();
        var level = log.getLevel();
        log.setLevel(ch.qos.logback.classic.Level.WARN);
        log.setAdditive(false);
        try {
            runtime.handle(load(def(1, true, false)));
            connector.closeFailure = new IllegalStateException("private-driver-detail");
            assertDoesNotThrow(runtime::shutdown);
            assertEquals(1, connector.closed.get());
            assertEquals(1, captured.list.size());
            var event = captured.list.getFirst();
            assertNull(event.getThrowableProxy());
            assertFalse(event.getFormattedMessage().contains("private-driver-detail"));
            assertTrue(event.getFormattedMessage().contains("id=1"));
            assertTrue(event.getFormattedMessage().contains("IllegalStateException"));
        } finally {
            log.detachAppender(captured);
            log.setLevel(level);
            log.setAdditive(additive);
            captured.stop();
        }
    }

    @Test
    void c2HealthIndicatorFollowsRefreshStatus() {
        DatasourceRefreshHealthIndicator indicator = new DatasourceRefreshHealthIndicator(runtime);
        assertEquals(Status.DOWN, indicator.health(false).getStatus());
        load(def(1, true, false));
        assertEquals(Status.UP, indicator.health(false).getStatus());
    }

    @Test
    void shutdownAlsoWaitsForAnAlreadyQueuedIdleClose() throws Exception {
        var queue = new java.util.concurrent.LinkedBlockingQueue<Runnable>();
        runtime = runtime(queue::add);
        var d = load(def(1, true, false));
        runtime.handle(d);
        clock.advance(Duration.ofMinutes(11));
        runtime.refreshNow();
        var idle = queue.remove();
        runtime.handle(d);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var stopping = pool.submit(runtime::shutdown);
            try {
                var active = queue.poll(5, TimeUnit.SECONDS);
                assertTrue(active != null);
                active.run();
                assertThrows(java.util.concurrent.TimeoutException.class,
                        () -> stopping.get(100, TimeUnit.MILLISECONDS));
            } finally {
                idle.run();
            }
            stopping.get(5, TimeUnit.SECONDS);
        }
        assertEquals(2, connector.closed.get());
    }

    @Test
    void shutdownRejectsNewHandlesEvenAfterAnAdditionalRefresh() {
        var d = load(def(1, true, false));
        runtime.shutdown();
        runtime.refreshNow();
        assertThrows(ToolUserException.class, () -> runtime.handle(d));
        assertTrue(runtime.list().isEmpty());
        assertEquals(0, connector.opened.get());
    }

    @Test
    void shutdownClosesLateOpenExactlyOnceWithoutRetrying() throws Exception {
        var retiredClosed = new CountDownLatch(1);
        runtime = runtime(command -> {
            command.run();
            retiredClosed.countDown();
        });
        runtime.handle(load(def(1, true, false)));
        var d = load(def(2, true, false));
        connector.opening = new CountDownLatch(1);
        connector.gate = new CountDownLatch(1);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var pending = pool.submit(() -> runtime.handle(d));
            Future<?> stopping;
            try {
                assertTrue(connector.opening.await(5, TimeUnit.SECONDS));
                stopping = pool.submit(runtime::shutdown);
                assertTrue(retiredClosed.await(5, TimeUnit.SECONDS));
            } finally {
                connector.gate.countDown();
            }
            stopping.get(5, TimeUnit.SECONDS);
            var failure = assertThrows(ExecutionException.class, () -> pending.get(5, TimeUnit.SECONDS));
            assertTrue(failure.getCause() instanceof ToolUserException);
        }
        runtime.shutdown();
        assertEquals(2, connector.opened.get());
        assertEquals(2, connector.closed.get());
    }

    @Test
    void c14ShutdownWaitsForHandlesToClose() {
        connector.slowClose = Duration.ofMillis(300);
        runtime = runtime(Executors.newVirtualThreadPerTaskExecutor());
        DatasourceDef v1 = load(def(1, true, false));
        FakeHandle old = (FakeHandle) runtime.handle(v1);
        DatasourceDef v2 = load(def(2, true, false));
        FakeHandle current = (FakeHandle) runtime.handle(v2);
        runtime.shutdown();
        // 退役句柄和当前句柄都在 shutdown 返回前关完
        assertTrue(old.closed);
        assertTrue(current.closed);
    }

    // 可手动拨动的时钟
    private static final class MutableClock extends Clock {
        private volatile Instant now = Instant.parse("2026-12-09T00:00:00Z");

        void advance(Duration d) {
            now = now.plus(d);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    // 记录打开和关闭次数的假连接器
    private static final class FakeConnector implements Connector {
        final AtomicInteger opened = new AtomicInteger();
        final AtomicInteger closed = new AtomicInteger();
        volatile CountDownLatch opening = new CountDownLatch(1);
        volatile CountDownLatch gate;
        volatile boolean failNext;
        volatile RuntimeException closeFailure;
        // 关闭句柄的耗时，模拟连接池关闭较慢
        volatile Duration slowClose = Duration.ZERO;

        @Override
        public String type() {
            return "fake";
        }

        @Override
        public String displayName() {
            return "Fake";
        }

        @Override
        public String toolGroup() {
            return "sql";
        }

        @Override
        public List<FieldSpec> configFields() {
            return List.of();
        }

        @Override
        public ConnectorHandle open(DatasourceDef def, GuardPolicy policy) {
            opened.incrementAndGet();
            opening.countDown();
            CountDownLatch g = gate;
            if (g != null) {
                try {
                    g.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (failNext) {
                failNext = false;
                throw new IllegalStateException("数据源连接失败");
            }
            return new FakeHandle(this, def.version());
        }
    }

    private static final class FakeHandle implements ConnectorHandle {
        private final FakeConnector owner;
        private final long version;
        volatile boolean closed;

        FakeHandle(FakeConnector owner, long version) {
            this.owner = owner;
            this.version = version;
        }

        String query() {
            if (closed) {
                throw new IllegalStateException("句柄已关闭");
            }
            return "ok-" + version;
        }

        @Override
        public void ping() {
        }

        @Override
        public synchronized void close() {
            try {
                Thread.sleep(owner.slowClose.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (!closed) {
                closed = true;
                owner.closed.incrementAndGet();
                if (owner.closeFailure != null) {
                    throw owner.closeFailure;
                }
            }
        }
    }
}
