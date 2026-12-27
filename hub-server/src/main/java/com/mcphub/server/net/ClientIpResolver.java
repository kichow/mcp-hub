package com.mcphub.server.net;

import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 取客户端 IP：直连地址属于可信代理时才看 X-Forwarded-For，从右往左取第一个不属于可信代理的地址，
 * 整串都可信时取最左边的；直连地址不可信时直接用直连地址。审计、管理员登录和飞书扫码的限流都用它。
 * 可信代理来自 hub.trusted-proxies（逗号分隔的 IP 或 CIDR），格式不对时启动失败。
 */
@Component
public class ClientIpResolver {

    /** 默认可信代理：本机和私有网段，覆盖 Docker 加 nginx 的部署。 */
    public static final String DEFAULT_TRUSTED_PROXIES =
            "127.0.0.0/8,::1/128,10.0.0.0/8,172.16.0.0/12,192.168.0.0/16,fc00::/7";
    // 审计表 client_ip 列的长度，X-Forwarded-For 由代理链给出，超长时截断，避免审计写入失败
    private static final int MAX_CLIENT_IP = 64;

    private final List<Cidr> trusted;

    public ClientIpResolver(@Value("${hub.trusted-proxies:" + DEFAULT_TRUSTED_PROXIES + "}") String trustedProxies) {
        List<Cidr> list = new ArrayList<>();
        for (String part : (trustedProxies == null ? "" : trustedProxies).split(",")) {
            String p = part.trim();
            if (p.isEmpty()) {
                continue;
            }
            try {
                list.add(Cidr.parse(p));
            } catch (IllegalArgumentException e) {
                throw new IllegalStateException("HUB_TRUSTED_PROXIES（hub.trusted-proxies）不合法：" + p
                        + "，需要逗号分隔的 IP 或 CIDR", e);
            }
        }
        this.trusted = List.copyOf(list);
    }

    /**
     * 客户端 IP，超长时截断。
     *
     * @param request 请求
     * @return 客户端 IP
     */
    public String clientIp(HttpServletRequest request) {
        String remote = request.getRemoteAddr();
        String ip = remote;
        String forwarded = request.getHeader("X-Forwarded-For");
        // 只有直连的是可信代理，它转来的 X-Forwarded-For 才可信
        if (trusted(remote) && forwarded != null && !forwarded.isBlank()) {
            ip = fromForwarded(forwarded, remote);
        }
        return ip.length() <= MAX_CLIENT_IP ? ip : ip.substring(0, MAX_CLIENT_IP);
    }

    // X-Forwarded-For 形如「客户端, 代理1, 代理2」：从右往左跳过可信代理，第一个不可信的就是客户端；全都可信时取最左边的
    private String fromForwarded(String forwarded, String remote) {
        String[] parts = forwarded.split(",");
        String leftmost = null;
        for (int i = parts.length - 1; i >= 0; i--) {
            String p = parts[i].trim();
            if (p.isEmpty()) {
                continue;
            }
            if (!trusted(p)) {
                return p;
            }
            leftmost = p;
        }
        return leftmost != null ? leftmost : remote;
    }

    private boolean trusted(String address) {
        for (Cidr c : trusted) {
            if (c.contains(address)) {
                return true;
            }
        }
        return false;
    }
}
