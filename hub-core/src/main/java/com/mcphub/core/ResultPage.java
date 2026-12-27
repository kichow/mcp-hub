package com.mcphub.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.json.JsonMapper;

/** 单次查询的结果页。按实际 JSON 字节逐项记账，不反复序列化整个列表。 */
public final class ResultPage {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final List<Object> items = new ArrayList<>();
    private final Map<String, Object> result;
    private final List<String> warnings = new ArrayList<>();
    private final int limit;
    private int remaining;
    private boolean truncated;
    private boolean byteLimitReached;

    public ResultPage(GuardPolicy policy, int requested, Map<String, ?> header) {
        result = new LinkedHashMap<>(header);
        result.put("items", items);
        result.put("truncated", false);
        remaining = policy.maxResultBytes() - jsonBytes(result);
        if (remaining < 0) {
            throw noRoom();
        }
        limit = Math.min(requested, policy.maxRows());
        if (requested > limit) {
            warn("limit 已按数据源上限调整为 " + limit);
        }
    }

    public static int requested(Object raw, GuardPolicy policy) {
        if (raw == null) {
            return policy.defaultRows();
        }
        String s = raw.toString();
        if (!(raw instanceof Number || raw instanceof String) || !s.matches("[1-9][0-9]{0,9}")
                || Long.parseLong(s) > Integer.MAX_VALUE) {
            throw new ToolUserException("limit 必须是正整数");
        }
        return Integer.parseInt(s);
    }

    public int limit() {
        return limit;
    }

    public boolean full() {
        return byteLimitReached || items.size() >= limit;
    }

    /** 与结果页记账一致的 JSON 字节数。可用于预先计算某类结果项的大小下界。 */
    public static int jsonBytes(Object value) {
        return JSON.writeValueAsBytes(value).length;
    }

    /** 用与字节计量相同的紧凑格式输出 MCP 工具结果，避免全局缩进、转义设置改变大小。 */
    public static String jsonText(Object value) {
        return JSON.writeValueAsString(value);
    }

    /** 下一项可用的 JSON 字节数，已预留分隔逗号。达到条数或字节上限时为零。 */
    public int nextItemByteLimit() {
        return full() ? 0 : Math.max(0, remaining - (items.isEmpty() ? 0 : 1));
    }

    /** 返回 false 时当前项没有写入，调用方应停止读取。 */
    public boolean add(Object item) {
        if (full()) {
            truncate();
            return false;
        }
        int available = nextItemByteLimit();
        int cost = jsonBytes(item);
        if (cost > available) {
            if (items.isEmpty()) {
                throw noRoom();
            }
            // 一旦整行放不下就停止跨分区或 Broker 的后续读取。单个字段截短不影响后续行。
            byteLimitReached = true;
            truncate();
            return false;
        }
        remaining = available - cost;
        items.add(item);
        return true;
    }

    /** 流式查询可先按最大游标预留空间，读完后换成实际游标。 */
    public void replace(String key, Object value) {
        if (!result.containsKey(key) || "items".equals(key) || "truncated".equals(key)) {
            throw new IllegalArgumentException("未知的分页字段");
        }
        remaining += jsonBytes(result.get(key)) - jsonBytes(value);
        if (remaining < 0) {
            throw noRoom();
        }
        result.put(key, value);
    }

    public void truncate() {
        truncated = true;
    }

    public void warn(String message) {
        if (!warnings.contains(message)) {
            warnings.add(message);
        }
    }

    public ToolResult finish() {
        if (truncated) {
            result.put("truncated", true);
            warn("结果已按查询或返回上限截断，请缩小查询范围");
        }
        return new ToolResult(result, items.size(), List.copyOf(warnings));
    }

    private static ToolUserException noRoom() {
        return new ToolUserException("单条结果超过返回字节上限，请减少字段或缩短内容");
    }
}
