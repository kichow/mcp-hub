package com.mcphub.nacos;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.core.ToolUserException;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 多地址下服务端异常的处理（B5、B9）和 JSON 响应读完再关闭以复用连接（B13）。
 */
class NacosFailoverTest {

    private static final String LOGIN = "/v1/auth/login";

    // 出故障的节点：返回的状态码和内容可调
    private HttpServer bad;
    // 正常的节点
    private HttpServer good;
    private volatile int badStatus = 503;
    private volatile String badContentType = "text/plain";
    private volatile String badBody = "Service Unavailable";
    private final AtomicInteger badHits = new AtomicInteger();
    private final AtomicInteger goodLogins = new AtomicInteger();
    // 正常节点上每个请求的客户端端口，端口不同说明新建了连接
    private final Set<Integer> goodClientPorts = ConcurrentHashMap.newKeySet();

    @BeforeEach
    void start() throws IOException {
        bad = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        bad.createContext("/nacos", ex -> {
            badHits.incrementAndGet();
            respond(ex, badStatus, badContentType, badBody);
        });
        bad.start();
        good = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        good.createContext("/nacos" + LOGIN, ex -> {
            goodLogins.incrementAndGet();
            ex.getRequestBody().readAllBytes();
            respond(ex, 200, "application/json", "{\"accessToken\":\"t\",\"tokenTtl\":3600}");
        });
        good.createContext("/nacos/v1/cs/configs", ex -> {
            goodClientPorts.add(ex.getRemoteAddress().getPort());
            if (ex.getRequestURI().getQuery() != null && ex.getRequestURI().getQuery().contains("pageNo")) {
                // 列表接口：分块传输，JSON 发完稍后才发结尾的换行和结束块（Nacos 也是分块传输），
                // 客户端要读到结尾才能复用连接
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.sendResponseHeaders(200, 0);
                try (OutputStream out = ex.getResponseBody()) {
                    out.write(("{\"totalCount\":1,\"pageItems\":[{\"dataId\":\"a\",\"group\":\"DEFAULT_GROUP\","
                            + "\"content\":\"" + "x".repeat(20_000) + "\"}]}").getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    Thread.sleep(50);
                    out.write('\n');
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            } else {
                respond(ex, 200, "text/plain;charset=UTF-8", "k=v");
            }
        });
        good.start();
    }

    @AfterEach
    void stop() {
        bad.stop(0);
        good.stop(0);
    }

    private static void respond(HttpExchange ex, int status, String type, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", type);
        ex.sendResponseHeaders(status, b.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(b);
        }
    }

    private static URI base(HttpServer s) {
        return URI.create("http://127.0.0.1:" + s.getAddress().getPort() + "/nacos");
    }

    private NacosHttp http(List<URI> bases, String user) {
        return new NacosHttp(bases, user, user == null ? null : "pw", LOGIN, 5);
    }

    @Test
    void b5GatewayErrorsFailOverAndDoNotBecomePreferred() {
        for (int status : List.of(502, 503, 504)) {
            badStatus = status;
            badHits.set(0);
            try (NacosHttp http = http(List.of(base(bad), base(good)), null)) {
                assertEquals("k=v", http.text("/v1/cs/configs", Map.of("dataId", "a"), NacosHttp.CONFIG_LIMIT).body());
                assertEquals("k=v", http.text("/v1/cs/configs", Map.of("dataId", "a"), NacosHttp.CONFIG_LIMIT).body());
                // 第二次直接从正常的地址开始
                assertEquals(1, badHits.get(), "HTTP " + status);
            }
        }
    }

    @Test
    void slowGatewayErrorBodyDoesNotUseUpTheRetryBudget() {
        var release = new java.util.concurrent.CountDownLatch(1);
        bad.createContext("/nacos/v1/cs/configs", ex -> {
            ex.sendResponseHeaders(503, 0);
            try (var body = ex.getResponseBody()) {
                body.write('x');
                body.flush();
                release.await(4, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        try (var http = new NacosHttp(List.of(base(bad), base(good)), null, null, LOGIN, 2)) {
            assertEquals("k=v", http.text("/v1/cs/configs", Map.of(), NacosHttp.CONFIG_LIMIT).body());
        } finally {
            release.countDown();
        }
    }

    @Test
    void b5Other5xxOnQueriesIsNotFailover() {
        // 500 是 Nacos 自己处理请求出错，换地址也一样，照常交给调用方
        badStatus = 500;
        try (NacosHttp http = http(List.of(base(bad), base(good)), null)) {
            assertEquals(500, http.text("/v1/cs/configs", Map.of("dataId", "a"), NacosHttp.CONFIG_LIMIT).status());
        }
    }

    @Test
    void b5LoginServerErrorFailsOver() {
        badStatus = 500;
        try (NacosHttp http = http(List.of(base(bad), base(good)), "reader")) {
            assertEquals("k=v", http.text("/v1/cs/configs", Map.of("dataId", "a"), NacosHttp.CONFIG_LIMIT).body());
            assertEquals(1, goodLogins.get());
        }
    }

    @Test
    void b5AllAddressesUnavailableIsGenericError() {
        try (NacosHttp http = http(List.of(base(bad), base(bad)), "reader")) {
            // 登录请求全部 5xx：不再提示检查账号密码
            RuntimeException e = assertThrows(RuntimeException.class,
                    () -> http.text("/v1/cs/configs", Map.of(), NacosHttp.CONFIG_LIMIT));
            assertFalse(e instanceof ToolUserException, e.toString());
            assertTrue(e.getMessage().contains("Nacos 服务暂不可用"), e.getMessage());
            assertFalse(e.getMessage().contains("账号") || e.getMessage().contains("密码"), e.getMessage());
        }
        try (NacosHttp http = http(List.of(base(bad), base(bad)), null)) {
            RuntimeException e = assertThrows(RuntimeException.class,
                    () -> http.json("/v1/cs/configs", Map.of(), Set.of()));
            assertFalse(e instanceof ToolUserException, e.toString());
            assertTrue(e.getMessage().contains("Nacos 服务暂不可用"), e.getMessage());
            assertFalse(e.getMessage().contains("127.0.0.1"), e.getMessage());
        }
    }

    @Test
    void b9HtmlPageFromGatewayIsTreatedAsServerError() {
        badStatus = 200;
        badContentType = "text/html;charset=UTF-8";
        badBody = "<html><body>维护中</body></html>";
        NacosV2Api api = new NacosV2Api(http(List.of(base(bad), base(good)), null), "");
        // 网关返回的网页不当作配置内容，换到下一个地址
        assertEquals("k=v", api.getConfig("a", "DEFAULT_GROUP").orElseThrow().content());
        NacosV2Api onlyBad = new NacosV2Api(http(List.of(base(bad)), null), "");
        RuntimeException e = assertThrows(RuntimeException.class, () -> onlyBad.getConfig("a", "DEFAULT_GROUP"));
        assertFalse(e instanceof ToolUserException, e.toString());
        assertTrue(e.getMessage().contains("Nacos 服务暂不可用"), e.getMessage());
        assertFalse(e.getMessage().contains("维护中"), e.getMessage());
    }

    @Test
    void b13JsonResponsesReuseTheConnection() {
        try (NacosHttp http = http(List.of(base(good)), null)) {
            for (int i = 0; i < 5; i++) {
                var root = http.json("/v1/cs/configs", Map.of("pageNo", "1"), Set.of("content"));
                assertEquals(1, root.path("totalCount").asInt());
            }
        }
        assertEquals(1, goodClientPorts.size(), goodClientPorts.toString());
    }
}
