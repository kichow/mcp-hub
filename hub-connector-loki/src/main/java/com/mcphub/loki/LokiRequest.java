package com.mcphub.loki;

import static com.mcphub.core.monitoring.MonitoringParams.add;
import static com.mcphub.core.monitoring.MonitoringParams.required;

import com.mcphub.core.GuardPolicy;
import com.mcphub.core.GuardRejectedException;
import com.mcphub.core.QueryTime;
import com.mcphub.core.ResultPage;
import com.mcphub.core.ToolUserException;
import com.mcphub.core.monitoring.MonitoringParams;
import com.mcphub.loki.LokiToolProvider.Operation;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;

/** 在发请求前解析参数。同一次查询的相对时间共用一个 now，避免窗口随计算时间漂移。 */
record LokiRequest(Operation operation, String path, int limit, boolean clamped, boolean backward, String label) {

    static LokiRequest of(Operation op, Map<String, Object> args, GuardPolicy policy, int maxHours, Instant now) {
        String path = op.key();
        StringJoiner query = new StringJoiner("&");
        String label = null;
        if (op == Operation.LABEL_VALUES) {
            label = MonitoringParams.label(args.get("name"));
            path = "label/" + label + "/values";
        }
        if (op == Operation.SERIES) {
            MonitoringParams.selectors(query, args);
        } else if (args.get("query") != null || (op != Operation.LABELS && op != Operation.LABEL_VALUES)) {
            add(query, "query", required(args.get("query"), "query"));
        }
        if (op == Operation.INDEX_STATS) {
            path = "index/stats";
        }
        if (op == Operation.QUERY) {
            add(query, "time", nanos(QueryTime.parse(args.get("time"), "time", now, now)));
        } else {
            Instant end = QueryTime.parse(args.get("end"), "end", now, now);
            String endNanos = nanos(end);
            Instant start = QueryTime.parse(args.get("start"), "start", now, end.minusSeconds(3600));
            if (!start.isBefore(end)) {
                throw new ToolUserException("start 必须早于 end");
            }
            if (Duration.between(start, end).compareTo(Duration.ofHours(maxHours)) > 0) {
                throw new GuardRejectedException("LOKI_TIME_RANGE", "请将起止时间跨度缩小到 " + maxHours + " 小时以内");
            }
            add(query, "start", nanos(start));
            add(query, "end", endNanos);
        }

        int requested = ResultPage.requested(args.get("limit"), policy);
        int limit = Math.min(requested, policy.maxRows());
        boolean backward = false;
        if (op == Operation.QUERY_RANGE) {
            String direction = args.get("direction") == null ? "backward" : required(args.get("direction"), "direction");
            if (!direction.equals("forward") && !direction.equals("backward")) {
                throw new ToolUserException("direction 只能为 forward 或 backward");
            }
            backward = direction.equals("backward");
            add(query, "direction", direction);
            add(query, "limit", Integer.toString(limit));
            for (String name : List.of("step", "interval")) {
                Object val = args.get(name);
                if (val != null) {
                    String duration = scalar(val, name);
                    if (!duration.matches("[1-9][0-9]{0,8}(ms|[smhdwy])")
                            && !(duration.matches("[0-9]{1,9}(\\.[0-9]{1,9})?") && Double.parseDouble(duration) > 0)) {
                        throw new ToolUserException(name + " 必须是正数秒或带单位的时间，如 30s、5m");
                    }
                    add(query, name, duration);
                }
            }
        }
        return new LokiRequest(op, path + "?" + query, limit, requested > limit, backward, label);
    }

    private static String scalar(Object raw, String key) {
        return raw instanceof Number n ? n.toString() : required(raw, key);
    }

    private static String nanos(Instant time) {
        try {
            long value = Math.addExact(Math.multiplyExact(time.getEpochSecond(), 1_000_000_000L), time.getNano());
            if (value >= 0) {
                return Long.toString(value);
            }
        } catch (ArithmeticException ignored) {
            // 时间超出 int64 纳秒可表示的范围。
        }
        throw new ToolUserException("Loki 时间须在 1970 年之后且在纳秒时间戳范围内");
    }

    @Override
    public String toString() {
        return "LokiRequest[" + operation + ", limit=" + limit + "]";
    }
}
