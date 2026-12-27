package com.mcphub.jdbc;

import com.mcphub.core.Args;
import com.mcphub.core.HubTool;
import com.mcphub.core.Schemas;
import com.mcphub.core.ToolInvocation;
import com.mcphub.core.ToolProvider;
import com.mcphub.core.ToolResult;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * 关系库工具组：sql_query、sql_execute、sql_list_tables、sql_describe_table、sql_explain，所有关系库数据源共用。
 */
public final class SqlToolProvider implements ToolProvider {

    // 每个工具描述里共有的使用提示
    private static final String COMMON_HINT = "请先调用 list_datasources 获取可用的数据源编码；SQL 方言取决于数据源类型；"
            + "查询用 sql_query，写操作用 sql_execute；";

    @Override
    public List<HubTool> tools() {
        // sql_query 和 sql_execute 的参数相同
        Map<String, Object> sqlSchema = schema(Map.of("sql", Schemas.str("要执行的 SQL，一次只能一条"),
                "params", Schemas.anyArray("占位符参数，按顺序绑定")), "sql");
        return List.of(
                new Tool("sql_query", COMMON_HINT + "执行一条只读 SQL（SELECT、SHOW、DESCRIBE、EXPLAIN），返回列、行和是否被截断。"
                        + "未写 LIMIT 时自动限制为 200 行；可用 ? 占位符并通过 params 传参。",
                        sqlSchema,
                        inv -> {
                            JdbcHandle h = (JdbcHandle) inv.handle();
                            return result(h.read(Args.requireString(inv.args(), "sql"),
                                    Args.list(inv.args(), "params"), new SqlAccess(inv.permission(), false)));
                        },
                        // 审计记录 SQL 原文
                        args -> String.valueOf(args.get("sql")), true),
                new Tool("sql_execute", COMMON_HINT + "执行一条写语句（INSERT、UPDATE、DELETE），会真正修改数据；"
                        + "需要对应的写权限；返回影响行数。",
                        sqlSchema,
                        inv -> {
                            JdbcHandle h = (JdbcHandle) inv.handle();
                            WriteResult w = h.execute(Args.requireString(inv.args(), "sql"),
                                    Args.list(inv.args(), "params"), new SqlAccess(inv.permission(), true));
                            // 行数字段与影响行数一致；影响行数不会超过护栏上限，超出 int 时按最大值记
                            int rows = (int) Math.min(w.affectedRows(), Integer.MAX_VALUE);
                            return new ToolResult(Map.of("affectedRows", w.affectedRows()), rows, w.warnings(),
                                    w.kind().keyword(), w.affectedRows());
                        },
                        // 审计记录 SQL 原文
                        args -> String.valueOf(args.get("sql")), false),
                new Tool("sql_list_tables", COMMON_HINT + "列出库里的表名和表注释。",
                        schema(Map.of("schema", Schemas.str("库名，不填用数据源的默认库"),
                                "pattern", Schemas.str("表名的 LIKE 模式，如 user%，不填列出全部"))),
                        inv -> {
                            JdbcHandle h = (JdbcHandle) inv.handle();
                            return result(h.listTables(Args.optString(inv.args(), "schema").orElse(null),
                                    Args.optString(inv.args(), "pattern").orElse(null), inv.permission()));
                        }, null, true),
                new Tool("sql_describe_table", COMMON_HINT + "返回一张表的字段、类型、注释和索引。",
                        schema(Map.of("table", Schemas.str("表名，可写成 库名.表名")), "table"),
                        inv -> {
                            JdbcHandle h = (JdbcHandle) inv.handle();
                            TableDescription d = h.describe(Args.requireString(inv.args(), "table"),
                                    inv.permission());
                            return new ToolResult(d, d.columns().rows().size(), d.indexes().warnings());
                        }, null, true),
                new Tool("sql_explain", COMMON_HINT + "返回一条查询语句的执行计划，用来确认是否走索引。",
                        schema(Map.of("sql", Schemas.str("要解释的查询语句")), "sql"),
                        inv -> {
                            JdbcHandle h = (JdbcHandle) inv.handle();
                            return result(h.explainRead(Args.requireString(inv.args(), "sql"), inv.permission()));
                        }, null, true));
    }

    // 所有工具都带数据源参数
    private static Map<String, Object> schema(Map<String, Object> props, String... required) {
        Map<String, Object> all = new LinkedHashMap<>();
        all.put("datasource", Schemas.str("数据源编码"));
        all.putAll(props);
        String[] req = new String[required.length + 1];
        req[0] = "datasource";
        System.arraycopy(required, 0, req, 1, required.length);
        return Schemas.object(all, req);
    }

    // 查询结果转工具结果，行数和警告取自结果
    private static ToolResult result(QueryResult r) {
        return new ToolResult(r, r.rows().size(), r.warnings());
    }

    // 读语句的结果转工具结果，另外带上语句类型记进审计
    private static ToolResult result(ReadResult r) {
        QueryResult q = r.result();
        return new ToolResult(q, q.rows().size(), q.warnings(), r.kind().keyword(), null);
    }

    // 一个 sql 工具：调用逻辑由函数给出，audit 为 null 时用默认的参数 JSON；readOnly 为 false 表示会修改数据
    private record Tool(String name, String description, Map<String, Object> inputSchema,
                        Function<ToolInvocation, ToolResult> body, Function<Map<String, Object>, String> audit,
                        boolean readOnly)
            implements HubTool {

        @Override
        public String toolGroup() {
            return "sql";
        }

        @Override
        public String auditText(Map<String, Object> args) {
            return audit == null ? HubTool.super.auditText(args) : audit.apply(args);
        }

        @Override
        public ToolResult call(ToolInvocation inv) {
            return body.apply(inv);
        }
    }
}
