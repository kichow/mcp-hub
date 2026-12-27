package com.mcphub.server.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.mcphub.core.Connector;
import com.mcphub.core.ConnectorHandle;
import com.mcphub.core.DatasourceDef;
import com.mcphub.core.FieldSpec;
import com.mcphub.core.GuardDefaults;
import com.mcphub.core.GuardPolicy;
import com.mcphub.mysql.MySqlConnector;
import com.mcphub.server.HubProperties;
import com.mcphub.server.admin.DatasourceService.TestRequest;
import com.mcphub.server.admin.DatasourceService.TestResult;
import com.mcphub.server.runtime.ConnectorRegistry;
import com.mcphub.server.support.MySqlTestBase;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

/**
 * 权限检查因超时被中断后，临时句柄的连接池要能干净地关闭：中断标志不能带进 HikariDataSource.close()。
 */
class DatasourceTestInterruptIT extends MySqlTestBase {

    private static final String TYPE = "mysql-interrupt";
    private static final GuardDefaults DEFAULTS = new GuardDefaults(200, 1000, 10, 5, 100000L, 1000, 2000, 256 * 1024,
            List.of(), 8L * 1024 * 1024, null);

    @Test
    void failedPingClosesWithClearedInterruptAndDoesNotLogDriverSecrets() {
        var interrupted = new AtomicBoolean(true);
        var closed = new AtomicBoolean();
        String secret = "test-credential-never-log";
        var connector = mock(Connector.class);
        when(connector.type()).thenReturn(TYPE);
        when(connector.toolGroup()).thenReturn("sql");
        when(connector.configFields()).thenReturn(new MySqlConnector().configFields());
        when(connector.open(any(), any())).thenReturn(new ConnectorHandle() {
            @Override
            public void ping() {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("ping failed", new IllegalArgumentException("rejected " + secret));
            }

            @Override
            public void close() {
                interrupted.set(Thread.currentThread().isInterrupted());
                closed.set(true);
            }
        });
        var registry = mock(ConnectorRegistry.class);
        when(registry.find(TYPE)).thenReturn(Optional.of(connector));
        var service = new DatasourceService(null, registry, null, null,
                new HubProperties(DEFAULTS, null, null, null, 0, null), null, null);
        var logger = (Logger) LoggerFactory.getLogger(DatasourceService.class);
        var previous = logger.getLevel();
        boolean additive = logger.isAdditive();
        var capture = new ListAppender<ILoggingEvent>();
        capture.start();
        logger.addAppender(capture);
        logger.setAdditive(false);
        logger.setLevel(Level.WARN);
        try {
            var result = service.test(new TestRequest(null, TYPE, "test",
                    Map.of("host", "example", "username", "reader"), Map.of("password", secret), null, null));
            assertFalse(result.ok());
            assertEquals("rejected ******", result.message());
            assertTrue(closed.get());
            assertEquals(1, capture.list.size());
            var event = capture.list.getFirst();
            assertFalse(event.getFormattedMessage().contains(secret));
            if (event.getThrowableProxy() != null) {
                assertFalse(ch.qos.logback.classic.spi.ThrowableProxyUtil.asString(event.getThrowableProxy()).contains(secret));
            }
            assertFalse(interrupted.get(), "探测失败后关闭句柄时不应带着中断标志");
        } finally {
            logger.detachAppender(capture);
            logger.setLevel(previous);
            logger.setAdditive(additive);
            capture.stop();
        }
    }

    @Test
    void interruptedCheckStillClosesThePoolCleanly() throws Exception {
        MySqlConnector mysql = new MySqlConnector();
        CountDownLatch closed = new CountDownLatch(1);
        AtomicBoolean interruptedAtClose = new AtomicBoolean();
        // 真实的 MySQL 句柄，只把权限检查换成会卡住的版本；被中断后像 JDBC 驱动一样保留中断标志并返回
        Connector connector = new Connector() {
            @Override
            public String type() {
                return TYPE;
            }

            @Override
            public String displayName() {
                return "MySQL（检查卡住）";
            }

            @Override
            public String toolGroup() {
                return mysql.toolGroup();
            }

            @Override
            public List<FieldSpec> configFields() {
                return mysql.configFields();
            }

            @Override
            public ConnectorHandle open(DatasourceDef def, GuardPolicy policy) {
                ConnectorHandle real = mysql.open(def, policy);
                return new ConnectorHandle() {
                    @Override
                    public void ping() {
                        real.ping();
                    }

                    @Override
                    public List<String> privilegeWarnings() {
                        try {
                            Thread.sleep(60_000);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return List.of();
                    }

                    @Override
                    public void close() {
                        interruptedAtClose.set(Thread.currentThread().isInterrupted());
                        real.close();
                        closed.countDown();
                    }
                };
            }
        };
        ConnectorRegistry registry = mock(ConnectorRegistry.class);
        when(registry.find(TYPE)).thenReturn(Optional.of(connector));
        DatasourceService service = new DatasourceService(null, registry, null, null,
                new HubProperties(DEFAULTS, null, null, null, 0, null), null, null);
        Map<String, String> config = Map.of("host", MYSQL.getHost(), "port", String.valueOf(MYSQL.getMappedPort(3306)),
                "username", "root");

        // 测试日志只输出 ERROR：临时把连接池的告警收进内存，不打到控制台
        Logger hikari = (Logger) LoggerFactory.getLogger("com.zaxxer.hikari");
        ListAppender<ILoggingEvent> captured = new ListAppender<>();
        captured.start();
        hikari.addAppender(captured);
        hikari.setLevel(Level.WARN);
        hikari.setAdditive(false);
        try {
            TestResult r = service.test(new TestRequest(null, TYPE, "test", config,
                    Map.of("password", MYSQL.getPassword()), null, null));
            assertTrue(r.ok(), r.toString());
            assertEquals(List.of(), r.warnings());
            // 关闭走完了，而且关闭时线程不再带着中断标志
            assertTrue(closed.await(15, TimeUnit.SECONDS), "临时句柄没有关闭");
            assertFalse(interruptedAtClose.get(), "关闭句柄时中断标志还在");
        } finally {
            hikari.detachAppender(captured);
            hikari.setLevel(null);
            hikari.setAdditive(true);
        }
        List<String> messages = captured.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
        assertFalse(messages.stream().anyMatch(m -> m.contains("Interrupted during closing")), messages.toString());
    }
}
