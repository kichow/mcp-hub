package com.mcphub.server.admin;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Base64;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 后台页面的缓存策略：
 * <ul>
 *   <li>入口页 index.html 每次都向服务器确认，校验值用按内容计算的 ETag，不用 Last-Modified
 *       （jar 里的文件时间不可靠，升级后可能仍判为未修改，浏览器拿旧入口页去请求已不存在的带哈希资源，造成白屏）。</li>
 *   <li>带哈希的 /admin/assets/** 内容不会变，缓存一年并标记 immutable。</li>
 * </ul>
 */
@Configuration
public class AdminResourceConfig implements WebMvcConfigurer {

    // 带哈希资源的缓存时长
    private static final Duration ASSET_MAX_AGE = Duration.ofDays(365);

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        registry.addResourceHandler("/admin/index.html")
                .addResourceLocations("classpath:/static/")
                .setCacheControl(CacheControl.noCache())
                .setUseLastModified(false)
                .setEtagGenerator(AdminResourceConfig::contentEtag);
        registry.addResourceHandler("/admin/assets/**")
                .addResourceLocations("classpath:/static/admin/assets/")
                .setCacheControl(CacheControl.maxAge(ASSET_MAX_AGE).cachePublic().immutable());
    }

    /**
     * 按内容计算的 ETag：SHA-256 的 base64url 前 22 个字符。
     *
     * @param resource 资源
     * @return ETag 值（不带引号，由框架补上）
     */
    static String contentEtag(Resource resource) {
        try (InputStream in = resource.getInputStream()) {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(in.readAllBytes());
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest).substring(0, 22);
        } catch (IOException e) {
            throw new UncheckedIOException("读取后台入口页失败", e);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("缺少 SHA-256 算法", e);
        }
    }
}
