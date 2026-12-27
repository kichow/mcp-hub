package com.mcphub.core;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class MessagePayloadTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static GuardPolicy policy(int chars, boolean masking) {
        return new GuardPolicy(5, 100, 5, PrecheckMode.OFF, 1000, 1000, chars, 16384, masking,
                List.of(new MaskRule("personal", MaskStrategy.FULL), new MaskRule("phone", MaskStrategy.PHONE),
                        new MaskRule("email.*", MaskStrategy.EMAIL)));
    }

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void masksNestedFieldsAndCustomRulesBeforeTruncation() {
        var policy = policy(1024, true);
        var page = new ResultPage(policy, 10, Map.of());
        var payload = new MessagePayload(policy, page);
        var value = JSON.valueToTree(payload.decode(utf8("""
                {"id":9007199254740999,"amount":0.1234567890123456789,"personal":{"name":"private"},
                "auth":{"token":["private"]},"info":[{"phone":13212345678,"ok":true}],"body":"Bearer private"}
                """)));
        assertFalse(value.toString().contains("private"));
        assertFalse(value.toString().contains("13212345678"));
        assertTrue(value.get("info").get(0).get("ok").asBoolean());
        assertEquals("9007199254740999", value.get("id").asString());
        assertEquals("0.1234567890123456789", value.get("amount").asString());
        assertFalse(page.finish().warnings().isEmpty());
    }

    @Test
    void utf8BomCannotTurnJsonIntoUnmaskedPlainText() {
        var policy = policy(1024, true);
        var page = new ResultPage(policy, 10, Map.of());
        var payload = new MessagePayload(policy, page);
        var object = JSON.valueToTree(payload.decode(utf8("\uFEFF \n{\"phone\":\"13212345678\",\"ok\":true}")));
        assertTrue(object.isObject());
        assertTrue(object.get("ok").asBoolean());
        assertEquals("132****5678", object.get("phone").asString());
        var array = JSON.valueToTree(payload.decode(utf8("\uFEFF[{\"personal\":{\"name\":\"private\"}}]")));
        assertEquals(SensitiveText.HIDDEN, array.get(0).get("personal").asString());
        assertEquals(SensitiveText.HIDDEN, payload.decode(utf8("\uFEFF{\"phone\":\"13212345678\"")));
        assertEquals(SensitiveText.HIDDEN, payload.decode(utf8(" \uFEFF\uFEFF {\"phone\":\"13212345678\"")));
        assertFalse(payload.decode(utf8("\u00a0\uFEFF{\"phone\":\"13212345678\"}")).toString().contains("13212345678"));
        assertFalse(page.finish().warnings().isEmpty());
    }

    @Test
    void distinguishesLogLevelsFromJsonArraysAndStillFiltersCredentials() {
        var policy = policy(1024, true);
        var page = new ResultPage(policy, 10, Map.of());
        var payload = new MessagePayload(policy, page);
        for (String text : List.of("[ERROR] batch timeout", "[INFO] status: \"paid\"", "[warn] retrying",
                "\uFEFF   [DEBUG] scheduled", "[TRACE] task 12\nfinished")) {
            assertEquals(text, payload.decode(utf8(text)));
        }
        assertTrue(page.finish().warnings().isEmpty());
        assertEquals(SensitiveText.HIDDEN, payload.decode(utf8("[INFO] Authorization: Bearer private")));
        assertEquals(SensitiveText.HIDDEN, payload.decode(utf8("[ERROR] job failed\ntoken=private")));
        assertFalse(payload.decode(utf8("[INFO] {\"phone\":\"13212345678\"}")).toString().contains("13212345678"));
        for (String invalid : List.of("[unknown] private", "[\"private\"", "[{\"personal\":\"private\"}",
                "{\"personal\":\"private\"", "[INFO] {\"personal\":\"private\"")) {
            assertEquals(SensitiveText.HIDDEN, payload.decode(utf8(invalid)));
        }
        var array = JSON.valueToTree(payload.decode(utf8("[{\"personal\":\"private\",\"ok\":true}]")));
        assertTrue(array.get(0).get("ok").asBoolean());
        assertEquals(SensitiveText.HIDDEN, array.get(0).get("personal").asString());
    }

    @Test
    void handlesStructuredJsonInStringFieldsWithoutRewritingOrdinaryText() {
        var policy = policy(2048, true);
        var page = new ResultPage(policy, 10, Map.of());
        var payload = new MessagePayload(policy, page);
        String nested = "{\"phone\":\"13212345678\",\"order\":\"ok\"}";
        String safe = "  {\"number\": 1.200 }";
        var envelope = Map.of("payload", nested, "safe", safe, "log", "[INFO] status: \"paid\"",
                "broken", "{\"personal\":\"private\"", "nested", JSON.writeValueAsString(List.of(nested)));
        var result = JSON.valueToTree(payload.decode(JSON.writeValueAsBytes(envelope)));
        assertFalse(result.toString().contains("13212345678"));
        assertFalse(result.toString().contains("private"));
        assertEquals("ok", JSON.readTree(result.get("payload").asString()).get("order").asString());
        assertEquals(safe, result.get("safe").asString());
        assertEquals("[INFO] status: \"paid\"", result.get("log").asString());
        assertEquals(SensitiveText.HIDDEN, result.get("broken").asString());
        assertFalse(payload.decode(JSON.writeValueAsBytes(nested)).toString().contains("13212345678"));
        for (int i = 0; i < 6; i++) {
            nested = JSON.writeValueAsString(Map.of("payload", nested));
        }
        assertFalse(payload.decode(utf8(nested)).toString().contains("13212345678"));
        assertTrue(page.finish().warnings().stream().anyMatch(w -> w.contains("脱敏")));
    }

    @Test
    void emailRuleCannotExposeTheRestOfASerializedObject() {
        var policy = policy(2048, true);
        var page = new ResultPage(policy, 10, Map.of());
        var payload = new MessagePayload(policy, page);
        var record = Map.of("email", "customer@example.org", "emailInfo",
                "{\"contact\":\"customer@example.org\",\"phone\":\"13812345678\"}",
                "emails", "[\"customer@example.org\",\"second@example.org\"]");
        var result = JSON.valueToTree(payload.decode(JSON.writeValueAsBytes(record)));
        assertEquals("***@example.org", result.get("email").asString());
        assertEquals(SensitiveText.HIDDEN, result.get("emailInfo").asString());
        assertEquals(SensitiveText.HIDDEN, result.get("emails").asString());
    }

    @Test
    void secretsStayHiddenEvenIfCustomMaskingIsOffAndBytesAreBounded() {
        var policy = policy(6, false);
        var page = new ResultPage(policy, 10, Map.of());
        var payload = new MessagePayload(policy, page);
        assertNull(payload.decode(null));
        assertEquals(ValueShaper.binary(3), payload.decode(new byte[]{1, 2, 3}));
        assertEquals(ValueShaper.binary(300000), payload.decode(new byte[300000]));
        assertEquals(SensitiveText.HIDDEN, payload.decode(utf8("long public text password = private")));
        assertEquals(SensitiveText.HIDDEN, payload.decode(utf8("{\"token\":\"oops")));
        assertEquals(SensitiveText.HIDDEN, payload.decode(utf8("{\"k\":1,\"k\":2}")));
        assertEquals("abc🙂ef…(共 7 字符)", payload.decode(utf8("abc🙂efg")));
        assertTrue(JSON.valueToTree(page.finish().content()).get("truncated").asBoolean());
    }
}
