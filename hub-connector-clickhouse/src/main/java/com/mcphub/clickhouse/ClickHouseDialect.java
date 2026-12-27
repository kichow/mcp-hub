package com.mcphub.clickhouse;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLName;
import com.alibaba.druid.sql.ast.SQLObject;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.expr.SQLCharExpr;
import com.alibaba.druid.sql.ast.expr.SQLIdentifierExpr;
import com.alibaba.druid.sql.ast.statement.SQLDescribeStatement;
import com.alibaba.druid.sql.ast.statement.SQLObjectType;
import com.alibaba.druid.sql.ast.statement.SQLSelectItem;
import com.alibaba.druid.sql.ast.statement.SQLShowDatabasesStatement;
import com.alibaba.druid.sql.ast.statement.SQLShowTablesStatement;
import com.alibaba.druid.sql.visitor.SQLASTVisitor;
import com.alibaba.druid.sql.visitor.SQLASTVisitorAdapter;
import com.clickhouse.client.api.ServerException;
import com.mcphub.core.DatasourceDef;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.ToolUserException;
import com.mcphub.jdbc.FullScan;
import com.mcphub.jdbc.JdbcAddress;
import com.mcphub.jdbc.SchemaScope;
import com.mcphub.jdbc.SqlDialect;
import com.mcphub.jdbc.StatementTimeoutSignal;
import java.net.SocketTimeoutException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/** ClickHouse 的只读查询、元数据与驱动适配。 */
public final class ClickHouseDialect implements SqlDialect {

    private static final Pattern DATABASE = Pattern.compile("[\\p{L}\\p{N}_][\\p{L}\\p{M}\\p{N}_-]*");
    private static final Set<String> SYSTEM = Set.of("system", "information_schema");

    // 表函数另按允许名单检查。这里也拦下可直接在表达式里访问外部资源、字典和服务端配置的调用。
    private static final Set<String> DENIED = Set.of(
            "remote", "remotesecure", "cluster", "clusterallreplicas", "url", "file", "s3", "hdfs",
            "mysql", "postgresql", "mongodb", "jdbc", "odbc", "sqlite", "redis", "executable", "merge",
            "view", "viewifpermitted", "hascolumnintable", "getmacro", "getserversetting", "getserverport",
            "getclienthttpheader", "getclienthttpheaders", "getclientcertificate", "getclientip",
            "addresstoline", "addresstosymbol", "sleep", "sleepeachrow", "throwif");

    @Override
    public DbType dbType() {
        return DbType.clickhouse;
    }

    @Override
    public boolean schemaCaseSensitive() {
        return true;
    }

    @Override
    public Set<String> systemSchemas() {
        return SYSTEM;
    }

    @Override
    public Set<String> deniedTables() {
        return Set.of();
    }

    @Override
    public Set<String> deniedFunctions() {
        return DENIED;
    }

    @Override
    public boolean isDeniedFunction(String name) {
        return name.startsWith("dict") || name.startsWith("joinget") || DENIED.contains(name);
    }

    @Override
    public boolean isDeniedVariable(String variable) {
        return !"?".equals(variable);
    }

    @Override
    public List<SQLStatement> parseStatements(String sql) {
        // Druid 的 ClickHouse 解析器缺少 SHOW 语法。只借用通用 SHOW 节点，再校验子类型和所有参数。
        if (sql.stripLeading().regionMatches(true, 0, "SHOW", 0, 4)) {
            return SQLUtils.parseStatements(sql, DbType.mysql, false);
        }
        return SqlDialect.super.parseStatements(sql);
    }

    @Override
    public SQLASTVisitor nodeVisitor(Consumer<SQLObject> onEnter) {
        return new ClickHouseVisitor(onEnter);
    }

    @Override
    public boolean isAllowedShow(SQLStatement stmt) {
        return switch (stmt) {
            case SQLShowTablesStatement s -> !s.isFull() && !s.isExtended() && s.getWhere() == null
                    && (s.getDatabase() == null || s.getDatabase() instanceof SQLIdentifierExpr)
                    && (s.getFrom() == null || s.getFrom() instanceof SQLIdentifierExpr)
                    && (s.getLike() == null || s.getLike() instanceof SQLCharExpr);
            case SQLShowDatabasesStatement s -> !s.isFull() && !s.isExtra() && !s.isPhysical()
                    && s.getDatabase() == null && s.getWhere() == null
                    && (s.getLike() == null || s.getLike() instanceof SQLCharExpr);
            default -> false;
        };
    }

