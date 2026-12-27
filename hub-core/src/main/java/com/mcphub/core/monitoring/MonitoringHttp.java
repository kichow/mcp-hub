package com.mcphub.core.monitoring;

import com.mcphub.core.ToolUserException;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 单一网关的限时 JSON 读取，禁止重定向。错误不透传原始请求或响应。 */
public final class MonitoringHttp implements AutoCloseable {
    public static final int MAX_BODY = 4 * 1024 * 1024;
    private static final JsonMapper JSON = JsonMapper.builder(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(20).maxNameLength(1024)
                    .maxTokenCount(250_000).maxNumberLength(64).build()).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build();

    private final HttpClient client;
    private final String service;
    private final String base;
    private final String tenant;
    private final String authorization;
    private final int maxHours;
    private final int timeoutSeconds;

    MonitoringHttp(String service, String base, String tenant, String username, String password,
                   int maxHours, int timeoutSeconds) {
        this.service = service;
        this.base = base;
        this.tenant = tenant;
        this.maxHours = maxHours;
        this.timeoutSeconds = timeoutSeconds;
        if (username != null) {
            authorization = "Basic " + Base64.getEncoder().encodeToString(
                    (username + ":" + password).getBytes(StandardCharsets.UTF_8));
        } else {
            authorization = password == null ? null : "Bearer " + password;
        }
        client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(Math.min(5, timeoutSeconds)))
                .version(HttpClient.Version.HTTP_1_1).build();
    }

    public int maxHours() {
        return maxHours;
    }

    /** path 由工具在固定接口中选择，表单不为空时使用 POST 提交查询。 */
    public JsonNode read(String path, String form) {
        return parse(fetch(base + "/" + path, form, "application/x-www-form-urlencoded"));
    }

    /** 只向数据源的固定查询入口提交由连接器构造的 JSON。 */
    public JsonNode postJson(Map<String, ?> body) {
        return parse(fetch(base, JSON.writeValueAsString(body), "application/json"));
    }

    private JsonNode parse(byte[] bytes) {
        try {
            return JSON.readTree(bytes);
        } catch (JacksonException e) {
            throw new IllegalStateException("无法解析 " + service + " 响应，请检查网关地址、返回格式或缩小查询范围");
        }
    }

    private byte[] fetch(String url, String body, String contentType) {
        Duration timeout = Duration.ofSeconds(timeoutSeconds);
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url))
                .timeout(timeout).header("Accept", "application/json");
        if (body != null) {
            request.header("Content-Type", contentType).POST(HttpRequest.BodyPublishers.ofString(body));
        }
        if (tenant != null) {
            request.header("X-Scope-OrgID", tenant);
        }
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        long deadline = System.nanoTime() + timeout.toNanos();
        try {
            HttpResponse<InputStream> response = client.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream in = response.body()) {
                if (response.statusCode() != 200) {
                    throw failure(response.statusCode());
                }
                if (response.headers().firstValueAsLong("Content-Length").orElse(0) > MAX_BODY) {
                    throw tooLarge();
                }
                // ofInputStream 收到响应头就返回。正文（包括分块响应）也只能用剩余时间，超时退出时立即关流。
                FutureTask<byte[]> read = new FutureTask<>(() -> in.readNBytes(MAX_BODY + 1));
                Thread.startVirtualThread(read);
                byte[] bytes = read.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
                if (bytes.length > MAX_BODY) {
                    throw tooLarge();
                }
                return bytes;
            }
        } catch (HttpTimeoutException | TimeoutException e) {
            throw new ToolUserException(service + " 查询超时（" + timeoutSeconds + " 秒），请缩小时间范围或增加标签条件");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(service + " 查询被中断");
        } catch (ExecutionException | IOException | NumberFormatException e) {
            // 连接异常可能包含带有查询表达式的完整 URL。
            throw new IllegalStateException(service + " 连接或读取失败，请检查服务地址、网络和 TLS 配置");
        }
    }

    private ToolUserException tooLarge() {
        return new ToolUserException(service + " 响应超过 4 MB，请缩短时间范围、增加标签条件或减小 limit");
    }

    // 上游的错误正文可能包含原始日志、连接信息或令牌，不回显。
    private RuntimeException failure(int status) {
        return switch (status) {
            case 400, 422 -> new ToolUserException(service + " 拒绝了查询，请检查表达式、时间范围和查询限制（HTTP " + status + "）");
            case 414 -> new ToolUserException(service + " 查询过长，请缩短查询条件");
            case 429 -> new ToolUserException(service + " 查询限流，请稍后重试或缩小范围");
            case 401, 403 -> new IllegalStateException(service + " 鉴权失败，请检查租户、凭据和读取权限（HTTP " + status + "）");
            case 404 -> new IllegalStateException(service + " 查询接口不存在，请检查服务地址和版本（HTTP 404）");
            default -> new IllegalStateException(service + " 服务或网关返回 HTTP " + status);
        };
    }

    @Override
    public void close() {
        client.shutdownNow();
    }
}
