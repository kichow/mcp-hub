package com.mcphub.core;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

/** 只接受明确的主机和端口。解析配置时不解析 DNS，也不接受 URI、用户信息或额外客户端参数。 */
public record BrokerAddress(String host, int port) {
    private static final Pattern SERVER = Pattern.compile("([a-zA-Z0-9._-]{1,253}|\\[[a-fA-F0-9:.]{2,45}]):([0-9]{1,5})");

    public static BrokerAddress parse(String value) {
        String error = "地址格式应为 host:port，端口范围 1 至 65535，IPv6 地址需要方括号";
        var match = SERVER.matcher(value.strip());
        if (!match.matches()) {
            throw new IllegalArgumentException(error);
        }
        int port = Integer.parseInt(match.group(2));
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException(error);
        }
        String host = match.group(1);
        if (host.startsWith("[")) {
            host = host.substring(1, host.length() - 1);
            try {
                if (!(InetAddress.ofLiteral(host) instanceof Inet6Address)) {
                    throw new IllegalArgumentException(error);
                }
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(error);
            }
        }
        return new BrokerAddress(host, port);
    }

    public static List<BrokerAddress> parseList(String raw) {
        if (raw == null || raw.length() > 4096) {
            throw new IllegalArgumentException("请填写 host:port 地址，多个地址用逗号分隔，总长不能超过 4096");
        }
        return Arrays.stream(raw.split(",", -1)).map(BrokerAddress::parse).toList();
    }

    public String authority() {
        return (host.contains(":") ? "[" + host + "]" : host) + ":" + port;
    }
}
