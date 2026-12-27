package com.mcphub.server.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.mcphub.core.DatasourceDef;
import com.mcphub.core.Env;
import com.mcphub.core.GuardOverrides;
import com.mcphub.server.store.AdminRepository;
import com.mcphub.server.store.DatasourceRepository;
import com.mcphub.server.support.MySqlTestBase;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 管理接口集成测试基类：真实端口 + RestClient，每个用例自建一个管理员并登录，结束后删除。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "hub.master-key=" + MySqlTestBase.TEST_MASTER_KEY,
        "spring.ai.mcp.server.enabled=false",
        "spring.main.banner-mode=off"
})
abstract class AdminApiTestBase extends MySqlTestBase {

    static final String PASSWORD = "Admin-pw-1!";
    // 带乐观锁版本的接口：数据源修改
    private static final Pattern VERSIONED = Pattern.compile("^/datasources/\\d+$");

    /** 一次响应。 */
    record Resp(int status, HttpHeaders headers, String body) {

        JsonNode json(JsonMapper mapper) {
            return mapper.readTree(body);
        }
    }

    @LocalServerPort
    int port;

    @Autowired
    JsonMapper mapper;

    @Autowired
    AdminRepository admins;

    @Autowired
    DatasourceRepository datasources;

    final List<String> createdAdmins = new ArrayList<>();
    String adminName;
    String adminCookie;

    @BeforeEach
    void loginAdmin() {
        adminName = newAdmin(PASSWORD);
        adminCookie = loginCookie(adminName, PASSWORD);
    }

    @AfterEach
    void removeAdmins() {
        for (String name : createdAdmins) {
            jdbc.sql("DELETE FROM hub_admin WHERE username = ?").param(name).update();
        }
        createdAdmins.clear();
    }

    String newAdmin(String password) {
        String name = "adm-" + UUID.randomUUID().toString().substring(0, 12);
        admins.insert(name, new BCryptPasswordEncoder().encode(password));
        createdAdmins.add(name);
        return name;
    }

    /** 账号主键。 */
    long adminId(String username) {
        return admins.findByUsername(username).orElseThrow().id();
    }

    /** 新建一个成员角色的账号，返回登录名。 */
    String newMember() {
        String name = newAdmin(PASSWORD);
        jdbc.sql("UPDATE hub_admin SET role = 'MEMBER' WHERE username = ?").param(name).update();
        return name;
    }

    String loginCookie(String username, String password) {
        Resp r = http(HttpMethod.POST, "/admin/api/login", null, Map.of("username", username, "password", password));
        assertEquals(200, r.status(), r.body());
        return cookiePair(r.headers().getFirst(HttpHeaders.SET_COOKIE));
    }

    /** 从 Set-Cookie 取 name=value 部分。 */
    static String cookiePair(String setCookie) {
        return setCookie.substring(0, setCookie.indexOf(';'));
    }

    /** 默认带上防跨站请求头的请求。 */
    Resp http(HttpMethod method, String path, String cookie, Object body, String... extraHeaders) {
        String[] headers = new String[extraHeaders.length + 2];
        headers[0] = AdminAuthFilter.CSRF_HEADER;
        headers[1] = "1";
        System.arraycopy(extraHeaders, 0, headers, 2, extraHeaders.length);
        return raw(method, path, cookie, body, headers);
    }

    /** 不自动补任何请求头的原始请求。 */
    Resp raw(HttpMethod method, String path, String cookie, Object body, String... extraHeaders) {
        // 共用一个 HTTP/1.1 客户端并设读超时：每次新建客户端会泄漏选择器线程和连接，偶发卡住时也不会无限等待
        var spec = RestClient.builder().baseUrl("http://localhost:" + port).requestFactory(REQUEST_FACTORY).build()
                .method(method).uri(path);
        if (cookie != null) {
            spec = spec.header(HttpHeaders.COOKIE, cookie);
        }
        for (int i = 0; i < extraHeaders.length; i += 2) {
            spec = spec.header(extraHeaders[i], extraHeaders[i + 1]);
        }
        if (body != null) {
            spec = spec.contentType(MediaType.APPLICATION_JSON).body(body instanceof String s ? s : mapper.writeValueAsString(body));
        }
        return spec.exchange((req, res) -> new Resp(res.getStatusCode().value(), res.getHeaders(),
                new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8)));
    }

    // 共用的客户端：每次请求新建客户端太慢，并发测试压不出真正的并发
    private static final java.net.http.HttpClient SHARED = java.net.http.HttpClient.newBuilder()
            .version(java.net.http.HttpClient.Version.HTTP_1_1).build();
    private static final org.springframework.http.client.JdkClientHttpRequestFactory REQUEST_FACTORY = readTimeout(
            new org.springframework.http.client.JdkClientHttpRequestFactory(SHARED));

    private static org.springframework.http.client.JdkClientHttpRequestFactory readTimeout(
            org.springframework.http.client.JdkClientHttpRequestFactory f) {
        f.setReadTimeout(java.time.Duration.ofSeconds(60));
        return f;
    }

    /**
     * 用共用的 JDK HttpClient 登录，只返回状态码，供并发测试使用。
     */
    int fastLogin(String username, String password, String forwardedFor) throws Exception {
        String body = mapper.writeValueAsString(Map.of("username", username, "password", password));
        var req = java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://localhost:" + port + "/admin/api/login"))
                .header("Content-Type", "application/json").header(AdminAuthFilter.CSRF_HEADER, "1")
                .header("X-Forwarded-For", forwardedFor)
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(body)).build();
        return SHARED.send(req, java.net.http.HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    /** 已登录的请求。 */
    Resp api(HttpMethod method, String path, Object body, String... extraHeaders) {
        return http(method, "/admin/api" + path, adminCookie, body, extraHeaders);
    }

    Resp get(String path) {
        return api(HttpMethod.GET, path, null);
    }

    Resp post(String path, Object body) {
        return api(HttpMethod.POST, path, body);
    }

    /**
     * PUT；修改数据源和整体替换授权时，请求体没带 version 就先 GET 当前版本补上（C3 之前写的用例沿用这个方便写法）。
     */
    Resp put(String path, Object body) {
        if (body instanceof Map<?, ?> m && !m.containsKey("version") && VERSIONED.matcher(path).matches()) {
            Resp current = get(path);
            if (current.status() == 200) {
                Map<String, Object> withVersion = new LinkedHashMap<>();
                m.forEach((k, v) -> withVersion.put(String.valueOf(k), v));
                withVersion.put("version", json(current).get("version").asLong());
                body = withVersion;
            }
        }
        return putExact(path, body);
    }

    /** 原样发送请求体的 PUT。 */
    Resp putExact(String path, Object body) {
        return api(HttpMethod.PUT, path, body);
    }

    JsonNode json(Resp r) {
        return r.json(mapper);
    }

    /** 直接入库一个数据源（不经接口），返回主键。 */
    long insertDatasource(String code, String type, Env env, Map<String, String> config, Map<String, String> secrets) {
        return datasources.insert(new DatasourceDef(0, code, code + " 名称", type, env, null, config, secrets,
                GuardOverrides.none(), true, false, 0));
    }

    static String uniq(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
    }
}
