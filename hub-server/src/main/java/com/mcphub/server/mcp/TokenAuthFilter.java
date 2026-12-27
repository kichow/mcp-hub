package com.mcphub.server.mcp;

import com.mcphub.core.Caller;
import com.mcphub.server.HubProperties;
import com.mcphub.server.net.ClientIpResolver;
import com.mcphub.server.token.TokenService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UrlPathHelper;

/**
 * MCP 入口的令牌鉴权：校验 Authorization 里的个人令牌，通过后把调用方和客户端 IP 放进请求属性，失败返回 401；
 * 鉴权通过后再检查请求体大小，超过 hub.mcp-max-request-size 返回 413。
 */
@Component
public class TokenAuthFilter extends OncePerRequestFilter {

    // 请求属性：鉴权通过的调用方
    public static final String CALLER_ATTR = "hub.caller";
    // 请求属性：客户端 IP
    public static final String CLIENT_IP_ATTR = "hub.client-ip";
    // Authorization 的方案前缀，按忽略大小写比较
    private static final String BEARER = "bearer ";
    // 401 的固定响应体，不区分未带令牌、令牌无效、停用和过期
    private static final byte[] UNAUTHORIZED_BODY =
            "{\"error\":\"令牌无效、已停用或已过期\"}".getBytes(StandardCharsets.UTF_8);

    private final TokenService tokens;
    // 取客户端 IP，只信任可信代理转来的 X-Forwarded-For
    private final ClientIpResolver clientIps;
    // 两种协议各自配置的入口路径，统一转小写比较
    private final List<String> endpoints;
    // 请求体上限（字节）
    private final long maxBody;

    public TokenAuthFilter(TokenService tokens, HubProperties props, ClientIpResolver clientIps,
                           @Value("${spring.ai.mcp.server.modern.mcp-endpoint:/mcp}") String modernEndpoint,
                           @Value("${spring.ai.mcp.server.streamable-http.mcp-endpoint:/mcp}") String statelessEndpoint) {
        this.tokens = tokens;
        this.clientIps = clientIps;
        this.maxBody = props.mcpMaxRequestSize().toBytes();
        this.endpoints = List.of(normalize(modernEndpoint), normalize(statelessEndpoint));
    }

    /**
     * 只拦 MCP 入口及其下级路径，不区分请求方法。
     */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        // 路径先解码、去掉分号参数、合并重复斜杠再忽略大小写比较，宁可多拦也不让变形路径绕过鉴权
        String path = normalize(UrlPathHelper.defaultInstance.getPathWithinApplication(request));
        return endpoints.stream().noneMatch(e -> path.equals(e) || path.startsWith(e + "/"));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Optional<Caller> caller = bearerToken(request).flatMap(tokens::authenticate);
        // 没带令牌、方案不是 Bearer、令牌无效/停用/过期一律 401；不记录令牌原文
        if (caller.isEmpty()) {
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            response.setContentType("application/json;charset=UTF-8");
            response.getOutputStream().write(UNAUTHORIZED_BODY);
            return;
        }
        HttpServletRequest limited = limitBody(request);
        if (limited == null) {
            response.setStatus(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE);
            response.setContentType("application/json;charset=UTF-8");
            response.getOutputStream().write(("{\"error\":\"请求体超过上限 " + maxBody + " 字节\"}")
                    .getBytes(StandardCharsets.UTF_8));
            return;
        }
        // 鉴权通过：调用方和客户端 IP 放进请求属性，由 MCP 传输上下文提取器带给工具处理函数
        limited.setAttribute(CALLER_ATTR, caller.get());
        limited.setAttribute(CLIENT_IP_ATTR, clientIps.clientIp(request));
        chain.doFilter(limited, response);
    }

    /**
     * 请求体超过上限时返回 null。声明了长度的按 Content-Length 判断；分块传输的先读入内存（最多上限加 1 字节）再判断。
     *
     * @param request 请求
     * @return 可继续处理的请求，超限时为 null
     */
    private HttpServletRequest limitBody(HttpServletRequest request) throws IOException {
        long declared = request.getContentLengthLong();
        if (declared > maxBody) {
            return null;
        }
        // 声明了长度且未超限，容器保证不会读到更多
        if (declared >= 0) {
            return request;
        }
        byte[] body = request.getInputStream().readNBytes((int) Math.min(Integer.MAX_VALUE - 8, maxBody + 1));
        if (body.length > maxBody) {
            return null;
        }
        return new CachedBodyRequest(request, body);
    }

    /**
     * 请求体已读入内存的请求。
     */
    private static final class CachedBodyRequest extends HttpServletRequestWrapper {

        private final byte[] body;

        CachedBodyRequest(HttpServletRequest request, byte[] body) {
            super(request);
            this.body = body;
        }

        @Override
        public ServletInputStream getInputStream() {
            ByteArrayInputStream in = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override
                public boolean isFinished() {
                    return in.available() == 0;
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(ReadListener listener) {
                    throw new UnsupportedOperationException("不支持异步读取");
                }

                @Override
                public int read() {
                    return in.read();
                }

                @Override
                public int read(byte[] b, int off, int len) {
                    return in.read(b, off, len);
                }
            };
        }

        @Override
        public int getContentLength() {
            return body.length;
        }

        @Override
        public long getContentLengthLong() {
            return body.length;
        }

        @Override
        public BufferedReader getReader() {
            String encoding = getCharacterEncoding();
            return new BufferedReader(new InputStreamReader(new ByteArrayInputStream(body),
                    encoding == null ? StandardCharsets.UTF_8 : Charset.forName(encoding)));
        }
    }

    /**
     * 取 Bearer 方案的令牌，方案名忽略大小写。
     *
     * @param request 请求
     * @return 令牌原文；没带 Authorization、方案不是 Bearer 或令牌为空时为空
     */
    private static Optional<String> bearerToken(HttpServletRequest request) {
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        // 没带 Authorization
        if (header == null) {
            return Optional.empty();
        }
        String value = header.trim();
        // 方案不是 Bearer（如 Basic）
        if (!value.regionMatches(true, 0, BEARER, 0, BEARER.length())) {
            return Optional.empty();
        }
        // 方案名后面的部分去掉首尾空白即令牌，空串视为没带令牌
        String token = value.substring(BEARER.length()).trim();
        return token.isEmpty() ? Optional.empty() : Optional.of(token);
    }

    /**
     * 路径归一化：转小写并去掉末尾斜杠，"/mcp/" 与 "/MCP" 都按 "/mcp" 处理。
     *
     * @param path 路径
     * @return 归一化后的路径，根路径 "/" 保持不变
     */
    private static String normalize(String path) {
        String p = path.toLowerCase(Locale.ROOT);
        // 保留根路径的唯一斜杠，其余末尾斜杠逐个去掉
        while (p.length() > 1 && p.endsWith("/")) {
            p = p.substring(0, p.length() - 1);
        }
        return p;
    }
}
