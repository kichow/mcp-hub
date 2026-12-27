package com.mcphub.trace;

import com.mcphub.core.GuardPolicy;
import com.mcphub.core.GuardRejectedException;
import com.mcphub.core.QueryTime;
import com.mcphub.core.ResultPage;
import com.mcphub.core.ToolUserException;
import com.mcphub.trace.TraceToolProvider.Operation;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.regex.Pattern;

/** 对外使用同一时间格式。发送请求前先校验范围，避免后端收到任意查询或无界时间窗口。 */
record TraceRequest(Operation op, Instant start, Instant end, String traceId, String service, String endpoint,
                    int minDurationMs, int requested) {
    static final int SEARCH_LIMIT = 200;
    private static final Instant LAST = Instant.ofEpochSecond(0, Long.MAX_VALUE);
    private static final Pattern ID = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9._:-]{0,255}");

    static boolean validId(String value) {
        return ID.matcher(value).matches();
    }

    static TraceRequest of(Operation op, Map<String, Object> args, GuardPolicy policy, int maxHours, Instant now) {
        int limit = ResultPage.requested(args.get("limit"), policy);
        if (op == Operation.GET) {
            if (!(args.get("traceId") instanceof String id) || !validId(id)) {
                throw new ToolUserException("请提供合法的 traceId，最多 256 个字符");
            }
            return new TraceRequest(op, null, null, id, null, null, 0, limit);
        }
        Instant end = QueryTime.parseWithFractionalSeconds(args.get("end"), "end", now, now);
        if (!end.isAfter(Instant.EPOCH) || end.isAfter(LAST)) {
            throw new ToolUserException("end 超出链路查询支持的时间范围");
        }
        Instant start = QueryTime.parseWithFractionalSeconds(args.get("start"), "start", now, end.minusSeconds(900));
        // 两个后端按秒查询。Tempo 会把 start=0 解释为未指定时间，可能改查近期数据。
        if (start.getEpochSecond() <= 0 || start.getEpochSecond() >= end.getEpochSecond() || start.isAfter(now)) {
            throw new ToolUserException("start 的 Unix 秒数必须为正、早于 end 且不能在未来");
        }
        if (Duration.between(start, end).compareTo(Duration.ofHours(maxHours)) > 0) {
            throw new GuardRejectedException("TRACE_TIME_RANGE", "请将起止时间跨度缩小到 " + maxHours + " 小时以内");
        }
        String service = filter(args, "service");
        String endpoint = filter(args, "endpoint");
        if (endpoint != null && service == null) {
            throw new ToolUserException("按 endpoint 查询时必须指定 service");
        }
        int duration = op == Operation.SLOW_QUERIES ? 1000 : 0;
        if (args.containsKey("minDurationMs")) {
            Object raw = args.get("minDurationMs");
            if (!(raw instanceof Number || raw instanceof String) || !raw.toString().matches("[1-9][0-9]{0,9}")
                    || Long.parseLong(raw.toString()) > Integer.MAX_VALUE) {
                throw new ToolUserException("minDurationMs 必须为 1 到 2147483647 的整数");
            }
            duration = Integer.parseInt(raw.toString());
        }
        return new TraceRequest(op, start, end, null, service, endpoint, duration, limit);
    }

    private static String filter(Map<String, Object> args, String key) {
        if (!args.containsKey(key)) {
            return null;
        }
        if (!(args.get(key) instanceof String text) || text.isBlank() || text.length() > 512
                || text.chars().anyMatch(Character::isISOControl)
                || text.codePoints().anyMatch(c -> c >= 0xd800 && c <= 0xdfff)) {
            throw new ToolUserException(key + " 必须为非空文本，最多 512 个字符，不能包含控制字符");
        }
        return text;
    }
}
