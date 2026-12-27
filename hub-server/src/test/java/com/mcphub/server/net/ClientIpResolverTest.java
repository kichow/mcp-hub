package com.mcphub.server.net;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mock.web.MockHttpServletRequest;

class ClientIpResolverTest {

    private final ClientIpResolver resolver = new ClientIpResolver(ClientIpResolver.DEFAULT_TRUSTED_PROXIES);

    private String ip(String remote, String forwarded) {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setRemoteAddr(remote);
        if (forwarded != null) {
            req.addHeader("X-Forwarded-For", forwarded);
        }
        return resolver.clientIp(req);
    }

    @Test
    void trustedProxyTakesRightmostUntrustedAddress() {
        assertEquals("203.0.113.7", ip("127.0.0.1", "203.0.113.7, 10.0.0.1"));
        // 最左边的值可能是客户端伪造的，从右往左取第一个不可信地址
        assertEquals("203.0.113.7", ip("10.0.0.2", "1.1.1.1, 203.0.113.7, 10.0.0.1"));
        assertEquals("203.0.113.7", ip("172.18.0.5", "203.0.113.7"));
        // 空段跳过
        assertEquals("203.0.113.7", ip("127.0.0.1", "203.0.113.7, , 10.0.0.1"));
    }

    @Test
    void allTrustedTakesLeftmost() {
        assertEquals("10.1.2.3", ip("127.0.0.1", "10.1.2.3"));
        assertEquals("10.1.2.3", ip("127.0.0.1", "10.1.2.3, 192.168.1.1"));
    }

    @Test
    void untrustedRemoteIgnoresHeader() {
        assertEquals("198.51.100.9", ip("198.51.100.9", "10.0.0.5"));
        assertEquals("198.51.100.9", ip("198.51.100.9", "203.0.113.7"));
    }

    @Test
    void noHeaderUsesRemoteAddr() {
        assertEquals("127.0.0.1", ip("127.0.0.1", null));
        assertEquals("127.0.0.1", ip("127.0.0.1", "  "));
        assertEquals("198.51.100.9", ip("198.51.100.9", null));
    }

    @Test
    void ipv6() {
        assertEquals("2001:db8::1", ip("0:0:0:0:0:0:0:1", "2001:db8::1"));
        assertEquals("2001:db8::1", ip("fd00::1", "2001:db8::1, fd00::2"));
        assertEquals("2001:db8::2", ip("2001:db8::2", "2001:db8::1"));
    }

    @Test
    void nonIpEntryCountsAsUntrusted() {
        assertEquals("unknown", ip("127.0.0.1", "203.0.113.7, unknown, 10.0.0.1"));
    }

    @Test
    void longValueIsTruncated() {
        String longValue = "x".repeat(100);
        assertEquals(64, ip("127.0.0.1", longValue).length());
    }

    @Test
    void customListAndEmptyList() {
        ClientIpResolver only = new ClientIpResolver(" 203.0.113.0/24 , 2001:db8::/32 ");
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setRemoteAddr("203.0.113.1");
        req.addHeader("X-Forwarded-For", "198.51.100.1");
        assertEquals("198.51.100.1", only.clientIp(req));
        // 127.0.0.1 不在自定义列表里
        req.setRemoteAddr("127.0.0.1");
        assertEquals("127.0.0.1", only.clientIp(req));
        // 空串表示不信任任何代理
        ClientIpResolver none = new ClientIpResolver("");
        assertEquals("127.0.0.1", none.clientIp(req));
    }

    /** 把 application.yml 当作配置源，再叠加给定的环境变量，启动只含 ClientIpResolver 的上下文。 */
    private static ApplicationContextRunner withApplicationYml(Map<String, Object> env) {
        return new ApplicationContextRunner().withBean(ClientIpResolver.class).withInitializer(ctx -> {
            try {
                var yml = new YamlPropertySourceLoader().load("application.yml", new ClassPathResource("application.yml"));
                yml.forEach(ctx.getEnvironment().getPropertySources()::addLast);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("env", env));
        });
    }

    @Test
    void applicationYmlDefaultMatchesCode() {
        withApplicationYml(Map.of()).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertEquals(ClientIpResolver.DEFAULT_TRUSTED_PROXIES, ctx.getEnvironment().getProperty("hub.trusted-proxies"));
        });
    }

    @Test
    void resolverReadsHubTrustedProxiesFromEnvironment() {
        // HUB_TRUSTED_PROXIES 经 application.yml 的 hub.trusted-proxies 传给 ClientIpResolver
        withApplicationYml(Map.of("HUB_TRUSTED_PROXIES", "203.0.113.0/24")).run(ctx -> {
            ClientIpResolver r = ctx.getBean(ClientIpResolver.class);
            MockHttpServletRequest req = new MockHttpServletRequest();
            req.addHeader("X-Forwarded-For", "198.51.100.1");
            req.setRemoteAddr("203.0.113.1");
            assertEquals("198.51.100.1", r.clientIp(req));
            // 127.0.0.1 不在这次配置的列表里，不再信任它转来的请求头
            req.setRemoteAddr("127.0.0.1");
            assertEquals("127.0.0.1", r.clientIp(req));
        });
        withApplicationYml(Map.of("HUB_TRUSTED_PROXIES", "10.0.0.0/8,bad")).run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    void forwardedEntryWithPortIsUntrusted() {
        // 带端口的段不是 IP 字面量，按不可信处理，原样当作客户端 IP
        assertEquals("10.0.0.1:5000", ip("127.0.0.1", "203.0.113.7, 10.0.0.1:5000"));
    }

    @Test
    void invalidCidrFailsAtStartup() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> new ClientIpResolver("10.0.0.0/8,10.0.0.0/33"));
        assertTrue(e.getMessage().contains("HUB_TRUSTED_PROXIES"), e.getMessage());
        assertTrue(e.getMessage().contains("10.0.0.0/33"), e.getMessage());
        new ApplicationContextRunner().withBean(ClientIpResolver.class)
                .withPropertyValues("hub.trusted-proxies=10.0.0.0/8,proxy.local")
                .run(ctx -> assertThat(ctx).hasFailed());
        new ApplicationContextRunner().withBean(ClientIpResolver.class)
                .run(ctx -> assertThat(ctx).hasNotFailed());
    }
}
