package com.mcphub.core;

import java.util.List;
import java.util.regex.Pattern;

/**
 * 日志、指标标签和消息中识别出的凭据一律隐藏。先检查完整内容，避免只遮住含空格、引号或换行的凭据的一部分。
 */
public final class SensitiveText {

    public static final String HIDDEN = "******";
    private static final String CREDENTIAL = "password|passwd|pwd|secret|token|api[-_]?key|access[-_]?key|"
            + "private[-_]?key|authorization|cookie|session[-_]?id|credential";
    private static final Pattern KEY = Pattern.compile(CREDENTIAL, Pattern.CASE_INSENSITIVE);
    private static final Pattern SENSITIVE = Pattern.compile(
            "(?i)(?:" + CREDENTIAL + ")[\\w.-]{0,40}+[\"'\\\\]*+\\s*+[:=]"
                    + "|\\b(?:bearer|basic)\\s++[\\w.+/=-]++"
                    + "|://[^\\s/@]++@|-----BEGIN (?:RSA |EC |OPENSSH |ENCRYPTED |DSA )?PRIVATE KEY-----"
                    + "|\\beyJ[\\w-]++\\.eyJ[\\w-]++\\.[\\w-]++");
    private final Masker masker;

    public SensitiveText(GuardPolicy policy) {
        masker = new Masker(policy.masking() ? policy.maskRules() : List.of());
    }

    private boolean sensitiveName(String name) {
        return name != null && KEY.matcher(name).find();
    }

    /** 对象或数组命中字段脱敏规则时整体遮盖，不将其作为手机号等单值处理。 */
    public boolean hideContainer(String name) {
        return sensitiveName(name) || masker.strategyFor(name) != null;
    }

    public String clean(String name, String value) {
        if (sensitiveName(name) || SENSITIVE.matcher(value).find()) {
            return HIDDEN;
        }
        return name == null ? value : (String) masker.mask(name, value);
    }
}
