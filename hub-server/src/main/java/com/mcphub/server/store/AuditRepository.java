package com.mcphub.server.store;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * 工具调用审计的写入、查询与清理。
 */
@Repository
public class AuditRepository {

    private static final int MAX_STATEMENT = 8000;
    private static final int MAX_ERROR = 1024;
    private static final String COLUMNS = "id, created_at, token_id, user_name, tool, datasource_id, datasource_code, "
            + "env, statement, duration_ms, row_count, outcome, rule, error_message, client_ip, request_id, "
            + "statement_kind, affected_rows, admin_id, admin_name";
    private static final RowMapper<AuditView> ROW = (rs, n) -> new AuditView(rs.getLong("id"),
            Times.readTimestamp(rs, "created_at"), rs.getObject("token_id", Long.class), rs.getString("user_name"),
            rs.getString("tool"), rs.getObject("datasource_id", Long.class), rs.getString("datasource_code"),
            rs.getString("env"), rs.getString("statement"), rs.getInt("duration_ms"),
            rs.getObject("row_count", Integer.class), rs.getString("outcome"), rs.getString("rule"),
            rs.getString("error_message"), rs.getString("client_ip"), rs.getString("request_id"),
            rs.getString("statement_kind"), rs.getObject("affected_rows", Long.class),
            rs.getObject("admin_id", Long.class), rs.getString("admin_name"));

    /** 按批清理的语句：走 created_at 索引，不排序（测试用来检查执行计划）。 */
    public static final String DELETE_BEFORE_SQL = "DELETE FROM hub_audit_log WHERE created_at < ? LIMIT ?";
    /** 审计概况的统计语句：按 created_at 范围计数（测试用来检查执行计划）。 */
    public static final String SUMMARY_SQL = "SELECT COUNT(*) AS total, "
            + "COUNT(CASE WHEN outcome = 'SUCCESS' THEN 1 END) AS success, "
            + "COUNT(CASE WHEN outcome = 'REJECTED' THEN 1 END) AS rejected, "
            + "COUNT(CASE WHEN outcome = 'DENIED' THEN 1 END) AS denied, "
            + "COUNT(CASE WHEN outcome = 'ERROR' THEN 1 END) AS error "
            + "FROM hub_audit_log WHERE created_at >= ? AND created_at < ?";
    private static final String INSERT_COLUMNS = "INSERT INTO hub_audit_log (token_id, user_name, tool, datasource_id, "
            + "datasource_code, env, statement, duration_ms, row_count, outcome, rule, error_message, client_ip, "
            + "request_id, statement_kind, affected_rows, admin_id, admin_name) VALUES ";
    private static final String ROW_PLACEHOLDERS = "(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    private final JdbcClient jdbc;

    public AuditRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 写入一条审计，语句和错误信息超长时截断。
     *
     * @param r 审计记录
     */
    public void insert(AuditRow r) {
        insertBatch(List.of(r));
    }

    /**
     * 一条多行 INSERT 写入一批审计，语句和错误信息超长时截断。
     *
     * @param rows 审计记录，不能为空
     */
    public void insertBatch(List<AuditRow> rows) {
        StringBuilder sql = new StringBuilder(INSERT_COLUMNS);
        List<Object> args = new ArrayList<>(rows.size() * 18);
        for (int i = 0; i < rows.size(); i++) {
            AuditRow r = rows.get(i);
            sql.append(i == 0 ? "" : ", ").append(ROW_PLACEHOLDERS);
            args.addAll(Arrays.asList(r.tokenId(), r.userName(), r.tool(), r.datasourceId(), r.datasourceCode(),
                    r.env(), cut(r.statement(), MAX_STATEMENT), r.durationMs(), r.rowCount(), r.outcome(), r.rule(),
                    cut(r.errorMessage(), MAX_ERROR), r.clientIp(), r.requestId(), r.statementKind(),
                    r.affectedRows(), r.adminId(), r.adminName()));
        }
        jdbc.sql(sql.toString()).params(args).update();
    }

    /**
     * 删除早于截止时间的审计，单次最多删除 batch 条。
     *
     * @param cutoff 截止时间
     * @param batch  单批条数
     * @return 实际删除条数
     */
    public int deleteBefore(Instant cutoff, int batch) {
        return jdbc.sql(DELETE_BEFORE_SQL)
                .params(Timestamp.from(cutoff), batch).update();
    }

