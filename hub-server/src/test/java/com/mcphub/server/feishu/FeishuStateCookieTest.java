package com.mcphub.server.feishu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.server.crypto.MasterKey;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class FeishuStateCookieTest {

    private static final String KEY = Base64.getEncoder().encodeToString(new byte[32]);
    private final Instant t0 = Instant.parse("2026-12-10T00:00:00Z");
    private final Mutable clock = new Mutable(t0);
    private final FeishuStateCookie cookie = new FeishuStateCookie(MasterKey.fromEnv(KEY), clock);

    @Test
    void roundTrip() {
        FeishuStateCookie.State s = cookie.create(FeishuStateCookie.Purpose.BIND, 7L, 3L);
        FeishuStateCookie.State back = cookie.decode(cookie.encode(s)).orElseThrow();
        assertEquals(s, back);
        FeishuStateCookie.State login = cookie.create(FeishuStateCookie.Purpose.LOGIN, null, null);
        assertEquals(login, cookie.decode(cookie.encode(login)).orElseThrow());
        assertNotEquals(s.state(), login.state());
        assertEquals(43, s.state().length());
        assertEquals(43, s.verifier().length());
    }

    @Test
    void tamperedValueIsRejected() {
        String v = cookie.encode(cookie.create(FeishuStateCookie.Purpose.LOGIN, null, null));
        char c = v.charAt(3);
        String bad = v.substring(0, 3) + (c == 'A' ? 'B' : 'A') + v.substring(4);
        assertTrue(cookie.decode(bad).isEmpty());
        assertTrue(cookie.decode(null).isEmpty());
        assertTrue(cookie.decode("garbage").isEmpty());
    }

    @Test
    void expiresAfterTenMinutes() {
        String v = cookie.encode(cookie.create(FeishuStateCookie.Purpose.LOGIN, null, null));
        clock.now = t0.plusSeconds(9 * 60);
        assertTrue(cookie.decode(v).isPresent());
        clock.now = t0.plusSeconds(11 * 60);
        assertTrue(cookie.decode(v).isEmpty());
    }

    @Test
    void otherKeyCannotDecode() {
        String v = cookie.encode(cookie.create(FeishuStateCookie.Purpose.LOGIN, null, null));
        byte[] k = new byte[32];
        k[0] = 1;
        FeishuStateCookie other = new FeishuStateCookie(MasterKey.fromEnv(Base64.getEncoder().encodeToString(k)), clock);
        assertTrue(other.decode(v).isEmpty());
    }

    @Test
    void setCookieAttributes() {
        String c = cookie.setCookie("hub_feishu_state_abcdefghijkl", "abc", false);
        assertTrue(c.startsWith("hub_feishu_state_abcdefghijkl=abc"), c);
        assertTrue(c.contains("SameSite=Lax"), c);
        assertTrue(c.contains("HttpOnly"), c);
        assertTrue(c.contains("Path=/admin/api/auth/feishu"), c);
        assertTrue(c.contains("Max-Age=600"), c);
        assertTrue(!c.contains("Secure"));
        assertTrue(cookie.setCookie("hub_feishu_state_abcdefghijkl", "abc", true).contains("Secure"));
        String cleared = cookie.clearCookie("hub_feishu_state_abcdefghijkl", false);
        assertTrue(cleared.startsWith("hub_feishu_state_abcdefghijkl=;"), cleared);
        assertTrue(cleared.contains("Max-Age=0"), cleared);
    }

    @Test
    void cookieNameUsesFirstTwelveCharsOfState() {
        FeishuStateCookie.State s = cookie.create(FeishuStateCookie.Purpose.LOGIN, null, null);
        String name = FeishuStateCookie.cookieName(s.state());
        assertEquals("hub_feishu_state_" + s.state().substring(0, 12), name);
        // 回调参数里的 state 能找回同一个 Cookie 名
        assertEquals(Optional.of(name), FeishuStateCookie.cookieNameForParam(s.state()));
        // 两次发起的 state 不同，Cookie 名也不同，互不覆盖
        assertNotEquals(name, FeishuStateCookie.cookieName(cookie.create(FeishuStateCookie.Purpose.LOGIN, null, null).state()));
    }

    @Test
    void malformedStateParamHasNoCookieName() {
        assertTrue(FeishuStateCookie.cookieNameForParam(null).isEmpty());
        assertTrue(FeishuStateCookie.cookieNameForParam("").isEmpty());
        assertTrue(FeishuStateCookie.cookieNameForParam("other-state").isEmpty());
        assertTrue(FeishuStateCookie.cookieNameForParam("a".repeat(42)).isEmpty());
        assertTrue(FeishuStateCookie.cookieNameForParam("a".repeat(44)).isEmpty());
        // 不是 base64url 字符
        assertTrue(FeishuStateCookie.cookieNameForParam("a".repeat(42) + "=").isEmpty());
        assertTrue(FeishuStateCookie.cookieNameForParam("a".repeat(11) + ";" + "a".repeat(31)).isEmpty());
        assertEquals(Optional.of("hub_feishu_state_-_aaaaaaaaaa"),
                FeishuStateCookie.cookieNameForParam("-_" + "a".repeat(41)));
    }

    @Test
    void challengeMatchesRfc7636() {
        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM",
                FeishuStateCookie.challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"));
    }

    private static final class Mutable extends Clock {
        Instant now;

        Mutable(Instant now) {
            this.now = now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
