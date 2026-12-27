package com.mcphub.server.feishu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class FeishuPropertiesTest {

    private static FeishuProperties of(String id, String secret, String redirect) {
        return new FeishuProperties(id, secret, redirect, "https://a/authorize", "https://q/authorize", "https://open", true);
    }

    @Test
    void allEmptyIsDisabled() {
        assertFalse(of("", "", "").enabled());
        assertFalse(of(null, " ", null).enabled());
    }

    @Test
    void partialConfigFailsListingMissing() {
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> of("cli_a", "", ""));
        assertTrue(e.getMessage().contains("HUB_FEISHU_APP_SECRET"), e.getMessage());
        assertTrue(e.getMessage().contains("HUB_FEISHU_REDIRECT_URI"), e.getMessage());
        assertFalse(e.getMessage().contains("HUB_FEISHU_APP_ID"), e.getMessage());
    }

    @Test
    void fullConfigIsEnabledAndToStringHidesSecret() {
        FeishuProperties p = of("cli_a", "topsecret", "https://hub/cb");
        assertTrue(p.enabled());
        assertEquals("https://hub/cb", p.redirectUri().toString());
        assertEquals("cli_a", p.appId());
        assertEquals("https://a/authorize", p.authorizeUrl());
        assertEquals("https://q/authorize", p.qrAuthorizeUrl());
        assertFalse(p.toString().contains("topsecret"));
    }

    @Test
    void relativeRedirectUriFailsAtStartup() {
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> of("a", "b", "/admin/cb"));
        assertTrue(e.getMessage().contains("HUB_FEISHU_REDIRECT_URI 不合法"), e.getMessage());
        assertThrows(IllegalStateException.class, () -> of("a", "b", "http://bad host/cb"));
    }
}
