package com.mcphub.server.net;

import java.net.InetAddress;
import java.util.regex.Pattern;

/**
 * 一个 IP 网段（CIDR），如 10.0.0.0/8、fc00::/7；不带前缀长度时只匹配这一个地址。
 * 只接受 IP 字面量，不做 DNS 解析；IPv4 只认四段点分十进制。
 *
 * @param network 网段地址的字节（IPv4 4 字节，IPv6 16 字节）
 * @param prefix  前缀长度
 */
public record Cidr(byte[] network, int prefix) {

    // IPv4 只认四段点分十进制，不接受 10.0.0 这类缩写
    private static final Pattern IPV4 = Pattern.compile("\\d{1,3}(\\.\\d{1,3}){3}");
    // IPv6 字面量只含十六进制数字、冒号和点（IPv4 映射写法）
    private static final Pattern IPV6 = Pattern.compile("[0-9A-Fa-f:.]*:[0-9A-Fa-f:.]*");

    /**
     * 解析网段。
     *
     * @param text 形如 10.0.0.0/8、::1/128 或单个地址
     * @return 网段
     * @throws IllegalArgumentException 不是合法的 IP 或前缀长度超出范围
     */
    public static Cidr parse(String text) {
        String t = text == null ? "" : text.trim();
        int slash = t.indexOf('/');
        String addr = slash < 0 ? t : t.substring(0, slash);
        InetAddress ip = literal(addr);
        if (ip == null) {
            throw new IllegalArgumentException("不是 IP 地址：" + text);
        }
        byte[] bytes = ip.getAddress();
        int max = bytes.length * 8;
        int prefix = max;
        if (slash >= 0) {
            String p = t.substring(slash + 1);
            if (!p.matches("\\d{1,3}")) {
                throw new IllegalArgumentException("前缀长度不合法：" + text);
            }
            prefix = Integer.parseInt(p);
            if (prefix > max) {
                throw new IllegalArgumentException("前缀长度超出范围：" + text);
            }
        }
        return new Cidr(bytes, prefix);
    }

    /**
     * 地址是否在网段内；不是 IP 字面量、地址族不同时都返回 false。
     *
     * @param address 地址文本，可为 null
     * @return 在网段内时为 true
     */
    public boolean contains(String address) {
        InetAddress ip = literal(address == null ? "" : address.trim());
        return ip != null && contains(ip);
    }

    /**
     * 地址是否在网段内。
     *
     * @param ip 地址
     * @return 在网段内时为 true；地址族不同时为 false
     */
    public boolean contains(InetAddress ip) {
        byte[] b = ip.getAddress();
        if (b.length != network.length) {
            return false;
        }
        int full = prefix / 8;
        for (int i = 0; i < full; i++) {
            if (b[i] != network[i]) {
                return false;
            }
        }
        int rest = prefix % 8;
        if (rest == 0) {
            return true;
        }
        int mask = (0xFF << (8 - rest)) & 0xFF;
        return (b[full] & mask) == (network[full] & mask);
    }

    /**
     * 把 IP 字面量解析成地址，不做 DNS 解析；IPv4 映射的 IPv6 地址按 IPv4 处理。
     *
     * @param text 地址文本
     * @return 地址；不是 IP 字面量时为 null
     */
    static InetAddress literal(String text) {
        if (!IPV4.matcher(text).matches() && !IPV6.matcher(text).matches()) {
            return null;
        }
        try {
            return InetAddress.ofLiteral(text);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
