package com.mcphub.nacos;

import com.mcphub.core.DatasourceDef;
import com.mcphub.core.Env;
import com.mcphub.core.GuardDefaults;
import com.mcphub.core.GuardOverrides;
import com.mcphub.core.GuardPolicy;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.function.Supplier;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 集成测试按需启动 Nacos 2.x、3.x 的鉴权和免鉴权容器。只有 2.x 鉴权容器跨测试类复用。
 * 测试数据直接调用 Nacos 的开放接口或管理接口写入，不经过平台。
 */
final class TestNacos {

    // nacos/nacos-server 当前最新的正式标签（2026-12 核实）
    static final DockerImageName V2_IMAGE = DockerImageName.parse("nacos/nacos-server:v2.5.5");
    static final DockerImageName V3_IMAGE = DockerImageName.parse("nacos/nacos-server:v3.3.1");

    // 只在测试容器里使用的账号
    static final String ADMIN_PASSWORD = "it-Admin-Pass-1";
    static final String READER = "it-reader";
    static final String READER_PASSWORD = "it-Reader-Pass-1";

    static final String BIG_DATA_ID = "big.txt";
    // 接近 2 MB：3.x 管理接口的表单上限约 2 MB（编码后），再大发布不进去
    static final int BIG_SIZE = 1900 * 1024;

    static final GuardDefaults DEFAULTS = new GuardDefaults(200, 1000, 10, 5, 100000L, 1000, 2000, 256 * 1024,
            List.of(), 8L * 1024 * 1024, null);

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final HttpClient CLIENT = HttpClient.newHttpClient();

    // 已启动的服务端，或启动失败的异常（失败后不再重复启动容器）
    private static final Map<String, Object> STARTED = new HashMap<>();

    private TestNacos() {
    }

    static Server v2(boolean auth) {
        return server(2, auth);
    }

    static Server v3(boolean auth) {
        return server(3, auth);
    }

    static synchronized void stop(int version, boolean auth) {
        if (STARTED.remove(version + "-" + auth) instanceof Server server) {
            server.container.stop();
        }
    }

    private static synchronized Server server(int version, boolean auth) {
        String key = version + "-" + auth;
        Object o = STARTED.get(key);
        if (o instanceof Server s) {
            return s;
        }
        if (o instanceof RuntimeException e) {
            throw e;
        }
        try {
            Server s = new Server(version, auth);
            STARTED.put(key, s);
            return s;
        } catch (RuntimeException e) {
            STARTED.put(key, e);
            throw e;
        }
    }

    static GuardPolicy policy(DatasourceDef def) {
        return GuardPolicy.resolve(DEFAULTS, GuardOverrides.none(), def.env(), "nacos");
    }

    /**
     * 一个已启动并写好测试数据的 Nacos 服务端。
     */
    static final class Server {

        final int version;
        final boolean auth;
        final GenericContainer<?> container;
        private String adminToken;

        @SuppressWarnings("resource")
        Server(int version, boolean auth) {
            this.version = version;
            this.auth = auth;
            String readiness = version == 2 ? "/nacos/v1/console/health/readiness" : "/nacos/v3/admin/core/state/readiness";
            container = new GenericContainer<>(version == 2 ? V2_IMAGE : V3_IMAGE)
                    .withExposedPorts(8848)
                    .withEnv("MODE", "standalone")
                    .withEnv("NACOS_AUTH_ENABLE", String.valueOf(auth))
                    // 3.x 的管理接口鉴权单独开关
                    .withEnv("NACOS_AUTH_ADMIN_ENABLE", String.valueOf(auth))
                    .withEnv("NACOS_AUTH_TOKEN", Base64.getEncoder().encodeToString(
                            "mcp-hub-it-token-secret-0123456789abcdef".getBytes(StandardCharsets.UTF_8)))
                    .withEnv("NACOS_AUTH_IDENTITY_KEY", "itIdentityKey")
                    .withEnv("NACOS_AUTH_IDENTITY_VALUE", "itIdentityValue")
                    .withEnv("JVM_XMS", "384m")
                    .withEnv("JVM_XMX", "384m")
                    .withEnv("JVM_XMN", "128m")
                    .waitingFor(Wait.forHttp(readiness).forPort(8848).forStatusCode(200)
                            .withStartupTimeout(Duration.ofMinutes(4)));
            container.start();
            try {
                if (auth) {
                    setUpAccounts();
                }
                seed();
            } catch (RuntimeException e) {
                container.stop();
                throw e;
            }
        }

