package com.mcphub.server;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.Comparator;
import java.util.Map;

/** 处理连接器的诊断信息。凭据有相同前缀时先替换较长的值，避免留下后缀。 */
public final class SecretRedaction {

    private SecretRedaction() {
    }

    public static String scrub(String text, Map<String, String> secrets) {
        String safe = text;
        if (secrets != null && !secrets.isEmpty()) {
            var values = secrets.values().stream().filter(v -> v != null && !v.isBlank())
                    .sorted(Comparator.comparingInt(String::length).reversed()).toList();
            for (String value : values) {
                safe = safe.replace(value, "******");
            }
        }
        return safe;
    }

    /** 先渲染完整异常链，再统一处理根因和关闭资源时附加的异常，不把原始异常交给日志框架。 */
    public static String trace(Throwable error, Map<String, String> secrets) {
        var buffer = new StringWriter();
        try {
            error.printStackTrace(new PrintWriter(buffer));
            return scrub(buffer.toString(), secrets);
        } catch (RuntimeException e) {
            return error.getClass().getName();
        }
    }
}
