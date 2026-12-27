package com.mcphub.xxljob;

import com.mcphub.core.GuardRejectedException;
import com.mcphub.core.QueryTime;
import com.mcphub.core.ToolUserException;
import com.mcphub.xxljob.XxlJobConnector.Settings;
import com.mcphub.xxljob.XxlJobToolProvider.Operation;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;

/** SQL 的结构只取决于固定操作和选项。所有筛选值、授权前缀和条数都走预编译参数。 */
record JobQuery(String sql, List<Object> bindings, boolean includeMessage) {
    private static final String MATCH_PREFIX = "LOCATE(CAST(? AS BINARY),CAST(g.app_name AS BINARY))=1";
    private static final String TIME_FILTER = "l.trigger_time >= ? AND l.trigger_time < ?";
    private static final Instant LAST = Instant.parse("9999-12-30T00:00:00Z");

    static JobQuery build(JobSchema schema, Settings settings, Operation op, Map<String, Object> args,
                          Set<String> mine, int limit) {
        boolean message = flag(args, "includeMessage");
        if (message && !settings.allowMessage()) {
            throw new GuardRejectedException("XXLJOB_HANDLE_MESSAGE", "该数据源未开启执行结果消息，请省略 includeMessage");
        }
        var filters = new ArrayList<String>();
        var values = new ArrayList<Object>();
        String app = text(args, "appName", 64);
        // 两层范围都要生效，前缀大小写敏感，点、百分号和下划线没有通配含义。
        scope(filters, values, settings.prefixes(), app);
        scope(filters, values, mine, app);
        if (app != null) {
            filters.add("CAST(g.app_name AS BINARY)=CAST(? AS BINARY)");
            values.add(app);
        }
        if (args.containsKey("groupId")) {
            filters.add("g.id=?");
            values.add(id(args, "groupId", Integer.MAX_VALUE));
        }
        if (op == Operation.GET_JOB || args.containsKey("jobId")) {
            filters.add(op == Operation.GET_JOB ? "j.id=?" : "l.job_id=?");
            values.add(id(args, "jobId", Integer.MAX_VALUE));
        }
        if (op == Operation.GET_LOG) {
            filters.add("l.id=?");
            values.add(id(args, "logId", Long.MAX_VALUE));
        }
        if (op == Operation.LIST_JOBS) {
            String keyword = text(args, "keyword", 255);
            if (keyword != null) {
                filters.add("(LOCATE(?," + schema.jobName() + ")>0 OR LOCATE(?,j.executor_handler)>0)");
                values.add(keyword);
                values.add(keyword);
            }
            if (args.containsKey("enabled")) {
                filters.add("j.trigger_status=?");
                values.add(flag(args, "enabled") ? 1 : 0);
            }
        }
        if (op.timeRange()) {
            filters.add(range(args, settings, values));
            if (op == Operation.FAILED_JOBS) {
                filters.add(JobSchema.FAILED);
            } else if (args.containsKey("status")) {
                filters.add(switch (text(args, "status", 16)) {
                    case "SUCCESS" -> "l.trigger_code IN (0,200) AND l.handle_code=200";
                    case "FAILED" -> JobSchema.FAILED;
                    case "RUNNING" -> "l.trigger_code=200 AND l.handle_code=0";
                    case "PENDING" -> "l.trigger_code=0 AND l.handle_code=0";
                    default -> throw new ToolUserException("status 仅支持 SUCCESS、FAILED、RUNNING 或 PENDING");
                });
            }
        }
        String tail = switch (op) {
            case LIST_EXECUTORS -> " ORDER BY g.id";
            case LIST_JOBS -> " ORDER BY j.id DESC";
            case LIST_LOGS -> " ORDER BY l.trigger_time DESC,l.id DESC";
            case FAILED_JOBS -> " GROUP BY g.id,g.app_name,l.job_id"
                    + " ORDER BY failure_count DESC,last_failure_time DESC,g.id,l.job_id";
            default -> "";
        };
        String where = filters.isEmpty() ? "" : " WHERE " + String.join(" AND ", filters);
        values.add(op.detail() ? 1 : limit + 1);
        return new JobQuery(schema.select(op, message) + where + tail + " LIMIT ?", List.copyOf(values), message);
    }

