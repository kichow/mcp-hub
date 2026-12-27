package com.mcphub.server.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.mcphub.core.Connector;
import com.mcphub.core.ConnectorHandle;
import com.mcphub.core.DatasourceDef;
import com.mcphub.core.FieldSpec;
import com.mcphub.core.FieldType;
import com.mcphub.core.GuardDefaults;
import com.mcphub.core.GuardPolicy;
import com.mcphub.server.HubProperties;
import com.mcphub.server.admin.DatasourceService.TestRequest;
import com.mcphub.server.admin.DatasourceService.TestResult;
import com.mcphub.server.runtime.ConnectorRegistry;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/**
 * 测试连接的服务层行为：账号权限检查失败或超时，不能把已经成功的连接变成失败。
 */
class DatasourceServiceTestConnectionTest {

    private static final String TYPE = "probe";
    private static final GuardDefaults DEFAULTS = new GuardDefaults(200, 1000, 10, 5, 100000L, 1000, 2000, 256 * 1024,
            List.of(), 8L * 1024 * 1024, null);

    private final CountDownLatch closed = new CountDownLatch(1);

    private TestResult test(Supplier<List<String>> check) {
        Connector connector = new Connector() {
            @Override
            public String type() {
                return TYPE;
            }

            @Override
            public String displayName() {
                return "探测";
            }

            @Override
            public String toolGroup() {
                return "sql";
            }

            @Override
            public List<FieldSpec> configFields() {
                return List.of(new FieldSpec("url", "地址", FieldType.STRING, true, false, null, null, null, true, false));
            }

            @Override
            public ConnectorHandle open(DatasourceDef def, GuardPolicy policy) {
                return new ConnectorHandle() {
                    @Override
                    public void ping() {
                    }

                    @Override
                    public List<String> privilegeWarnings() {
                        return check.get();
                    }

                    @Override
                    public void close() {
                        closed.countDown();
                    }
                };
            }
        };
        ConnectorRegistry registry = mock(ConnectorRegistry.class);
        when(registry.find(TYPE)).thenReturn(Optional.of(connector));
        HubProperties props = new HubProperties(DEFAULTS, null, null, null, 0, null);
        DatasourceService service = new DatasourceService(null, registry, null, null, props, null, null);
        return service.test(new TestRequest(null, TYPE, "test", Map.of("url", "x"), Map.of(), null, null));
    }

    @Test
    void warningsReturnedWhenCheckSucceeds() {
        TestResult r = test(() -> List.of("账号有写权限（INSERT），建议改用只读账号"));
        assertTrue(r.ok(), r.toString());
        assertEquals(List.of("账号有写权限（INSERT），建议改用只读账号"), r.warnings());
    }

    @Test
    void failingCheckKeepsSuccessfulConnection() throws Exception {
        // 连接器违反约定、检查时抛异常，连接结果仍是成功
        TestResult r = test(() -> {
            throw new IllegalStateException("boom");
        });
        assertTrue(r.ok(), r.toString());
        assertEquals("连接成功", r.message());
        assertEquals(List.of(), r.warnings());
        assertTrue(closed.await(5, TimeUnit.SECONDS));
    }

    @Test
    void hangingCheckKeepsSuccessfulConnection() throws Exception {
        // 检查卡住时按检查自己的时限放弃，不算连接超时；被放弃的检查线程收到中断，临时句柄照常关闭
        long start = System.nanoTime();
        TestResult r = test(() -> {
            try {
                Thread.sleep(60_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return List.of("不应出现");
        });
        long tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue(r.ok(), r.toString());
        assertEquals("连接成功", r.message());
        assertEquals(List.of(), r.warnings());
        // 耗时只算连接本身，不含检查
        assertTrue(r.elapsedMs() < 2000, r.toString());
        // 检查的时限短于连接的总超时
        assertTrue(tookMs < 9000, "took " + tookMs + "ms");
        assertTrue(closed.await(5, TimeUnit.SECONDS));
    }
}