    @Override
    public String showHelp() {
        return "ClickHouse 只允许 SHOW TABLES 和不限库时的 SHOW DATABASES，可用 LIKE '...' 过滤";
    }

    @Override
    public Optional<String> showSchema(SQLStatement stmt) {
        // SHOW TABLES 的库名由共享护栏处理。
        return Optional.empty();
    }

    @Override
    public Optional<String> describedTable(SQLStatement stmt) {
        if (stmt instanceof SQLDescribeStatement d && d.getObject() != null && d.getColumn() == null
                && !d.isExtended() && !d.isFormatted() && (d.getPartition() == null || d.getPartition().isEmpty())
                && (d.getObjectType() == null || d.getObjectType() == SQLObjectType.TABLE)) {
            return Optional.of(d.getObject().toString());
        }
        return Optional.empty();
    }

    @Override
    public boolean capsSetOperationByMaxRows() {
        // ClickHouse 尾部的 LIMIT 只约束最后一个分支，整个结果集由驱动再限制。
        return true;
    }

    static void validateDatabase(String database) {
        if (database == null || !DATABASE.matcher(database).matches()) {
            throw new IllegalArgumentException("ClickHouse 库名仅支持中文等文字、数字、下划线和非首位的连字符");
        }
        if (SYSTEM.contains(database.toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException("ClickHouse 不允许使用系统库");
        }
    }

    static String endpoint(Map<String, String> config) {
        String host = JdbcAddress.host(config);
        int port = Integer.parseInt(JdbcAddress.port(config, "8123"));
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("端口应在 1 到 65535 之间");
        }
        boolean tls = switch (config.getOrDefault("tls", "false").trim().toLowerCase(Locale.ROOT)) {
            case "true" -> true;
            case "false", "" -> false;
            default -> throw new IllegalArgumentException("启用 HTTPS 只能为 true 或 false");
        };
        SchemaScope scope = SchemaScope.fromConfig(config);
        validateDatabase(scope.defaultSchema());
        if (scope.systemSchemasReadable()) {
            throw new IllegalArgumentException("ClickHouse 不允许开放系统库");
        }
        String database = URLEncoder.encode(scope.defaultSchema(), StandardCharsets.UTF_8);
        // 驱动用 HTTP 头传库名时，非 ASCII 库名可能被省略。同步传入 URL 参数，确保服务端选中同一个库。
        return (tls ? "https" : "http") + "://" + host + ":" + port + "/" + database + "?ssl=" + tls
                + "&clickhouse_setting_database=" + database;
    }

    @Override
    public String jdbcUrl(DatasourceDef def, GuardPolicy policy, boolean write) {
        if (write) {
            throw new IllegalArgumentException("ClickHouse 仅支持只读连接");
        }
        // async 模式下驱动在客户端执行查询超时，不会尝试修改只读账号的 max_execution_time。
        return "jdbc:clickhouse:" + endpoint(def.config())
                + "&clickhouse_setting_readonly=1&async=true&retry=0&compress=false&connection_timeout=3000"
                + "&socket_timeout=" + policy.timeoutSeconds() * 1000L;
    }

    @Override
    public String readConnectionInitSql(DatasourceDef def) {
        // 不能仅依赖 JDBC getSchema() 和 isReadOnly()，它们可能只反映客户端配置。
        String database = SchemaScope.fromConfig(def.config()).defaultSchema();
        validateDatabase(database);
        return "SELECT throwIf(currentDatabase() != '" + database + "' OR getSetting('readonly') != 1, "
                + "'ClickHouse database or readonly setting mismatch')";
    }

    @Override
    public int fetchSize() {
        return 256;
    }

    @Override
    public void checkParameterCount(PreparedStatement statement, int supplied) throws SQLException {
        // 驱动在本地解析占位符，参数过多时直接写入定长数组会抛出越界异常。
        int expected = statement.getParameterMetaData().getParameterCount();
        if (supplied != expected) {
            throw new ToolUserException("SQL 有 " + expected + " 个占位符，params 提供了 " + supplied + " 个参数");
        }
    }

    @Override
    public Object normalizeValue(Object value) throws SQLException {
        return normalizeValue(value, Integer.MAX_VALUE);
    }

    @Override
    public Object normalizeValue(Object value, int maxChars) throws SQLException {
        return ClickHouseValues.normalize(value, maxChars);
    }

