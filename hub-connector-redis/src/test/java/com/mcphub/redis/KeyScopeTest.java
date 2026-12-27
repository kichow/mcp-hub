package com.mcphub.redis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class KeyScopeTest {

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void bothLayersMustMatch() {
        KeyScope scope = KeyScope.of(List.of("cache:", "order:"), Set.of("cache:p:"));
        assertTrue(scope.restricted());
        assertTrue(scope.allows(b("cache:p:1")));
        assertFalse(scope.allows(b("cache:q:1")));
        assertFalse(scope.allows(b("order:1")));
        // 区分大小写，前缀比 key 长时不匹配
        assertFalse(scope.allows(b("CACHE:p:1")));
        assertFalse(scope.allows(b("cache:")));
    }

    @Test
    void emptyLayerMeansUnrestricted() {
        assertFalse(KeyScope.ALL.restricted());
        assertTrue(KeyScope.ALL.allows(b("anything")));
        assertTrue(KeyScope.of(List.of(), Set.of("a")).allows(b("ab")));
        assertTrue(KeyScope.of(List.of("a"), null).allows(b("ab")));
    }

    @Test
    void binaryPrefixesDecodeLikeKeys() {
        KeyScope scope = KeyScope.of(List.of("\\xAC\\xED"), Set.of());
        assertTrue(scope.allows(new byte[]{(byte) 0xAC, (byte) 0xED, 0, 5}));
        assertFalse(scope.allows(b("\\xAC\\xED")));
    }

    @Test
    void connectorParsesPrefixes() {
        RedisConnector c = new RedisConnector();
        assertEquals("key", c.prefixTarget());
        assertTrue(c.allowedKeyPrefixes(Map.of()).isEmpty());
        assertTrue(c.allowedKeyPrefixes(Map.of("allowedKeyPrefixes", " a: , ,b: ")).containsAll(List.of("a:", "b:")));
        assertTrue(c.configFields().stream().anyMatch(f -> f.key().equals("allowedKeyPrefixes") && !f.exposed()));
    }

    @Test
    void prefixWithinComparesDecodedBytes() {
        RedisConnector c = new RedisConnector();
        assertTrue(c.keyPrefixWithin("pA:", "p\\x41"));
        assertTrue(c.keyPrefixWithin("p\\x41:", "pA"));
        assertFalse(c.keyPrefixWithin("q\\x41", "q\\\\"));
        assertFalse(c.keyPrefixWithin("Cache:", "cache:"));
        assertFalse(c.keyPrefixWithin("ca", "cache:"));
    }
}
