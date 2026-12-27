package com.mcphub.server.net;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class CidrTest {

    @Test
    void ipv4Range() {
        Cidr c = Cidr.parse("172.16.0.0/12");
        assertTrue(c.contains("172.16.0.1"));
        assertTrue(c.contains("172.31.255.255"));
        assertFalse(c.contains("172.32.0.1"));
        assertFalse(c.contains("8.8.8.8"));
    }

    @Test
    void bareAddressMatchesOnlyItself() {
        Cidr c = Cidr.parse("203.0.113.7");
        assertTrue(c.contains("203.0.113.7"));
        assertFalse(c.contains("203.0.113.8"));
    }

    @Test
    void ipv6Range() {
        Cidr c = Cidr.parse("fc00::/7");
        assertTrue(c.contains("fd12:3456::1"));
        assertFalse(c.contains("2001:db8::1"));
        assertTrue(Cidr.parse("::1/128").contains("0:0:0:0:0:0:0:1"));
        // 两种地址族互不匹配
        assertFalse(c.contains("10.0.0.1"));
        assertFalse(Cidr.parse("10.0.0.0/8").contains("2001:db8::1"));
    }

    @Test
    void ipv4MappedIpv6IsTreatedAsIpv4() {
        assertTrue(Cidr.parse("10.0.0.0/8").contains("::ffff:10.1.2.3"));
    }

    @Test
    void nonIpTextNeverMatches() {
        Cidr c = Cidr.parse("0.0.0.0/0");
        assertTrue(c.contains("1.2.3.4"));
        assertFalse(c.contains("unknown"));
        assertFalse(c.contains(""));
        assertFalse(c.contains((String) null));
        // 主机名不做 DNS 解析
        assertFalse(c.contains("localhost"));
    }

    @Test
    void invalidCidrIsRejected() {
        for (String bad : new String[] {"10.0.0.0/33", "::/129", "10.0.0.0/-1", "10.0.0.0/x", "abc", "localhost",
                "10.0.0/8", "/8", "10.0.0.1/"}) {
            assertThrows(IllegalArgumentException.class, () -> Cidr.parse(bad), bad);
        }
    }
}
