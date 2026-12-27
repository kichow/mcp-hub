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
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class NacosHttpTest {

    private static final String USER = "alice-admin";
    private static final String PASSWORD = "Pa55-word!";
    private static final String LOGIN = "/v1/auth/login";

    private HttpServer server;
    private final ExecutorService handlers = Executors.newVirtualThreadPerTaskExecutor();
    private final AtomicInteger logins = new AtomicInteger();
    private final List<String> requestLines = new CopyOnWriteArrayList<>();
    private final List<String> loginBodies = new CopyOnWriteArrayList<>();
    // 第几次登录返回 token-N；业务接口只认这里设定的令牌
    private volatile String acceptedToken = "token-1";
    private volatile long tokenTtl = 3600;
    // 令牌不对时返回的状态码
    private volatile int rejectStatus = 401;
    // 不为 null 时，被拒的请求要等到这么多个都到齐才返回，用来制造并发的 401
    private volatile CountDownLatch rejectTogether;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/nacos" + LOGIN, ex -> {
            requestLines.add(ex.getRequestMethod() + " " + ex.getRequestURI());
            loginBodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            int n = logins.incrementAndGet();
            respond(ex, 200, "{\"accessToken\":\"token-" + n + "\",\"tokenTtl\":" + tokenTtl
                    + ",\"globalAdmin\":true,\"username\":\"" + USER + "\"}");
        });
        server.createContext("/nacos/v1/cs/configs", ex -> {
            requestLines.add(ex.getRequestMethod() + " " + ex.getRequestURI());
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            // "*" 表示接受任何登录得到的令牌
            boolean ok = "*".equals(acceptedToken) ? auth != null && auth.startsWith("Bearer token-")
                    : ("Bearer " + acceptedToken).equals(auth);
            if (!ok) {
                CountDownLatch l = rejectTogether;
                if (l != null) {
                    l.countDown();
                    try {
                        l.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                }
                respond(ex, rejectStatus, "token invalid on 127.0.0.1");
                return;
            }
            respond(ex, 200, "ok");
        });
        server.createContext("/nacos/big", ex -> {
            // 5 MB 的配置，写到客户端断开为止
            ex.sendResponseHeaders(200, 0);
            byte[] chunk = "a=1234567890\n".repeat(1000).getBytes(StandardCharsets.UTF_8);
            try (OutputStream out = ex.getResponseBody()) {
                for (int written = 0; written < 5 * 1024 * 1024; written += chunk.length) {
                    out.write(chunk);
                }
            } catch (IOException ignored) {
                // 客户端读够 1 MB 后断开
            }
        });
        server.createContext("/nacos/slow", ex -> {
            ex.sendResponseHeaders(200, 0);
            try (OutputStream out = ex.getResponseBody()) {
                for (int i = 0; i < 50; i++) {
                    out.write('x');
                    out.flush();
                    Thread.sleep(200);
                }
            } catch (IOException | InterruptedException ignored) {
                // 客户端超时后断开
            }
        });
        server.createContext("/nacos/slow600", ex -> {
            try {
                Thread.sleep(600);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            respond(ex, 200, "ok");
        });
        server.createContext("/nacos/bad", ex -> respond(ex, 400,
                "{\"code\":20002,\"message\":\"parameter validate error\",\"data\":\"bad pageNo on 127.0.0.1:"
                        + server.getAddress().getPort() + " node 10.9.8.7\"}"));
        server.setExecutor(handlers);
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
        handlers.shutdownNow();
    }

    private static void respond(HttpExchange ex, int status, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(status, b.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(b);
        }
    }

    private URI base() {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/nacos");
    }

    private NacosHttp http(List<URI> bases, int timeoutSeconds) {
        return new NacosHttp(bases, USER, PASSWORD, LOGIN, timeoutSeconds);
    }

    private NacosHttp http() {
        return http(List.of(base()), 5);
    }

    @Test
    void reloginOnceOn401ThenSucceeds() {
        try (NacosHttp http = http()) {
            assertEquals("ok", http.text("/v1/cs/configs", Map.of("dataId", "a"), NacosHttp.CONFIG_LIMIT).body());
            // 服务端换了令牌（如重启或过期），旧令牌返回 401
            acceptedToken = "token-2";
            NacosHttp.Text t = http.text("/v1/cs/configs", Map.of("dataId", "a"), NacosHttp.CONFIG_LIMIT);
            assertEquals(200, t.status());
            assertEquals("ok", t.body());
            assertEquals(2, logins.get());
        }
    }

    @Test
    void secondFailureIsGenericError() {
        acceptedToken = "never";
        try (NacosHttp http = http()) {
            RuntimeException e = assertThrows(RuntimeException.class,
                    () -> http.text("/v1/cs/configs", Map.of("dataId", "a"), NacosHttp.CONFIG_LIMIT));
            assertFalse(e instanceof ToolUserException, e.toString());
            String msg = String.valueOf(e.getMessage());
            assertFalse(msg.contains("127.0.0.1"), msg);
            assertFalse(msg.contains(String.valueOf(server.getAddress().getPort())), msg);
            assertFalse(msg.contains(USER), msg);
            assertFalse(msg.contains(PASSWORD), msg);
            // 首次登录一次，401 后重新登录一次，之后不再重试
            assertEquals(2, logins.get());
        }
    }

    @Test
    void failoverToNextAddress() throws IOException {
        int closed;
        try (ServerSocket s = new ServerSocket(0)) {
            closed = s.getLocalPort();
        }
        URI down = URI.create("http://127.0.0.1:" + closed + "/nacos");
        try (NacosHttp http = http(List.of(down, base()), 5)) {
            assertEquals("ok", http.text("/v1/cs/configs", Map.of("dataId", "a"), NacosHttp.CONFIG_LIMIT).body());
        }
    }

    @Test
    void allAddressesDownIsGenericError() throws IOException {
        int closed;
        try (ServerSocket s = new ServerSocket(0)) {
            closed = s.getLocalPort();
        }
        URI down = URI.create("http://127.0.0.1:" + closed + "/nacos");
        try (NacosHttp http = http(List.of(down), 5)) {
            RuntimeException e = assertThrows(RuntimeException.class,
                    () -> http.text("/v1/cs/configs", Map.of(), NacosHttp.CONFIG_LIMIT));
            assertFalse(e instanceof ToolUserException, e.toString());
            assertFalse(String.valueOf(e.getMessage()).contains("127.0.0.1"), e.getMessage());
        }
    }

    @Test
    void stopsReadingAtOneMegabyte() {
        try (NacosHttp http = http()) {
            long before = System.nanoTime();
            NacosHttp.Text t = http.text("/big", Map.of(), NacosHttp.CONFIG_LIMIT);
            assertTrue(t.truncated());
            int bytes = t.body().getBytes(StandardCharsets.UTF_8).length;
            assertTrue(bytes <= NacosHttp.CONFIG_LIMIT, String.valueOf(bytes));
            assertTrue(bytes > NacosHttp.CONFIG_LIMIT - 16, String.valueOf(bytes));
            assertTrue(System.nanoTime() - before < 5_000_000_000L);
        }
    }

    @Test
    void truncationKeepsWholeCharacters() {
        // 截断点落在多字节字符中间时丢掉不完整的字符，不出现替换符
        server.createContext("/nacos/cjk", ex -> respond(ex, 200, "中".repeat(400_000)));
        try (NacosHttp http = http()) {
            NacosHttp.Text t = http.text("/cjk", Map.of(), NacosHttp.CONFIG_LIMIT);
            assertTrue(t.truncated());
            assertFalse(t.body().contains("�"));
            assertEquals(NacosHttp.CONFIG_LIMIT / 3, t.body().length());
        }
    }

    @Test
    void tokenCachedUntilNearExpiry() {
        try (NacosHttp http = http()) {
            http.text("/v1/cs/configs", Map.of(), NacosHttp.CONFIG_LIMIT);
            http.text("/v1/cs/configs", Map.of(), NacosHttp.CONFIG_LIMIT);
            assertEquals(1, logins.get());
        }
    }

    @Test
    void tokenWithinOneMinuteOfExpiryIsNotReused() {
        // 有效期只有 60 秒的令牌已在过期前 1 分钟以内，每次请求前都重新登录
        tokenTtl = 60;
        acceptedToken = "*";
        try (NacosHttp http = http()) {
            http.text("/v1/cs/configs", Map.of(), NacosHttp.CONFIG_LIMIT);
            http.text("/v1/cs/configs", Map.of(), NacosHttp.CONFIG_LIMIT);
            assertEquals(2, logins.get());
        }
    }

    @Test
    void credentialsNeverInUrl() {
        try (NacosHttp http = http()) {
            http.text("/v1/cs/configs", Map.of("dataId", "a&group=x"), NacosHttp.CONFIG_LIMIT);
        }
        assertFalse(requestLines.isEmpty());
        for (String line : requestLines) {
            assertFalse(line.contains("token-"), line);
            assertFalse(line.contains("Pa55"), line);
            assertFalse(line.contains(USER), line);
        }
        // 查询参数里的 & 被编码，不能拼出额外参数
        assertTrue(requestLines.stream().anyMatch(l -> l.contains("dataId=a%26group%3Dx")), requestLines.toString());
        assertTrue(requestLines.getFirst().startsWith("POST "), requestLines.getFirst());
        assertTrue(loginBodies.getFirst().contains("password=Pa55-word%21"), loginBodies.getFirst());
    }

    @Test
    void slowBodyTimesOut() {
        try (NacosHttp http = http(List.of(base()), 1)) {
            long before = System.nanoTime();
            ToolUserException e = assertThrows(ToolUserException.class,
                    () -> http.text("/slow", Map.of(), NacosHttp.CONFIG_LIMIT));
            assertTrue(e.getMessage().contains("超时"), e.getMessage());
            assertTrue(System.nanoTime() - before < 4_000_000_000L);
        }
    }

    @Test
    void businessErrorScrubsAddress() {
        try (NacosHttp http = http()) {
            ToolUserException e = assertThrows(ToolUserException.class,
                    () -> http.json("/bad", Map.of(), java.util.Set.of()));
            assertTrue(e.getMessage().contains("bad pageNo"), e.getMessage());
            assertFalse(e.getMessage().contains("127.0.0.1"), e.getMessage());
            assertFalse(e.getMessage().contains("10.9.8.7"), e.getMessage());
            assertFalse(e.getMessage().contains(String.valueOf(server.getAddress().getPort())), e.getMessage());
        }
    }

    @Test
    void scrubRemovesAddressButKeepsOtherNumbers() {
        try (NacosHttp http = new NacosHttp(List.of(URI.create("http://nacos-a.internal:80/nacos")), USER, PASSWORD,
                LOGIN, 5)) {
            String out = http.scrub("count 1800 on NACOS-A.internal port 80, peer 10.1.2.3:8848, user " + USER);
            assertEquals("count 1800 on *** port ***, peer ***, user ***", out);
        }
    }

    @Test
    void noAccountMeansNoLogin() {
        acceptedToken = "never";
        try (NacosHttp http = new NacosHttp(List.of(base()), null, null, LOGIN, 5)) {
            RuntimeException e = assertThrows(RuntimeException.class,
                    () -> http.text("/v1/cs/configs", Map.of(), NacosHttp.CONFIG_LIMIT));
            assertFalse(e instanceof ToolUserException, e.toString());
            assertEquals(0, logins.get());
        }
    }

    @Test
    void reloginOnceOn403ThenSucceeds() {
        rejectStatus = 403;
        try (NacosHttp http = http()) {
            http.text("/v1/cs/configs", Map.of(), NacosHttp.CONFIG_LIMIT);
            acceptedToken = "token-2";
            assertEquals("ok", http.text("/v1/cs/configs", Map.of(), NacosHttp.CONFIG_LIMIT).body());
            assertEquals(2, logins.get());
            // B14：新令牌仍被拒，重登一次后还是 403，视为无权限，返回使用者错误
            acceptedToken = "never";
            ToolUserException e = assertThrows(ToolUserException.class,
                    () -> http.text("/v1/cs/configs", Map.of(), NacosHttp.CONFIG_LIMIT));
            assertEquals("账号无权访问该命名空间或资源", e.getMessage());
            assertEquals(3, logins.get());
        }
    }

    @Test
    void b14ForbiddenIsRememberedUntilTheTokenChanges() {
        rejectStatus = 403;
        acceptedToken = "never";
        try (NacosHttp http = http()) {
            // 首次登录得到 token-1 被拒，重登得到 token-2 仍被拒：无权限
            assertThrows(ToolUserException.class, () -> http.text("/v1/cs/configs", Map.of(), NacosHttp.CONFIG_LIMIT));
            assertEquals(2, logins.get());
            // 同一令牌再被 403 不再重登，直接返回无权限
            for (int i = 0; i < 3; i++) {
                ToolUserException e = assertThrows(ToolUserException.class,
                        () -> http.text("/v1/cs/configs", Map.of(), NacosHttp.CONFIG_LIMIT));
                assertEquals("账号无权访问该命名空间或资源", e.getMessage());
            }
            assertEquals(2, logins.get());
            // 令牌失效（401）后重新登录，换了令牌就重新判断
            rejectStatus = 401;
            acceptedToken = "token-3";
            assertEquals("ok", http.text("/v1/cs/configs", Map.of(), NacosHttp.CONFIG_LIMIT).body());
            assertEquals(3, logins.get());
            rejectStatus = 403;
            acceptedToken = "never";
            assertThrows(ToolUserException.class, () -> http.text("/v1/cs/configs", Map.of(), NacosHttp.CONFIG_LIMIT));
            assertEquals(4, logins.get());
        }
    }

    @Test
    void concurrent401LeadsToSingleRelogin() throws Exception {
        try (NacosHttp http = http()) {
            http.text("/v1/cs/configs", Map.of(), NacosHttp.CONFIG_LIMIT);
            assertEquals(1, logins.get());
            // 两个请求都带着旧令牌拿到 401，只应有一个去重新登录，另一个用它换来的新令牌
            acceptedToken = "token-2";
            rejectTogether = new CountDownLatch(2);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                var a = pool.submit(() -> http.text("/v1/cs/configs", Map.of(), NacosHttp.CONFIG_LIMIT).body());
                var b = pool.submit(() -> http.text("/v1/cs/configs", Map.of(), NacosHttp.CONFIG_LIMIT).body());
                assertEquals("ok", a.get(10, TimeUnit.SECONDS));
                assertEquals("ok", b.get(10, TimeUnit.SECONDS));
            } finally {
                pool.shutdownNow();
            }
            assertEquals(2, logins.get());
        }
    }

    @Test
    void hungPreferredNodeFailsOverAndIsSkippedNextTime() throws Exception {
        // 接受连接但从不回应的节点
        try (ServerSocket hung = new ServerSocket(0)) {
            List<java.net.Socket> held = new CopyOnWriteArrayList<>();
            Thread acceptor = new Thread(() -> {
                try {
                    while (true) {
                        held.add(hung.accept());
                    }
                } catch (IOException ignored) {
                    // 测试结束关闭监听
                }
            });
            acceptor.setDaemon(true);
            acceptor.start();
            URI dead = URI.create("http://127.0.0.1:" + hung.getLocalPort() + "/nacos");
            try (NacosHttp http = new NacosHttp(List.of(dead, base()), null, null, LOGIN, 2)) {
                acceptedToken = "*";
                long before = System.nanoTime();
                server.createContext("/nacos/open", ex -> respond(ex, 200, "ok"));
                assertEquals("ok", http.text("/open", Map.of(), NacosHttp.CONFIG_LIMIT).body());
                assertTrue(System.nanoTime() - before < 2_500_000_000L);
                // 下一次直接从可用的节点开始
                long again = System.nanoTime();
                assertEquals("ok", http.text("/open", Map.of(), NacosHttp.CONFIG_LIMIT).body());
                assertTrue(System.nanoTime() - again < 500_000_000L);
            } finally {
                for (java.net.Socket so : held) {
                    so.close();
                }
            }
        }
    }

    @Test
    void retryDoesNotWaitForAnUnauthorizedResponseBody() {
        var release = new CountDownLatch(1);
        server.createContext("/nacos/slow-auth", ex -> {
            if ("Bearer token-2".equals(ex.getRequestHeaders().getFirst("Authorization"))) {
                respond(ex, 200, "ok");
                return;
            }
            ex.sendResponseHeaders(401, 0);
            try (var body = ex.getResponseBody()) {
                body.write('x');
                body.flush();
                release.await(4, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        try (NacosHttp http = http(List.of(base()), 2)) {
            assertEquals("ok", http.text("/slow-auth", Map.of(), 100).body());
            assertEquals(2, logins.get());
        } finally {
            release.countDown();
        }
    }

    @Test
    void loginWaitUsesRemainingToolDeadline() throws Exception {
        var waitingStarted = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        server.createContext("/nacos/held-login", ex -> {
            logins.incrementAndGet();
            started.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            respond(ex, 200, "{\"accessToken\":\"token-1\"}");
        });
        try (var http = new NacosHttp(List.of(base()), USER, PASSWORD, "/held-login", 2);
             var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            // 较早的调用先消耗一部分预算，再等待另一个调用已经开始的登录。
            var waiting = pool.submit(() -> http.within(() -> {
                waitingStarted.countDown();
                try {
                    assertTrue(started.await(3, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
                return assertThrows(ToolUserException.class, () -> http.text("/v1/cs/configs", Map.of(), 100));
            }));
            assertTrue(waitingStarted.await(3, TimeUnit.SECONDS));
            Thread.sleep(1000);
            var leader = pool.submit(() -> http.text("/v1/cs/configs", Map.of(), 100));
            try {
                assertTrue(waiting.get(4, TimeUnit.SECONDS).getMessage().contains("超时"));
            } finally {
                release.countDown();
            }
            // 排队超时不应打断正在登录的调用，也不应再发起登录。
            assertEquals("ok", leader.get(3, TimeUnit.SECONDS).body());
            assertEquals(1, logins.get());
        }
    }

    @Test
    void deadlineCoversWholeToolCall() {
        try (NacosHttp http = http(List.of(base()), 1)) {
            // 单个请求 0.6 秒不超时；同一次工具调用里的第二个请求超出总时限
            assertEquals("ok", http.text("/slow600", Map.of(), NacosHttp.CONFIG_LIMIT).body());
            ToolUserException e = assertThrows(ToolUserException.class, () -> http.within(() -> {
                http.text("/slow600", Map.of(), NacosHttp.CONFIG_LIMIT);
                return http.text("/slow600", Map.of(), NacosHttp.CONFIG_LIMIT);
            }));
            assertTrue(e.getMessage().contains("超时"), e.getMessage());
        }
    }

    @Test
    void scrubIpv6AndHostOnlyAsWholeToken() {
        try (NacosHttp http = new NacosHttp(List.of(URI.create("http://nacos:8848/nacos")), null, null, LOGIN, 5)) {
            assertEquals("node *** and *** down; *** at [***]:***, nacos-server ok, nacos.core.auth on",
                    http.scrub("node fe80:0:0:0:0:0:0:1 and 2001:db8::5 down; nacos at [::1]:8848, nacos-server ok, "
                            + "nacos.core.auth on"));
            // 时间不是 IPv6
            assertEquals("at 12:30:45", http.scrub("at 12:30:45"));
        }
    }

    @Test
    void tokenToStringHidesValue() {
        assertFalse(new NacosHttp.Token("secret-token-value", 0).toString().contains("secret-token-value"));
    }

    @Test
    void scrubHostAtSentenceEnd() {
        try (NacosHttp http = new NacosHttp(List.of(URI.create("http://nacos.internal:8848/nacos")), null, null,
                LOGIN, 5)) {
            // 句末的点不算主机名的一部分；后面跟着名字的点仍然是更长的主机名
            assertEquals("cannot reach ***.", http.scrub("cannot reach nacos.internal."));
            assertEquals("see *** and nacos.internal.cn", http.scrub("see nacos.internal and nacos.internal.cn"));
        }
    }

    @Test
    void hugeColonBodyDescribedWithoutStackOverflow() {
        try (NacosHttp http = new NacosHttp(List.of(base()), null, null, LOGIN, 5)) {
            String body = "a:".repeat(8 * 1024);
            String d = org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> http.describe(body));
            assertTrue(d.startsWith("a:a:"), d);
            assertTrue(d.length() <= 301, String.valueOf(d.length()));
        }
    }
}
