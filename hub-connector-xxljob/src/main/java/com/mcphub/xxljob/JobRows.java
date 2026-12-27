package com.mcphub.xxljob;

import com.mcphub.core.MessagePayload;
import com.mcphub.core.ResultPage;
import com.mcphub.xxljob.XxlJobToolProvider.Operation;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Map;

/** 只输出明确选取的字段。DATETIME 按调度中心时区解释，调度计划的毫秒时间戳直接转 UTC。 */
record JobRows(ZoneId zone, ResultPage page, MessagePayload safe) {
    Map<String, Object> read(ResultSet rs, Operation op, boolean includeMessage) throws SQLException {
        var row = new LinkedHashMap<String, Object>();
        row.put("groupId", rs.getInt("group_id"));
        row.put("appName", safe.field("appName", rs.getString("app_name")));
        if (op != Operation.LIST_EXECUTORS) {
            row.put("jobId", rs.getInt("job_id"));
        }
        switch (op) {
            case LIST_EXECUTORS -> {
                row.put("name", safe.field("name", rs.getString("display_name")));
                row.put("registrationMode", rs.getInt("address_type") == 0 ? "AUTO" : "MANUAL");
                row.put("addressCount", rs.getInt("address_count"));
                row.put("updatedAt", time(rs, "update_time").instant());
            }
            case LIST_JOBS, GET_JOB -> {
                row.put("name", safe.field("name", rs.getString("display_name")));
                row.put("handler", safe.field("handler", rs.getString("executor_handler")));
                row.put("enabled", rs.getInt("trigger_status") == 1);
                row.put("scheduleType", safe.field("scheduleType", rs.getString("schedule_type")));
                row.put("scheduleConf", safe.field("scheduleConf", rs.getString("schedule_conf")));
                row.put("lastTriggerTime", epoch(rs.getLong("trigger_last_time")));
                row.put("nextTriggerTime", epoch(rs.getLong("trigger_next_time")));
                if (op == Operation.GET_JOB) {
                    row.put("glueType", safe.field("glueType", rs.getString("glue_type")));
                    row.put("routeStrategy", safe.field("routeStrategy", rs.getString("executor_route_strategy")));
                    row.put("blockStrategy", safe.field("blockStrategy", rs.getString("executor_block_strategy")));
                    row.put("misfireStrategy", safe.field("misfireStrategy", rs.getString("misfire_strategy")));
                    row.put("timeoutSeconds", rs.getInt("executor_timeout"));
                    row.put("failRetryCount", rs.getInt("executor_fail_retry_count"));
                    row.put("updatedAt", time(rs, "update_time").instant());
                }
            }
            case LIST_LOGS, GET_LOG -> {
                row.put("logId", rs.getString("log_id"));
                var begin = time(rs, "trigger_time");
                var finish = time(rs, "handle_time");
                row.put("triggerTime", begin.instant());
                row.put("handleTime", finish.instant());
                row.put("elapsedMs", begin.elapsedUntil(finish));
                int trigger = rs.getInt("trigger_code");
                int handle = rs.getInt("handle_code");
                row.put("triggerCode", trigger);
                row.put("handleCode", handle);
                if (failed(trigger) || failed(handle)) {
                    row.put("status", "FAILED");
                    row.put("failureStage", failed(trigger) ? "TRIGGER" : "HANDLE");
                } else {
                    row.put("status", handle == 200 ? "SUCCESS" : trigger == 200 ? "RUNNING" : "PENDING");
                }
                if (op == Operation.GET_LOG) {
                    row.put("handler", safe.field("handler", rs.getString("executor_handler")));
                    row.put("failRetryCount", rs.getInt("executor_fail_retry_count"));
                    row.put("alarmStatus", rs.getInt("alarm_status"));
                    if (includeMessage) {
                        String msg = rs.getString("handle_msg");
                        row.put("handleMessage", msg == null ? null : safe.decode(msg.getBytes(StandardCharsets.UTF_8)));
                    }
                }
            }
            case FAILED_JOBS -> {
                long count = rs.getLong("failure_count");
                long dispatch = rs.getLong("trigger_failures");
                row.put("failureCount", count);
                row.put("triggerFailures", dispatch);
                row.put("handleFailures", count - dispatch);
                row.put("lastFailureTime", time(rs, "last_failure_time").instant());
            }
        }
        return row;
    }

    private static boolean failed(int code) {
        return code != 0 && code != 200;
    }

    private static String epoch(long epochMillis) {
        return epochMillis > 0 ? Instant.ofEpochMilli(epochMillis).toString() : null;
    }

    private record LogTime(Instant instant, boolean exact) {
        Long elapsedUntil(LogTime end) {
            return !exact || !end.exact || end.instant.isBefore(instant) ? null
                    : Duration.between(instant, end.instant).toMillis();
        }
    }

    private LogTime time(ResultSet rs, String column) throws SQLException {
        var value = rs.getObject(column, LocalDateTime.class);
        if (value == null) {
            return new LogTime(null, false);
        }
        boolean exact = zone.getRules().getTransition(value) == null;
        if (!exact) {
            page.warn("调度库的本地时间处于时区切换时段，UTC 时间为估算值，无法确定的耗时已省略");
        }
        return new LogTime(value.atZone(zone).toInstant(), exact);
    }
}
