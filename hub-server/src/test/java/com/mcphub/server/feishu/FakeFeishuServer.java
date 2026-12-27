package com.mcphub.server.feishu;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

/**
 * 假的飞书开放平台，只实现换令牌和取用户信息两个接口，供单元测试和集成测试复用。
 * 授权码只能用一次，第二次返回 20003；访问令牌每次换取都不同，取用户信息时据此找回用户。
 */
public final class FakeFeishuServer implements AutoCloseable {

    // 换令牌时应收到的密钥，供断言；与客户端配置一致即可
    private final HttpServer server;
    private final java.util.concurrent.ExecutorService executor = Executors.newCachedThreadPool();
    // 授权码到固定的原始响应（状态码, 响应体）
    private final Map<String, Object[]> raw = new ConcurrentHashMap<>();
    // 授权码到用户
    private final Map<String, FeishuUser> users = new ConcurrentHashMap<>();
    // 授权码到固定失败码
    private final Map<String, Integer> failures = new ConcurrentHashMap<>();
    // 已用过的授权码
    private final Map<String, Boolean> used = new ConcurrentHashMap<>();
    // 访问令牌到用户
    private final Map<String, FeishuUser> tokens = new ConcurrentHashMap<>();
    private final List<String> bodies = new CopyOnWriteArrayList<>();
    private final List<String> authHeaders = new CopyOnWriteArrayList<>();
    private volatile Duration delay = Duration.ZERO;
    private volatile int tokenHttpStatus = 200;
    private int seq;

    public FakeFeishuServer() {
        try {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        server.setExecutor(executor);
        server.createContext("/open-apis/authen/v2/oauth/token", this::token);
        server.createContext("/open-apis/authen/v1/user_info", this::userInfo);
        server.start();
    }

    /** @return 服务地址，不带末尾斜杠 */
    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** 注册一个能换到该用户的授权码，只能用一次。 */
    public void user(String code, FeishuUser user) {
        users.put(code, user);
    }

    /** 让该授权码换令牌时返回指定的飞书错误码（HTTP 400）。 */
    public void failToken(String code, int feishuCode) {
        failures.put(code, feishuCode);
    }

    /** 让该授权码换令牌时返回指定的 HTTP 状态和原始响应体。 */
    public void rawToken(String code, int status, String body) {
        raw.put(code, new Object[] {status, body});
    }

    /** 让换令牌接口返回指定的 HTTP 状态（0 之外），用于模拟 5xx。 */
    public void tokenHttpStatus(int status) {
        this.tokenHttpStatus = status;
    }

    /** 让两个接口都延迟这么久再响应。 */
    public void delay(Duration d) {
        this.delay = d;
    }

    /** @return 收到的换令牌请求体原文，按到达顺序 */
    public List<String> requestBodies() {
        return List.copyOf(bodies);
    }

    /** @return 取用户信息请求的 Authorization 头 */
    public List<String> authorizationHeaders() {
        return List.copyOf(authHeaders);
    }

    private void token(HttpExchange ex) throws IOException {
        String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        bodies.add(body);
        pause();
        if (tokenHttpStatus != 200) {
            reply(ex, tokenHttpStatus, "{\"code\":99991,\"error_description\":\"fail\"}");
            return;
        }
        String code = extract(body, "code");
        Object[] r = raw.get(code);
        if (r != null) {
            reply(ex, (Integer) r[0], (String) r[1]);
            return;
        }
        Integer fail = failures.get(code);
        if (fail != null) {
            reply(ex, 400, "{\"code\":" + fail + ",\"error\":\"x\",\"error_description\":\"secret-body-text\"}");
            return;
        }
        FeishuUser u = users.get(code);
        if (u == null || used.putIfAbsent(code, true) != null) {
            reply(ex, 400, "{\"code\":20003,\"error\":\"invalid_grant\"}");
            return;
        }
        String at;
        synchronized (this) {
            at = "u-fake-access-token-" + (++seq);
        }
        tokens.put(at, u);
        reply(ex, 200, "{\"code\":0,\"access_token\":\"" + at + "\",\"token_type\":\"Bearer\",\"expires_in\":7200}");
    }

    private void userInfo(HttpExchange ex) throws IOException {
        pause();
        String auth = ex.getRequestHeaders().getFirst("Authorization");
        authHeaders.add(auth == null ? "" : auth);
        FeishuUser u = auth == null ? null : tokens.get(auth.replace("Bearer ", ""));
        if (u == null) {
            reply(ex, 401, "{\"code\":99991663,\"msg\":\"invalid token\"}");
            return;
        }
        String json = "{\"code\":0,\"data\":{\"union_id\":" + quote(u.unionId()) + ",\"name\":" + quote(u.name())
                + ",\"avatar_url\":" + quote(u.avatarUrl()) + "}}";
        reply(ex, 200, json);
    }

    private void pause() {
        if (!delay.isZero()) {
            try {
                Thread.sleep(delay);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static String quote(String s) {
        return s == null ? "null" : "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    // 从扁平 JSON 里取字符串字段，够测试用
    private static String extract(String json, String field) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"" + field + "\"\\s*:\\s*\"([^\"]*)\"").matcher(json);
        return m.find() ? m.group(1) : "";
    }

    private static void reply(HttpExchange ex, int status, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        try {
            ex.sendResponseHeaders(status, b.length);
            ex.getResponseBody().write(b);
        } catch (IOException ignored) {
            // 客户端超时已断开
        } finally {
            ex.close();
        }
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }
}
