package com.mcphub.server.feishu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class FeishuClientTest {

    private static final String SECRET = "s3cr3t-app-secret";
    private FakeFeishuServer fake;
    private FeishuClient client;

    @BeforeEach
    void setUp() {
        fake = new FakeFeishuServer();
        FeishuProperties props = new FeishuProperties("cli_a1", SECRET, "https://hub.example.com/admin/api/auth/feishu/callback",
                "https://accounts.example/authorize", "https://passport.example/qr-authorize", fake.baseUrl(), true);
        client = new FeishuClient(props);
    }

    @AfterEach
    void tearDown() {
        fake.close();
    }

    @Test
    void exchangeReturnsUser() throws Exception {
        fake.user("c1", new FeishuUser("on_abc", "张三", "https://img/a.png"));
        FeishuUser u = client.exchange("c1", "verifier-1");
        assertEquals(new FeishuUser("on_abc", "张三", "https://img/a.png"), u);
        String body = fake.requestBodies().get(0);
        assertTrue(body.contains("\"grant_type\":\"authorization_code\""), body);
        assertTrue(body.contains("\"code_verifier\":\"verifier-1\""), body);
        assertTrue(body.contains("\"client_secret\":\"" + SECRET + "\""), body);
        assertTrue(body.contains("\"redirect_uri\":\"https://hub.example.com/admin/api/auth/feishu/callback\""), body);
        assertTrue(fake.authorizationHeaders().get(0).startsWith("Bearer u-fake-access-token-"));
    }

    @Test
    void noPkceOmitsVerifier() throws Exception {
        FeishuProperties props = new FeishuProperties("cli_a1", SECRET, "https://h/cb", "https://a/authorize",
                "https://q/authorize", fake.baseUrl(), false);
        fake.user("c1", new FeishuUser("on_abc", "n", null));
        new FeishuClient(props).exchange("c1", "v");
        assertFalse(fake.requestBodies().get(0).contains("code_verifier"));
    }

    @Test
    void authorizeUrlCarriesPkceParams() {
        String url = client.authorizeUrl("st", "ch");
        assertTrue(url.startsWith("https://accounts.example/authorize?"), url);
        assertTrue(url.contains("client_id=cli_a1"), url);
        assertTrue(url.contains("response_type=code"), url);
        assertTrue(url.contains("state=st"), url);
        assertTrue(url.contains("code_challenge=ch"), url);
        assertTrue(url.contains("code_challenge_method=S256"), url);
        assertTrue(url.contains("redirect_uri=https%3A%2F%2Fhub.example.com%2Fadmin%2Fapi%2Fauth%2Ffeishu%2Fcallback"), url);
    }

    @Test
    void qrAuthorizeUrlUsesQrBaseWithSameParams() {
        String url = client.qrAuthorizeUrl("st", "ch");
        assertTrue(url.startsWith("https://passport.example/qr-authorize?"), url);
        // 除了地址前缀，参数与跳转用的授权地址完全一致
        assertEquals(client.authorizeUrl("st", "ch").substring("https://accounts.example/authorize".length()),
                url.substring("https://passport.example/qr-authorize".length()));
    }

    @Test
    void reusedCodeIsCodeInvalid() throws Exception {
        fake.user("c1", new FeishuUser("on_abc", "n", null));
        client.exchange("c1", "v");
        FeishuException e = assertThrows(FeishuException.class, () -> client.exchange("c1", "v"));
        assertEquals(FeishuException.Kind.CODE_INVALID, e.kind());
    }

    @Test
    void outOfScopeIsNoPermission() {
        fake.failToken("c2", 20010);
        FeishuException e = assertThrows(FeishuException.class, () -> client.exchange("c2", "v"));
        assertEquals(FeishuException.Kind.NO_PERMISSION, e.kind());
    }

    @Test
    void otherCodesAreUnavailable() {
        fake.failToken("c3", 99999);
        assertEquals(FeishuException.Kind.UNAVAILABLE,
                assertThrows(FeishuException.class, () -> client.exchange("c3", "v")).kind());
        fake.tokenHttpStatus(503);
        assertEquals(FeishuException.Kind.UNAVAILABLE,
                assertThrows(FeishuException.class, () -> client.exchange("c4", "v")).kind());
    }

    @Test
    void invalidGrantErrorFieldIsCodeInvalid() {
        fake.rawToken("g1", 400, "{\"code\":20065,\"error\":\"invalid_grant\"}");
        fake.rawToken("g2", 400, "{\"error\":\"invalid_grant\"}");
        assertEquals(FeishuException.Kind.CODE_INVALID,
                assertThrows(FeishuException.class, () -> client.exchange("g1", "v")).kind());
        assertEquals(FeishuException.Kind.CODE_INVALID,
                assertThrows(FeishuException.class, () -> client.exchange("g2", "v")).kind());
    }

    @Test
    void serverErrorIgnoresCodeInBody() {
        fake.rawToken("g3", 502, "{\"code\":20003,\"error\":\"invalid_grant\"}");
        assertEquals(FeishuException.Kind.UNAVAILABLE,
                assertThrows(FeishuException.class, () -> client.exchange("g3", "v")).kind());
    }

    @Test
    void timeoutIsUnavailable() {
        fake.user("c1", new FeishuUser("on_abc", "n", null));
        fake.delay(Duration.ofSeconds(6));
        FeishuException e = assertTimeoutPreemptively(Duration.ofSeconds(6),
                () -> assertThrows(FeishuException.class, () -> client.exchange("c1", "v")));
        assertEquals(FeishuException.Kind.UNAVAILABLE, e.kind());
    }

    @Test
    void emptyUnionIdIsUnavailable() {
        fake.user("c1", new FeishuUser("", "n", null));
        FeishuException e = assertThrows(FeishuException.class, () -> client.exchange("c1", "v"));
        assertEquals(FeishuException.Kind.UNAVAILABLE, e.kind());
    }

    @Test
    void exceptionMessageHasNoSecret() {
        fake.failToken("c2", 20010);
        FeishuException e = assertThrows(FeishuException.class, () -> client.exchange("c2", "v"));
        assertFalse(e.getMessage().contains(SECRET));
        assertFalse(e.getMessage().contains("secret-body-text"));
        assertTrue(e.getMessage().contains("20010"));
        // 用户信息阶段失败：令牌无效
        fake.user("c5", new FeishuUser("", "n", null));
        FeishuException e2 = assertThrows(FeishuException.class, () -> client.exchange("c5", "v"));
        assertFalse(e2.getMessage().contains("u-fake-access-token"));
        assertFalse(e2.getMessage().contains(SECRET));
    }
}