    private static void scope(List<String> filters, List<Object> values, Set<String> prefixes, String app) {
        if (prefixes.isEmpty()) {
            return;
        }
        if (prefixes.stream().anyMatch(String::isBlank)
                || (app != null && prefixes.stream().noneMatch(app::startsWith))) {
            throw new GuardRejectedException("XXLJOB_APP_SCOPE", "执行器不在授权的 AppName 前缀范围内");
        }
        filters.add("(" + String.join(" OR ", Collections.nCopies(prefixes.size(), MATCH_PREFIX)) + ")");
        values.addAll(prefixes);
    }

    private static String range(Map<String, Object> args, Settings settings, List<Object> values) {
        Instant now = Instant.now();
        Instant end = QueryTime.parse(args.get("end"), "end", now, now);
        if (end.isBefore(Instant.EPOCH) || end.isAfter(LAST)) {
            throw new ToolUserException("end 超出调度日志支持的时间范围");
        }
        Instant start = QueryTime.parse(args.get("start"), "start", now, end.minusSeconds(3600));
        if (start.isBefore(Instant.EPOCH) || !start.isBefore(end)) {
            throw new ToolUserException("start 不能早于 1970 年且必须早于 end");
        }
        if (Duration.between(start, end).compareTo(Duration.ofHours(settings.maxHours())) > 0) {
            throw new GuardRejectedException("XXLJOB_TIME_RANGE", "调度日志单次查询最多 " + settings.maxHours() + " 小时");
        }
        // DATETIME 不含时区。按每次偏移变化切分，跳过不存在的本地时间。OR 使回拨重叠的日志只计一次。
        var ranges = new StringJoiner(" OR ", "(", ")").add(TIME_FILTER);
        values.add(LocalDateTime.ofInstant(start, settings.zone()).withNano(0));
        var rules = settings.zone().getRules();
        for (var change = rules.nextTransition(start); change != null && !change.getInstant().isAfter(end);
             change = rules.nextTransition(change.getInstant())) {
            values.add(change.getDateTimeBefore());
            values.add(change.getDateTimeAfter());
            ranges.add(TIME_FILTER);
        }
        // 在最后一段的本地时间上加一秒，包含结束秒的所有小数位，直接比较原始索引列。
        values.add(LocalDateTime.ofInstant(end, settings.zone()).withNano(0).plusSeconds(1));
        return ranges.toString();
    }

    private static String text(Map<String, Object> args, String key, int max) {
        if (!args.containsKey(key)) {
            return null;
        }
        if (!(args.get(key) instanceof String s) || s.isBlank() || s.length() > max
                || s.codePoints().anyMatch(c -> Character.isISOControl(c) || (c >= 0xd800 && c <= 0xdfff))) {
            throw new ToolUserException(key + " 应为不含控制字符的非空文本，最长 " + max + " 个字符");
        }
        return s;
    }

    private static long id(Map<String, Object> args, String key, long max) {
        Object raw = args.get(key);
        if ((raw instanceof String || raw instanceof Number) && raw.toString().matches("[1-9][0-9]{0,18}")) {
            try {
                long n = Long.parseLong(raw.toString());
                if (n <= max) {
                    return n;
                }
            } catch (NumberFormatException ignored) {
                // 超出长整数范围，不把原文拼入异常。
            }
        }
        throw new ToolUserException(key + " 应为 1 到 " + max + " 的整数");
    }

    private static boolean flag(Map<String, Object> args, String key) {
        if (args.getOrDefault(key, false) instanceof Boolean b) {
            return b;
        }
        throw new ToolUserException(key + " 必须是布尔值");
    }
}
