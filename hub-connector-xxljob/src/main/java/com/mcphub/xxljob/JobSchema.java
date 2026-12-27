package com.mcphub.xxljob;

import com.mcphub.xxljob.XxlJobToolProvider.Operation;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.Set;

/** 2.x 和 3.x 的名称字段有变动。只在确定的列名中选择，禁止由调用者提供表名或列名。 */
record JobSchema(boolean legacyGroup, boolean legacyJob) {
    private static final String COLUMNS = """
            SELECT TABLE_NAME, COLUMN_NAME FROM information_schema.COLUMNS
            WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME IN ('xxl_job_group','xxl_job_info')
              AND COLUMN_NAME IN ('title','job_desc','name')
            """;
    static final String TRIGGER_FAILED = "l.trigger_code NOT IN (0,200)";
    static final String FAILED = "(" + TRIGGER_FAILED + " OR l.handle_code NOT IN (0,200))";
    private static final String GROUP = "g.id AS group_id, g.app_name, ";
    // 历史日志只关联当次执行器。任务变更执行器后，不能用当前任务的归属替换日志的权限范围。
    private static final String LOG_FROM = " FROM xxl_job_log l JOIN xxl_job_group g ON g.id=l.job_group";

    static JobSchema detect(Connection connection, int timeout) throws SQLException {
        Set<String> names = new HashSet<>();
        try (var stmt = connection.createStatement()) {
            stmt.setQueryTimeout(timeout);
            try (var columns = stmt.executeQuery(COLUMNS)) {
                while (columns.next()) {
                    names.add(columns.getString(1) + "." + columns.getString(2));
                }
            }
        }
        boolean group = !names.contains("xxl_job_group.name");
        boolean job = !names.contains("xxl_job_info.name");
        if ((group && !names.contains("xxl_job_group.title")) || (job && !names.contains("xxl_job_info.job_desc"))) {
            throw new SQLException("未找到调度中心的名称列");
        }
        return new JobSchema(group, job);
    }

    String jobName() {
        return legacyJob ? "j.job_desc" : "j.name";
    }

    String select(Operation op, boolean includeMessage) {
        String fields = switch (op) {
            case LIST_EXECUTORS -> (legacyGroup ? "g.title" : "g.name") + """
                     AS display_name, g.address_type, g.update_time,
                    CASE WHEN TRIM(COALESCE(g.address_list,''))='' THEN 0
                      ELSE 1+LENGTH(g.address_list)-LENGTH(REPLACE(g.address_list,',','')) END AS address_count
                    FROM xxl_job_group g""";
            case LIST_JOBS, GET_JOB -> "j.id AS job_id, " + jobName() + " AS display_name, j.executor_handler,"
                    + " j.schedule_type, j.schedule_conf, j.trigger_status, j.trigger_last_time, j.trigger_next_time"
                    + (op == Operation.GET_JOB ? ", j.glue_type, j.executor_route_strategy, j.executor_block_strategy,"
                    + " j.executor_timeout, j.executor_fail_retry_count, j.misfire_strategy, j.update_time" : "")
                    + " FROM xxl_job_info j JOIN xxl_job_group g ON g.id=j.job_group";
            case LIST_LOGS, GET_LOG -> "l.id AS log_id, l.job_id, l.trigger_time, l.trigger_code, l.handle_time, l.handle_code"
                    + (op == Operation.GET_LOG ? ", l.executor_handler, l.executor_fail_retry_count, l.alarm_status" : "")
                    + (op == Operation.GET_LOG && includeMessage ? ", l.handle_msg" : "") + LOG_FROM;
            case FAILED_JOBS -> "l.job_id, COUNT(*) AS failure_count, SUM(" + TRIGGER_FAILED + ") AS trigger_failures,"
                    + " MAX(l.trigger_time) AS last_failure_time" + LOG_FROM;
        };
        return "SELECT " + GROUP + fields;
    }
}
