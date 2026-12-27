package com.mcphub.prometheus;

import static com.mcphub.core.monitoring.MonitoringParams.add;
import static com.mcphub.core.monitoring.MonitoringParams.required;

import com.mcphub.core.GuardPolicy;
import com.mcphub.core.GuardRejectedException;
import com.mcphub.core.QueryTime;
import com.mcphub.core.ResultPage;
import com.mcphub.core.ToolUserException;
import com.mcphub.core.monitoring.MonitoringParams;
import com.mcphub.prometheus.PrometheusToolProvider.Operation;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.regex.Pattern;

/** 固定查询接口。对表达式只编码，不改写或猜测其租户、环境及选择器。 */
record PrometheusRequest(Operation op, String path, String form, int requested, String label, String step, String filter,
                         long upstreamLimit) {
    private static final int MAX_POINTS_PER_SERIES = 11000;
    // 实测 Prometheus 3.5.1 对更晚的 RFC 3339 时刻会返回回绕后的负时间戳。
    private static final Instant MAX_TIME = Instant.ofEpochSecond(0, Long.MAX_VALUE);
    private static final Pattern UNIT_STEP = Pattern.compile("([1-9][0-9]{0,8})(ms|[smhdw])");

    static PrometheusRequest of(Operation op, Map<String, Object> args, GuardPolicy policy, int maxHours, Instant now) {
        int requested = ResultPage.requested(args.get("limit"), policy);
        if (op == Operation.ALERTS || op == Operation.TARGETS) {
            boolean alerts = op == Operation.ALERTS;
            String key = alerts ? "state" : "health";
            List<String> values = alerts ? PrometheusToolProvider.STATE : PrometheusToolProvider.HEALTH;
            String filter = args.containsKey(key) ? required(args.get(key), key) : null;
            if (filter != null && !values.contains(filter)) {
                throw new ToolUserException(key + " 只支持 " + String.join("、", values));
            }
            return new PrometheusRequest(op, alerts ? "alerts" : "targets?state=active", null, requested, null, null, filter, 0);
        }
        StringJoiner params = new StringJoiner("&");
        String path = op.key();
        String label = null;
        String step = null;
        if (op == Operation.QUERY || op == Operation.QUERY_RANGE) {
            add(params, "query", required(args.get("query"), "query"));
            add(params, "timeout", policy.timeoutSeconds() + "s");
        } else {
            if (op == Operation.LABEL_VALUES) {
                label = MonitoringParams.label(args.get("name"));
                path = "label/" + label + "/values";
            }
            if (op == Operation.SERIES || args.containsKey("match")) {
                MonitoringParams.selectors(params, args);
            }
        }
        // 多取一项判断是否截断；区间查询的上游 limit 以序列计，本地再按所有样本点计。
        long upstream = (long) Math.min(policy.maxRows(), requested) + 1;
        if (op == Operation.QUERY) {
            add(params, "time", timestamp(args, "time", now, now).toString());
        } else {
            Instant end = timestamp(args, "end", now, now);
            Instant start = timestamp(args, "start", now, end.minusSeconds(900));
            if (!start.isBefore(end)) {
                throw new ToolUserException("start 必须早于 end");
            }
            Duration span = Duration.between(start, end);
            if (span.compareTo(Duration.ofHours(maxHours)) > 0) {
                throw new GuardRejectedException("PROMETHEUS_TIME_RANGE", "请将起止时间跨度缩小到 " + maxHours + " 小时以内");
            }
            add(params, "start", start.toString());
            add(params, "end", end.toString());
            if (op == Operation.QUERY_RANGE) {
                // Prometheus 分别把两个端点转换为毫秒，再从起点按步长计算，包含落在网格上的终点。
                long gridMillis = end.toEpochMilli() - start.toEpochMilli();
                long millis = stepMillis(args.get("step"), gridMillis);
                long points = gridMillis / millis + 1;
                if (points > MAX_POINTS_PER_SERIES) {
                    throw new GuardRejectedException("PROMETHEUS_STEPS", "每条序列最多计算 11000 个时间点，请增大 step 或缩短跨度");
                }
                step = millis % 1000 == 0 ? (millis / 1000) + "s" : millis + "ms";
                add(params, "step", step);
                upstream = Math.min(upstream, 20000 / points);
            }
        }
        add(params, "limit", Long.toString(upstream));
        boolean get = op == Operation.LABEL_VALUES;
        return new PrometheusRequest(op, get ? path + "?" + params : path, get ? null : params.toString(),
                requested, label, step, null, upstream);
    }

    private static Instant timestamp(Map<String, Object> args, String key, Instant now, Instant fallback) {
        Instant value = QueryTime.parseWithFractionalSeconds(args.get(key), key, now, fallback);
        if (value.isBefore(Instant.EPOCH) || value.isAfter(MAX_TIME)) {
            throw invalidTime(key);
        }
        return value;
    }

    private static ToolUserException invalidTime(String key) {
        return new ToolUserException(key + " 须在 " + Instant.EPOCH + " 到 " + MAX_TIME + " 之间，精度最多为纳秒");
    }

    private static long stepMillis(Object raw, long span) {
        if (raw == null) {
            return Math.max(1, Math.ceilDiv(span, 60000)) * 1000;
        }
        String value = raw instanceof Number ? raw.toString() : required(raw, "step");
        var unit = UNIT_STEP.matcher(value);
        if (unit.matches()) {
            long factor = switch (unit.group(2)) {
                case "w" -> 604800000;
                case "d" -> 86400000;
                case "h" -> 3600000;
                case "m" -> 60000;
                case "s" -> 1000;
                default -> 1;
            };
            long millis = Long.parseLong(unit.group(1)) * factor;
            if (millis <= Long.MAX_VALUE / 1000000) {
                return millis;
            }
        } else if (value.matches("[0-9]{1,9}(\\.[0-9]{1,3})?")) {
            long millis = new BigDecimal(value).movePointRight(3).longValueExact();
            if (millis > 0) {
                return millis;
            }
        }
        throw new ToolUserException("step 应为正数秒或带单位的步长（如 15s、5m），最小 1ms");
    }

    @Override
    public String toString() {
        return "PrometheusRequest[" + op + ", limit=" + requested + "]";
    }
}