    @Override
    public Map<String, Set<String>> aliasSources(SQLStatement stmt) {
        Map<String, Set<String>> sources = new HashMap<>();
        stmt.accept(new SQLASTVisitorAdapter() {
            @Override
            public boolean visit(SQLSelectItem item) {
                if (item.getAlias() != null && item.getExpr() instanceof SQLName column) {
                    sources.computeIfAbsent(SQLUtils.normalize(item.getAlias()), key -> new HashSet<>())
                            .add(SQLUtils.normalize(column.getSimpleName()));
                }
                return true;
            }
        });
        sources.replaceAll((key, names) -> Set.copyOf(names));
        return Map.copyOf(sources);
    }

    @Override
    public String emptyMetadataHint() {
        return "ClickHouse 库名和表名区分大小写，请核对拼写";
    }

    @Override
    public String listSchemasSql() {
        return "SELECT name FROM system.databases ORDER BY name";
    }

    @Override
    public String listTablesSql() {
        return "SELECT name, engine AS type, comment, total_rows AS estimated_rows FROM system.tables "
                + "WHERE database = ? AND name LIKE ? AND is_temporary = 0 ORDER BY name";
    }

    @Override
    public String tableCommentSql() {
        return "SELECT comment FROM system.tables WHERE database = ? AND name = ? AND is_temporary = 0";
    }

    @Override
    public String describeColumnsSql() {
        return "SELECT name, type, comment, default_kind, default_expression, is_in_primary_key, "
                + "is_in_sorting_key, is_in_partition_key FROM system.columns "
                + "WHERE database = ? AND table = ? ORDER BY position";
    }

    @Override
    public String describeIndexesSql() {
        // 仅取目标表的索引，避免读取整段建表语句或暴露引擎连接参数。没有跳数索引时也保留键定义。
        return """
                WITH ? AS target_db, ? AS target_table
                SELECT t.engine AS engine, t.primary_key AS primary_key, t.sorting_key AS sorting_key,
                       t.partition_key AS partition_key, t.sampling_key AS sampling_key,
                       i.name AS index_name, i.type AS index_type, i.expr AS expression, i.granularity AS granularity
                FROM system.tables AS t
                LEFT JOIN (
                    SELECT database, table, name, type, expr, granularity FROM system.data_skipping_indices
                    WHERE database = target_db AND table = target_table
                ) AS i ON t.database = i.database AND t.name = i.table
                WHERE t.database = target_db AND t.name = target_table AND t.is_temporary = 0
                ORDER BY i.name
                """;
    }

    @Override
    public Optional<IndexFallback> indexFallback(SQLException error) {
        // 只有目标业务库 SELECT 权限的账号通常可以查看键定义，但看不到 system.data_skipping_indices。
        return switch (errorCode(error)) {
            case 47, 60, 497 -> Optional.of(new IndexFallback(
                    "SELECT engine, primary_key, sorting_key, partition_key, sampling_key "
                            + "FROM system.tables WHERE database = ? AND name = ? AND is_temporary = 0",
                    "当前账号权限或数据库版本不支持读取跳数索引，仅返回表引擎与键定义"));
            default -> Optional.empty();
        };
    }

    @Override
    public boolean supportsPrecheck() {
        return false;
    }

    @Override
    public List<FullScan> fullScans(Connection conn, String sql, List<Object> params, long threshold,
                                     int timeoutSeconds, boolean sampleScan) {
        return List.of();
    }

    // 异步驱动会把服务端异常包在通用 SQLException 里，原始消息可能含账号、参数和查询片段。
    private static int errorCode(SQLException e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLTimeoutException || cause instanceof SocketTimeoutException
                    || cause instanceof TimeoutException) {
                return ServerException.EXECUTION_TIMEOUT;
            }
            if (cause instanceof ServerException server) {
                return server.getCode();
            }
        }
        return e.getErrorCode();
    }

    @Override
    public Optional<RuntimeException> translate(SQLException e) {
        int code = errorCode(e);
        if (code == ServerException.EXECUTION_TIMEOUT) {
            return Optional.of(new StatementTimeoutSignal());
        }
        String message = switch (code) {
            case 47 -> "列或标识符不存在，请核对大小写";
            case 60, 81 -> "库或表不存在，请核对大小写";
            case 62 -> "SQL 语法错误";
            case 46 -> "函数不存在";
            case 164, 497, 516 -> "账号没有所需的访问权限，请联系管理员";
            case 181 -> "该表引擎不支持 FINAL，请去掉 FINAL 后重试";
            case 241 -> "超出内存限制，请缩小查询范围";
            default -> "查询失败，请检查 SQL、参数类型、账号权限和连接状态";
        };
        return Optional.of(new ToolUserException("ClickHouse " + message + (code > 0 ? "（错误码 " + code + "）" : "")));
    }
}
