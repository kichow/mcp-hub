package com.mcphub.server.admin;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * 管理员密码规则，启动时校验初始密码和修改密码共用。
 */
final class AdminPasswordPolicy {

    // 最短长度，按 Unicode 码点计
    static final int MIN_CHARS = 12;
    // bcrypt 只使用前 72 字节，更长的密码会被拒绝
    static final int MAX_BYTES = 72;
    // .env.example 里示例密码的前缀，不区分大小写
    static final String EXAMPLE_PREFIX = "change-me";
    // 完整规则说明，用于提示
    static final String RULES = "密码至少 " + MIN_CHARS + " 个字符，不超过 " + MAX_BYTES + " 字节（UTF-8，一个汉字占 3 字节，约 "
            + MAX_BYTES / 3 + " 个汉字），不能全是空白，不能以 " + EXAMPLE_PREFIX + " 开头（不区分大小写）";

    private AdminPasswordPolicy() {
    }

    /**
     * 检查密码是否符合规则。
     *
     * @param password 密码，不为 null
     * @return 不符合的那条规则的说明，符合时为 null
     */
    static String violation(String password) {
        if (password.isBlank()) {
            return "不能全是空白";
        }
        if (password.toLowerCase(Locale.ROOT).startsWith(EXAMPLE_PREFIX)) {
            return "仍是示例密码（" + EXAMPLE_PREFIX + " 开头）";
        }
        if (password.codePointCount(0, password.length()) < MIN_CHARS) {
            return "太短，至少 " + MIN_CHARS + " 个字符";
        }
        if (password.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
            return "超过 " + MAX_BYTES + " 字节（UTF-8，一个汉字占 3 字节），bcrypt 无法处理";
        }
        return null;
    }

    /**
     * 是否超过 bcrypt 能处理的长度。
     *
     * @param password 密码
     * @return 超过 72 字节时为 true
     */
    static boolean tooLong(String password) {
        return password.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES;
    }
}