        String serverAddr() {
            return container.getHost() + ":" + container.getMappedPort(8848);
        }

        DatasourceDef def(Map<String, String> extra) {
            return def(extra, READER_PASSWORD);
        }

        DatasourceDef def(Map<String, String> extra, String password) {
            Map<String, String> cfg = new HashMap<>();
            cfg.put("serverAddr", serverAddr());
            cfg.put("version", String.valueOf(version));
            if (auth) {
                cfg.put("username", READER);
            }
            cfg.putAll(extra);
            return new DatasourceDef(version * 10 + (auth ? 1 : 0), "nacos-it", "nacos-it", "nacos", Env.TEST, null,
                    cfg, auth ? Map.of("password", password) : Map.of(), GuardOverrides.none(), true, false, 1);
        }

        // 初始化管理员密码，建只读角色和只读账号
        private void setUpAccounts() {
            if (version == 2) {
                post("/v1/auth/users/admin", Map.of("password", ADMIN_PASSWORD), false);
                adminToken = login("/v1/auth/login");
                post("/v1/auth/users", Map.of("username", READER, "password", READER_PASSWORD), true);
                post("/v1/auth/roles", Map.of("role", "it-ro", "username", READER), true);
                post("/v1/auth/permissions", Map.of("role", "it-ro", "resource", ":*:*", "action", "r"), true);
            } else {
                post("/v3/auth/user/admin", Map.of("password", ADMIN_PASSWORD), false);
                adminToken = login("/v3/auth/user/login");
                post("/v3/auth/user", Map.of("username", READER, "password", READER_PASSWORD), true);
                post("/v3/auth/role", Map.of("role", "it-ro", "username", READER), true);
                post("/v3/auth/permission", Map.of("role", "it-ro", "resource", "public:*:*", "action", "r"), true);
            }
        }

        private String login(String path) {
            JsonNode n = JSON.readTree(post(path, Map.of("username", "nacos", "password", ADMIN_PASSWORD), false));
            return n.get("accessToken").asString();
        }