    /**
     * 按条件分页查询，按主键倒序。在同一个只读事务里统计总数和读取当前页。
     *
     * @param q 查询条件
     * @return 分页结果
     */
    @Transactional(readOnly = true)
    public Page<AuditView> search(AuditQuery q) {
        StringBuilder where = new StringBuilder(" WHERE 1 = 1");
        List<Object> args = new ArrayList<>();
        // 逐项拼接非空条件，值一律走占位符
        if (q.from() != null) {
            where.append(" AND created_at >= ?");
            args.add(Timestamp.from(q.from()));
        }
        if (q.to() != null) {
            where.append(" AND created_at < ?");
            args.add(Timestamp.from(q.to()));
        }
        if (q.tokenId() != null) {
            where.append(" AND token_id = ?");
            args.add(q.tokenId());
        }
        if (notBlank(q.userName())) {
            where.append(" AND user_name = ?");
            args.add(q.userName());
        }
        if (notBlank(q.datasourceCode())) {
            where.append(" AND datasource_code = ?");
            args.add(q.datasourceCode());
        }
        if (notBlank(q.tool())) {
            where.append(" AND tool = ?");
            args.add(q.tool());
        }
        if (notBlank(q.outcome())) {
            where.append(" AND outcome = ?");
            args.add(q.outcome());
        }
        if (q.writeOnly()) {
            // 写工具的调用都算，被拒、回滚的也在内，另加执行成功的写语句；读工具发来的写语句被拒时不记录语句类型，不在其中
            where.append(" AND (tool = 'sql_execute' OR statement_kind IN ('INSERT', 'UPDATE', 'DELETE'))");
        }
        if (q.adminId() != null) {
            where.append(" AND admin_id = ?");
            args.add(q.adminId());
        }
        if (notBlank(q.requestId())) {
            where.append(" AND request_id = ?");
            args.add(q.requestId());
        }
        if (q.maxId() != null) {
            where.append(" AND id <= ?");
            args.add(q.maxId());
        }
        long total = jdbc.sql("SELECT COUNT(*) FROM hub_audit_log" + where).params(args).query(Long.class).single();
        int size = Math.max(1, q.size());
        int page = Math.max(1, q.page());
        long offset = (long) (page - 1) * size;
        if (offset >= total) {
            return new Page<>(List.of(), total, page, size);
        }
        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add(size);
        pageArgs.add(offset);
        List<AuditView> items = jdbc.sql("SELECT " + COLUMNS + " FROM hub_audit_log" + where
                + " ORDER BY id DESC LIMIT ? OFFSET ?").params(pageArgs).query(ROW).list();
        return new Page<>(items, total, page, size);
    }

    /**
     * 统计时间范围内各结果的调用数，范围与列表查询相同：created_at >= from AND created_at < to。
     *
     * @param from    起始时间（含）
     * @param to      结束时间（不含）
     * @param adminId 只统计调用时关联到这个账号的令牌的调用，为空表示不限
     * @return 概况
     */
    public AuditSummary summary(Instant from, Instant to, Long adminId) {
        String sql = adminId == null ? SUMMARY_SQL : SUMMARY_SQL + " AND admin_id = ?";
        List<Object> args = new ArrayList<>(List.of(Timestamp.from(from), Timestamp.from(to)));
        if (adminId != null) {
            args.add(adminId);
        }
        return jdbc.sql(sql).params(args)
                .query((rs, n) -> new AuditSummary(rs.getLong("total"), rs.getLong("success"),
                        rs.getLong("rejected"), rs.getLong("denied"), rs.getLong("error")))
                .single();
    }

    public Optional<AuditView> findById(long id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM hub_audit_log WHERE id = ?").param(id).query(ROW).optional();
    }

    /**
     * 按主键查询，限定调用时关联的账号。
     *
     * @param id      主键
     * @param adminId 只返回调用时关联到这个账号的记录，为空表示不限
     * @return 审计记录，不存在或不在范围内时为空
     */
    public Optional<AuditView> findById(long id, Long adminId) {
        return findById(id).filter(v -> adminId == null || adminId.equals(v.adminId()));
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }

    private static String cut(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }
}
