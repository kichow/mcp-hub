package com.mcphub.core.monitoring;

import com.mcphub.core.Args;
import com.mcphub.core.ToolUserException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.regex.Pattern;

/** 查询网关共用的参数编码、标签路径校验及审计字段白名单。 */
public final class MonitoringParams {
    public static final int MAX_MATCH = 10;
    private static final int MAX_ENCODED_LENGTH = 16 * 1024;
    private static final Pattern LABEL = Pattern.compile("[a-zA-Z_][a-zA-Z_0-9]{0,255}");

    private MonitoringParams() {}

    public static void add(StringJoiner out, String key, String value) {
        out.add(URLEncoder.encode(key, StandardCharsets.UTF_8) + "=" + URLEncoder.encode(value, StandardCharsets.UTF_8));
        if (out.length() > MAX_ENCODED_LENGTH) {
            throw new ToolUserException("查询参数编码后超过 16 KB，请缩短查询条件");
        }
    }

    public static String required(Object raw, String key) {
        if (!(raw instanceof String s) || s.isBlank() || s.indexOf('\0') >= 0) {
            throw new ToolUserException("参数 " + key + " 必须为非空字符串");
        }
        return s.strip();
    }

    public static String label(Object raw) {
        String value = required(raw, "name");
        if (!LABEL.matcher(value).matches()) {
            throw new ToolUserException("标签名须以字母或下划线开头，仅含字母、数字、下划线，最多 256 个字符");
        }
        return value;
    }

    public static void selectors(StringJoiner out, Map<String, Object> args) {
        List<Object> match = Args.list(args, "match");
        if (match.isEmpty() || match.size() > MAX_MATCH) {
            throw new ToolUserException("match 须包含 1 至 " + MAX_MATCH + " 个选择器");
        }
        for (Object selector : match) {
            add(out, "match[]", required(selector, "match"));
        }
    }

    private static Map<String, Object> auditScalars(Map<String, Object> args, List<String> keys) {
        Map<String, Object> safe = new LinkedHashMap<>();
        for (String key : keys) {
            Object v = args.get(key);
            if (v instanceof Number || (v instanceof String s && s.matches("[0-9T:.+Zsmhdw-]{1,40}|now(-[0-9]{1,8}[smhdw])?"))) {
                safe.put(key, v);
            }
        }
        return safe;
    }

    /** 链路和任务审计只保留时间范围、条数及一个类型匹配的选项。 */
    public static Map<String, Object> auditRange(Map<String, Object> args, String option, Class<?> type) {
        var safe = auditScalars(args, List.of("start", "end", "limit"));
        Object value = args.get(option);
        if (type.isInstance(value)) {
            safe.put(option, value);
        }
        return safe;
    }

    public static Map<String, Object> audit(Map<String, Object> args) {
        var safe = auditScalars(args, List.of("start", "end", "time", "limit", "step", "interval"));
        if (args.get("query") instanceof String query) {
            safe.put("queryChars", query.length());
        }
        if (args.get("match") instanceof List<?> match) {
            safe.put("selectorCount", match.size());
        }
        return safe;
    }
}