        private void seed() {
            publish("app.properties", "DEFAULT_GROUP", "properties",
                    "db.url=jdbc:mysql://db:3306/app\ndb.username=app\ndb.password=Prop-Secret-1\n");
            publish("app.yaml", "DEFAULT_GROUP", "yaml",
                    "spring:\n  datasource:\n    url: jdbc:mysql://db/app\n    password: Yaml-Secret-2\n"
                            + "  redis:\n    host: redis-1\n");
            publish("app.json", "DEFAULT_GROUP", "json",
                    "{\"db\":{\"user\":\"app\",\"auth\":{\"secret\":\"Json-Secret-3\"}},\"list\":[1,2]}");
            StringBuilder big = new StringBuilder(BIG_SIZE + 64);
            for (int i = 0; big.length() < BIG_SIZE; i++) {
                big.append("line-").append(i).append("-abcdefghijklmnopqrstuvwxyz\n");
            }
            publish(BIG_DATA_ID, "DEFAULT_GROUP", "text", big.toString());
            publish("x.properties", "OTHER_GROUP", "properties", "other.value=1\n");
            register("order-service", "DEFAULT_GROUP", 8848, true, 1.0,
                    "{\"version\":\"1.0\",\"token\":\"Inst-Token-A\"}");
            register("order-service", "DEFAULT_GROUP", 1, false, 2.0, "{\"token\":\"Inst-Token-B\",\"zone\":\"z1\"}");
            // 其他分组的服务，用来验证不能借服务名绕过分组范围
            register("secret-svc", "OTHER_GROUP", 8848, true, 1.0, "{\"owner\":\"Other-Group-Owner\"}");
            waitFor(() -> get(version == 2
                    ? "/v1/ns/catalog/instances?serviceName=order-service&clusterName=DEFAULT&pageNo=1&pageSize=10"
                    : "/v3/admin/ns/instance/list?serviceName=order-service").contains("\"port\":1,")
                    && get(version == 2
                    ? "/v1/ns/catalog/instances?serviceName=secret-svc&groupName=OTHER_GROUP&clusterName=DEFAULT"
                            + "&pageNo=1&pageSize=10"
                    : "/v3/admin/ns/instance/list?serviceName=secret-svc&groupName=OTHER_GROUP")
                    .contains("Other-Group-Owner")
                    && get(version == 2 ? "/v1/cs/configs?dataId=x.properties&group=OTHER_GROUP"
                    : "/v3/admin/cs/config?dataId=x.properties&groupName=OTHER_GROUP").contains("other.value"));
        }

        private void publish(String dataId, String group, String type, String content) {
            if (version == 2) {
                post("/v1/cs/configs", Map.of("dataId", dataId, "group", group, "type", type, "content", content), true);
            } else {
                post("/v3/admin/cs/config", Map.of("dataId", dataId, "groupName", group, "type", type,
                        "content", content), true);
            }
        }

        // 持久实例：8848 端口能连通，健康检查后保持健康；1 端口连不通，保持不健康
        private void register(String service, String group, int port, boolean healthy, double weight,
                              String metadata) {
            Map<String, String> form = new LinkedHashMap<>();
            form.put("serviceName", service);
            form.put("groupName", group);
            form.put("ip", "127.0.0.1");
            form.put("port", String.valueOf(port));
            form.put("ephemeral", "false");
            form.put("healthy", String.valueOf(healthy));
            form.put("weight", String.valueOf(weight));
            form.put("metadata", metadata);
            post(version == 2 ? "/v1/ns/instance" : "/v3/admin/ns/instance", form, true);
        }

        private static void waitFor(Supplier<Boolean> ready) {
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (!ready.get()) {
                if (System.nanoTime() > deadline) {
                    throw new IllegalStateException("测试数据未就绪");
                }
                try {
                    Thread.sleep(200);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            }
        }

        private String base() {
            return "http://" + serverAddr() + "/nacos";
        }

        String get(String pathAndQuery) {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base() + pathAndQuery)).GET();
            if (adminToken != null) {
                b.header("Authorization", "Bearer " + adminToken);
            }
            return send(b, false);
        }

        private String post(String path, Map<String, String> form, boolean withToken) {
            StringJoiner body = new StringJoiner("&");
            form.forEach((k, v) -> body.add(URLEncoder.encode(k, StandardCharsets.UTF_8) + "="
                    + URLEncoder.encode(v, StandardCharsets.UTF_8)));
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base() + path))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
            if (withToken && adminToken != null) {
                b.header("Authorization", "Bearer " + adminToken);
            }
            return send(b, true);
        }

        private static String send(HttpRequest.Builder builder, boolean mustSucceed) {
            try {
                HttpRequest req = builder.timeout(Duration.ofSeconds(30)).build();
                HttpResponse<String> r = CLIENT.send(req, HttpResponse.BodyHandlers.ofString());
                if (mustSucceed && r.statusCode() != 200) {
                    throw new IllegalStateException("准备测试数据失败：HTTP " + r.statusCode() + " " + r.body());
                }
                return r.body();
            } catch (IOException e) {
                throw new IllegalStateException(e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
    }
}
