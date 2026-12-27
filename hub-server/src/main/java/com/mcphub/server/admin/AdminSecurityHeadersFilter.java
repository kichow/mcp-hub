package com.mcphub.server.admin;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Locale;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UrlPathHelper;

/**
 * 后台页面和管理接口的安全响应头：禁止被嵌入框架、禁止猜测内容类型、跨站时不带 Referer。
 * 排在最前，被其他过滤器直接拒绝的响应（401、403）也带上。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class AdminSecurityHeadersFilter extends OncePerRequestFilter {

    private static final String ADMIN = "/admin";

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = UrlPathHelper.defaultInstance.getPathWithinApplication(request).toLowerCase(Locale.ROOT);
        return !(path.equals(ADMIN) || path.startsWith(ADMIN + "/"));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        response.setHeader("X-Frame-Options", "DENY");
        response.setHeader("Content-Security-Policy", "frame-ancestors 'none'");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Referrer-Policy", "same-origin");
        chain.doFilter(request, response);
    }
}
