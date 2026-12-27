package com.mcphub.server.feishu;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 飞书开放平台客户端：拼授权地址，用授权码换用户信息。出网用 JDK HttpClient，连接和请求超时都是 5 秒。
 * 异常消息只带飞书错误码和 HTTP 状态，不带响应体、令牌和密钥。
 */
@Component
public class FeishuClient {

    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final FeishuProperties props;
    private final HttpClient http;

    @Autowired
    public FeishuClient(FeishuProperties props) {
        this.props = props;
        this.http = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
    }

    /**
     * 拼整页跳转用的飞书授权地址（新版地址）。
     *
     * @param state         随机 state
     * @param codeChallenge PKCE code_challenge，pkce 关闭时忽略
     * @return 授权地址
     */
    public String authorizeUrl(String state, String codeChallenge) {
        return buildUrl(props.authorizeUrl(), state, codeChallenge);
    }

    /**
     * 拼二维码 SDK 用的飞书授权地址（旧版地址），参数与 {@link #authorizeUrl} 相同。
     *
     * @param state         随机 state
     * @param codeChallenge PKCE code_challenge，pkce 关闭时忽略
     * @return 授权地址
     */
    public String qrAuthorizeUrl(String state, String codeChallenge) {
        return buildUrl(props.qrAuthorizeUrl(), state, codeChallenge);
    }

    // 在给定的授权地址后拼上 client_id、redirect_uri、state 和 PKCE 参数
    private String buildUrl(String base, String state, String codeChallenge) {
        Map<String, String> q = new LinkedHashMap<>();
        q.put("client_id", props.appId());
        q.put("redirect_uri", props.redirectUri().toString());
        q.put("response_type", "code");
        q.put("state", state);
        if (props.pkce()) {
            q.put("code_challenge", codeChallenge);
            q.put("code_challenge_method", "S256");
        }
        StringBuilder sb = new StringBuilder(base).append('?');
        boolean first = true;
        for (Map.Entry<String, String> e : q.entrySet()) {
            if (!first) {
                sb.append('&');
            }
            first = false;
            sb.append(e.getKey()).append('=').append(URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8));
        }
        return sb.toString();
    }

    /**
     * 用授权码换用户信息：先换用户令牌，再取用户信息。
     *
     * @param code         授权码
     * @param codeVerifier PKCE code_verifier，pkce 关闭时不发送
     * @return 飞书用户
     * @throws FeishuException 授权码无效、无权限或飞书不可用
     */
    public FeishuUser exchange(String code, String codeVerifier) throws FeishuException {
        Map<String, String> body = new LinkedHashMap<>();
        body.put("grant_type", "authorization_code");
        body.put("client_id", props.appId());
        body.put("client_secret", props.appSecret());
        body.put("code", code);
        body.put("redirect_uri", props.redirectUri().toString());
        if (props.pkce() && codeVerifier != null) {
            body.put("code_verifier", codeVerifier);
        }
        HttpRequest tokenReq;
        try {
            tokenReq = HttpRequest.newBuilder(URI.create(props.openApiBase() + "/open-apis/authen/v2/oauth/token"))
                    .timeout(TIMEOUT).header("Content-Type", "application/json; charset=utf-8")
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))).build();
        } catch (RuntimeException e) {
            throw new FeishuException(FeishuException.Kind.UNAVAILABLE, "飞书请求构造失败");
        }
        JsonNode token = call(tokenReq, "换取令牌");
        String accessToken = token.path("access_token").asString("");
        if (accessToken.isEmpty()) {
            throw new FeishuException(FeishuException.Kind.UNAVAILABLE, "飞书换取令牌返回缺少 access_token");
        }
        HttpRequest infoReq = HttpRequest.newBuilder(URI.create(props.openApiBase() + "/open-apis/authen/v1/user_info"))
                .timeout(TIMEOUT).header("Authorization", "Bearer " + accessToken).GET().build();
        JsonNode data = call(infoReq, "获取用户信息").path("data");
        String unionId = data.path("union_id").asString("");
        if (unionId.isBlank()) {
            throw new FeishuException(FeishuException.Kind.UNAVAILABLE, "飞书返回的用户信息缺少 union_id");
        }
        String avatar = data.path("avatar_url").asString("");
        return new FeishuUser(unionId, data.path("name").asString(""), avatar.isEmpty() ? null : avatar);
    }

    // 发送请求并解析响应；HTTP 状态或业务码不是成功时按映射抛异常
    private JsonNode call(HttpRequest req, String step) throws FeishuException {
        HttpResponse<String> resp;
        try {
            resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new FeishuException(FeishuException.Kind.UNAVAILABLE, "飞书" + step + "请求失败：" + e.getClass().getSimpleName());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new FeishuException(FeishuException.Kind.UNAVAILABLE, "飞书" + step + "被中断");
        }
        JsonNode node;
        try {
            node = JSON.readTree(resp.body());
        } catch (RuntimeException e) {
            node = null;
        }
        int status = resp.statusCode();
        String code = node == null ? "" : textOf(node.get("code"));
        String error = node == null ? "" : textOf(node.get("error"));
        // 5xx 一律按飞书不可用，不看响应里的错误码
        if (status >= 500) {
            throw new FeishuException(FeishuException.Kind.UNAVAILABLE, "飞书" + step + "失败：http=" + status);
        }
        if (status / 100 == 2 && "0".equals(code) && node != null) {
            return node;
        }
        throw new FeishuException(map(code, error), "飞书" + step + "失败：code=" + (code.isEmpty() ? "无" : code)
                + (error.isEmpty() ? "" : "，error=" + error) + "，http=" + status);
    }

    private static String textOf(JsonNode n) {
        return n == null || n.isNull() ? "" : n.asString();
    }

    // 飞书错误码到失败类别的映射，集中在这里，实测后在这里调整
    static FeishuException.Kind map(String code, String error) {
        // 无权限放最前：飞书可能同时带 invalid_grant 之类的 error
        if ("20010".equals(code)) {
            return FeishuException.Kind.NO_PERMISSION;
        }
        if ("20003".equals(code) || "20004".equals(code) || "invalid_grant".equals(error)) {
            return FeishuException.Kind.CODE_INVALID;
        }
        return FeishuException.Kind.UNAVAILABLE;
    }
}
