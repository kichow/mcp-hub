package com.mcphub.server.feishu;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 飞书登录配置。应用 ID、应用密钥、回调地址三项必须同时填或同时不填：都不填表示不启用飞书登录，
 * 只填一部分时启动失败并列出缺的变量名。
 */
@Component
public class FeishuProperties {

    private final String appId;
    private final String appSecret;
    private final String redirectUri;
    private final URI redirect;
    private final String authorizeUrl;
    private final String qrAuthorizeUrl;
    private final String openApiBase;
    private final boolean pkce;
    private final boolean enabled;

    @Autowired
    public FeishuProperties(@Value("${hub.feishu.app-id:}") String appId,
                            @Value("${hub.feishu.app-secret:}") String appSecret,
                            @Value("${hub.feishu.redirect-uri:}") String redirectUri,
                            @Value("${hub.feishu.authorize-url:https://accounts.feishu.cn/open-apis/authen/v1/authorize}")
                            String authorizeUrl,
                            @Value("${hub.feishu.qr-authorize-url:https://passport.feishu.cn/suite/passport/oauth/authorize}")
                            String qrAuthorizeUrl,
                            @Value("${hub.feishu.open-api-base:https://open.feishu.cn}") String openApiBase,
                            @Value("${hub.feishu.pkce:true}") boolean pkce) {
        this.appId = blankToEmpty(appId);
        this.appSecret = blankToEmpty(appSecret);
        this.redirectUri = blankToEmpty(redirectUri);
        this.authorizeUrl = authorizeUrl;
        this.qrAuthorizeUrl = qrAuthorizeUrl;
        this.openApiBase = stripSlash(openApiBase);
        this.pkce = pkce;
        List<String> missing = new ArrayList<>();
        if (this.appId.isEmpty()) {
            missing.add("HUB_FEISHU_APP_ID");
        }
        if (this.appSecret.isEmpty()) {
            missing.add("HUB_FEISHU_APP_SECRET");
        }
        if (this.redirectUri.isEmpty()) {
            missing.add("HUB_FEISHU_REDIRECT_URI");
        }
        // 回调地址必须是绝对地址，启动时解析一次
        URI parsed = null;
        if (!this.redirectUri.isEmpty()) {
            try {
                parsed = URI.create(this.redirectUri);
            } catch (IllegalArgumentException e) {
                throw new IllegalStateException("HUB_FEISHU_REDIRECT_URI 不合法：需要绝对地址", e);
            }
            if (!parsed.isAbsolute() || parsed.getHost() == null) {
                throw new IllegalStateException("HUB_FEISHU_REDIRECT_URI 不合法：需要绝对地址");
            }
        }
        this.redirect = parsed;
        // 全空：不启用；部分为空：配置不完整
        if (missing.size() == 3) {
            this.enabled = false;
        } else if (!missing.isEmpty()) {
            throw new IllegalStateException("飞书登录配置不完整，缺少 " + String.join("、", missing));
        } else {
            this.enabled = true;
        }
    }

    /** @return 三项必填配置都已填写 */
    public boolean enabled() {
        return enabled;
    }

    public String appId() {
        return appId;
    }

    public String appSecret() {
        return appSecret;
    }

    public URI redirectUri() {
        return redirect;
    }

    /** @return 整页跳转用的授权地址（新版） */
    public String authorizeUrl() {
        return authorizeUrl;
    }

    /** @return 二维码 SDK 用的授权地址（旧版，SDK 只接受旧版） */
    public String qrAuthorizeUrl() {
        return qrAuthorizeUrl;
    }

    public String openApiBase() {
        return openApiBase;
    }

    public boolean pkce() {
        return pkce;
    }

    // 不输出密钥
    @Override
    public String toString() {
        return "FeishuProperties[enabled=" + enabled + ", appId=" + appId + ", redirectUri=" + redirectUri + "]";
    }

    private static String blankToEmpty(String s) {
        return s == null ? "" : s.trim();
    }

    private static String stripSlash(String s) {
        return s != null && s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }
}
