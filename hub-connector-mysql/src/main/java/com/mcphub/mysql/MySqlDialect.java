package com.mcphub.mysql;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.ast.SQLExpr;
import com.alibaba.druid.sql.ast.SQLObject;
import com.alibaba.druid.sql.ast.SQLPivot;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.SQLUnpivot;
import com.alibaba.druid.sql.ast.expr.SQLCharExpr;
import com.alibaba.druid.sql.ast.statement.SQLShowColumnsStatement;
import com.alibaba.druid.sql.ast.statement.SQLShowCreateTableStatement;
import com.alibaba.druid.sql.ast.statement.SQLShowDatabasesStatement;
import com.alibaba.druid.sql.ast.statement.SQLShowIndexesStatement;
import com.alibaba.druid.sql.ast.statement.SQLShowTablesStatement;
import com.alibaba.druid.sql.ast.statement.SQLShowVariantsStatement;
import com.alibaba.druid.sql.dialect.mysql.ast.statement.MySqlExplainStatement;
import com.alibaba.druid.sql.dialect.mysql.ast.statement.MySqlSelectQueryBlock;
import com.alibaba.druid.sql.dialect.mysql.ast.statement.MySqlShowStatusStatement;
import com.alibaba.druid.sql.dialect.mysql.ast.statement.MySqlShowTableStatusStatement;
import com.alibaba.druid.sql.dialect.mysql.visitor.MySqlASTVisitorAdapter;
import com.alibaba.druid.sql.visitor.SQLASTVisitor;
import com.mcphub.core.DatasourceDef;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.ToolUserException;
import com.mcphub.jdbc.ColumnRead;
import com.mcphub.jdbc.FullScan;
import com.mcphub.jdbc.JdbcAddress;
import com.mcphub.jdbc.SchemaScope;
import com.mcphub.jdbc.SqlDialect;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLTransientException;
import java.sql.Statement;
import java.sql.Types;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

public class MySqlDialect implements SqlDialect {

    // MySQL 默认端口
    private static final String DEFAULT_PORT = "3306";

    // 系统库，永远拒绝访问
    private static final Set<String> SYSTEM_SCHEMAS = Set.of("mysql", "performance_schema", "sys");

    // information_schema 里带库名列的表（MySQL 8.4），受限时每个库名列都要为空或在可查的库里；
    // FILES 不在这里：InnoDB 数据文件行的库名列为空，库名和表名在文件名、表空间名里
    private static final Map<String, List<String>> METADATA_SCHEMA_COLUMNS = Map.ofEntries(
            Map.entry("check_constraints", List.of("CONSTRAINT_SCHEMA")),
            Map.entry("columns", List.of("TABLE_SCHEMA")),
            Map.entry("columns_extensions", List.of("TABLE_SCHEMA")),
            Map.entry("column_privileges", List.of("TABLE_SCHEMA")),
            Map.entry("column_statistics", List.of("SCHEMA_NAME")),
            Map.entry("events", List.of("EVENT_SCHEMA")),
            Map.entry("key_column_usage", List.of("CONSTRAINT_SCHEMA", "TABLE_SCHEMA", "REFERENCED_TABLE_SCHEMA")),
            Map.entry("parameters", List.of("SPECIFIC_SCHEMA")),
            Map.entry("partitions", List.of("TABLE_SCHEMA")),
            Map.entry("referential_constraints", List.of("CONSTRAINT_SCHEMA", "UNIQUE_CONSTRAINT_SCHEMA")),
            Map.entry("role_column_grants", List.of("TABLE_SCHEMA")),
            Map.entry("role_routine_grants", List.of("SPECIFIC_SCHEMA", "ROUTINE_SCHEMA")),
            Map.entry("role_table_grants", List.of("TABLE_SCHEMA")),
            Map.entry("routines", List.of("ROUTINE_SCHEMA")),
            Map.entry("schemata", List.of("SCHEMA_NAME")),
            Map.entry("schemata_extensions", List.of("SCHEMA_NAME")),
            Map.entry("schema_privileges", List.of("TABLE_SCHEMA")),
            Map.entry("statistics", List.of("TABLE_SCHEMA", "INDEX_SCHEMA")),
            Map.entry("st_geometry_columns", List.of("TABLE_SCHEMA")),
            Map.entry("tables", List.of("TABLE_SCHEMA")),
            Map.entry("tables_extensions", List.of("TABLE_SCHEMA")),
            Map.entry("table_constraints", List.of("CONSTRAINT_SCHEMA", "TABLE_SCHEMA")),
            Map.entry("table_constraints_extensions", List.of("CONSTRAINT_SCHEMA")),
            Map.entry("table_privileges", List.of("TABLE_SCHEMA")),
            Map.entry("triggers", List.of("TRIGGER_SCHEMA", "EVENT_OBJECT_SCHEMA")),
            Map.entry("views", List.of("TABLE_SCHEMA")),
            Map.entry("view_routine_usage", List.of("TABLE_SCHEMA", "SPECIFIC_SCHEMA")),
            Map.entry("view_table_usage", List.of("VIEW_SCHEMA", "TABLE_SCHEMA")));

    // information_schema 里与库无关的表，受限时也原样放行；INNODB_* 等把库名藏在其他列里的表不在这里，受限时拒绝
    private static final Set<String> METADATA_FREE_TABLES = Set.of("character_sets", "collations",
            "collation_character_set_applicability", "engines", "keywords", "plugins", "st_spatial_reference_systems",
            "st_units_of_measure");

    // 元数据库里会暴露其他会话正在执行的语句的表，效果等同被拒绝的 SHOW PROCESSLIST
    private static final Set<String> DENIED_TABLES = Set.of("information_schema.processlist",
            "information_schema.innodb_trx");

    // 函数黑名单：睡眠和压测类会占住连接，读文件会泄露服务器文件，锁和复制等待类会阻塞或影响其他会话
    private static final Set<String> DENIED_FUNCTIONS = Set.of("sleep", "benchmark", "load_file", "get_lock",
            "release_lock", "release_all_locks", "is_free_lock", "is_used_lock", "master_pos_wait", "source_pos_wait",
            "wait_for_executed_gtid_set", "wait_until_sql_thread_after_gtids");

    // EXPLAIN 本身做不了、查询却能执行的错误码
    private static final Set<Integer> UNEXPLAINABLE = Set.of(1345);

    // 样例查询的执行计划里唯一允许的 Extra：只读索引就能取到所需列
    private static final String PLAIN_SAMPLE_EXTRA = "Using index";

    // 取服务端原文的时间类型
    private static final Set<String> TEMPORAL_TYPES = Set.of("DATE", "TIME", "DATETIME", "TIMESTAMP", "YEAR");

    // SHOW 白名单对应的 Druid 1.2.28 语句类：DATABASES/SCHEMAS、TABLES、COLUMNS/FIELDS、INDEX/INDEXES/KEYS、
    // CREATE TABLE、TABLE STATUS、VARIABLES、STATUS
    private static final Set<Class<? extends SQLStatement>> ALLOWED_SHOW = Set.of(SQLShowDatabasesStatement.class,
            SQLShowTablesStatement.class, SQLShowColumnsStatement.class, SQLShowIndexesStatement.class,
            SQLShowCreateTableStatement.class, MySqlShowTableStatusStatement.class, SQLShowVariantsStatement.class,
            MySqlShowStatusStatement.class);

    @Override
    public DbType dbType() {
        return DbType.mysql;
    }

    @Override
    public Set<String> systemSchemas() {
        return SYSTEM_SCHEMAS;
    }

    @Override
    public Set<String> deniedTables() {
        return DENIED_TABLES;
    }

    @Override
    public Map<String, List<String>> metadataSchemaColumns() {
        return METADATA_SCHEMA_COLUMNS;
    }

    @Override
    public Set<String> metadataFreeTables() {
        return METADATA_FREE_TABLES;
    }

    @Override
    public Set<String> deniedFunctions() {
        return DENIED_FUNCTIONS;
    }

    @Override
    public boolean isDeniedVariable(String variable) {
        // 单 @ 用户变量在连接归还后仍存在；@@ 系统变量照常可查。
        return variable.startsWith("@") && !variable.startsWith("@@");
    }

    /**
     * 按语句类精确匹配白名单；另外只允许用 LIKE 字符串过滤，因为 Druid 的访问器不遍历 SHOW 的 WHERE 子句，
     * 其中的子查询和函数调用无法校验。
     */
    @Override
    public boolean isAllowedShow(SQLStatement stmt) {
        // 精确匹配类名，子类不算
        if (stmt == null || !ALLOWED_SHOW.contains(stmt.getClass())) {
            return false;
        }
        // 各语句类的 LIKE、WHERE 取法不同，逐个取出后统一判断；SHOW CREATE TABLE 没有过滤条件
        return switch (stmt) {
            case SQLShowDatabasesStatement s -> plainFilter(s.getLike(), s.getWhere());
            case SQLShowTablesStatement s -> plainFilter(s.getLike(), s.getWhere());
            case SQLShowColumnsStatement s -> plainFilter(s.getLike(), s.getWhere());
            case SQLShowIndexesStatement s -> plainFilter(null, s.getWhere());
            case SQLShowCreateTableStatement s -> s.getLikeMapping() == null;
            case MySqlShowTableStatusStatement s -> plainFilter(s.getLike(), s.getWhere());
            case SQLShowVariantsStatement s -> plainFilter(s.getLike(), s.getWhere());
            case MySqlShowStatusStatement s -> plainFilter(s.getLike(), s.getWhere());
            default -> false;
        };
    }

    @Override
    public String showHelp() {
        return "只允许 SHOW DATABASES、TABLES、COLUMNS、INDEX、CREATE TABLE、TABLE STATUS、VARIABLES、STATUS，"
                + "且只能用 LIKE '...' 过滤";
    }

    /**
     * DESCRIBE 表（含 EXPLAIN 表名的写法）返回表名；EXPLAIN FOR CONNECTION 等会看到别的连接的语句，不算。
     */
    @Override
    public Optional<String> describedTable(SQLStatement stmt) {
        // 带内层语句的是 EXPLAIN 查询，不是查看表结构
        if (stmt instanceof MySqlExplainStatement s && s.getStatement() == null && s.getTableName() != null
                && s.getConnectionId() == null) {
            return Optional.of(s.getTableName().toString());
        }
        return Optional.empty();
    }

    /**
     * SHOW TABLE STATUS 查看 FROM 后的库，没写时查看默认库；其余 MySQL 专有的 SHOW 语句不涉及具体的库。
     */
    @Override
    public Optional<String> showSchema(SQLStatement stmt) {
        if (stmt instanceof MySqlShowTableStatusStatement s) {
            return Optional.of(s.getDatabase() == null ? "" : s.getDatabase().getSimpleName());
        }
        return Optional.empty();
    }

    /**
     * MySQL 专有的语法树节点只接受 MySQL 访问器；MySQL 查询块的 accept 不遍历 WITH、QUALIFY，在这里补上。
     */
    @Override
    public SQLASTVisitor nodeVisitor(Consumer<SQLObject> onEnter) {
        return new MySqlASTVisitorAdapter() {
            @Override
            public void preVisit(SQLObject x) {
                onEnter.accept(x);
                if (x instanceof MySqlSelectQueryBlock block) {
                    if (block.getWith() != null) {
                        block.getWith().accept(this);
                    }
                    if (block.getQualify() != null) {
                        block.getQualify().accept(this);
                    }
                }
            }
        };
    }

    /**
     * MySQL 的打印器会丢掉 PIVOT、UNPIVOT，执行的语句与原文含义不同。
     */
    @Override
    public boolean isDroppedWhenPrinted(SQLObject node) {
        return node instanceof SQLPivot || node instanceof SQLUnpivot;
    }

    /**
     * 判断 SHOW 的过滤条件是否只是 LIKE 字符串。
     *
     * @param like  LIKE 条件
     * @param where WHERE 条件
     * @return 没有 WHERE，且 LIKE 为空或是字符串常量时为 true
     */
    private static boolean plainFilter(SQLExpr like, SQLExpr where) {
        return where == null && (like == null || like instanceof SQLCharExpr);
    }

    @Override
    public boolean supportsPrivilegeCheck() {
        return true;
    }

    /**
     * 用 SHOW GRANTS FOR CURRENT_USER() 查当前账号的授权，有写权限时返回一条警告，列出命中的权限名。
     * 会话里已激活的角色（默认角色，或开启 activate_all_roles_on_login 时的全部角色）的权限会展开列出；
     * 授予了但没有激活的角色，其权限不在输出里，查不到。
     */
    @Override
    public List<String> privilegeWarnings(Connection conn, int timeoutSeconds) throws SQLException {
        List<String> lines = new ArrayList<>();
        try (Statement st = conn.createStatement()) {
            st.setQueryTimeout(timeoutSeconds);
            try (ResultSet rs = st.executeQuery("SHOW GRANTS FOR CURRENT_USER()")) {
                while (rs.next()) {
                    lines.add(rs.getString(1));
                }
            }
        }
        List<String> hits = MySqlGrants.writePrivileges(lines);
        return hits.isEmpty() ? List.of() : List.of(MySqlGrants.warning(hits));
    }

    @Override
    public String listSchemasSql() {
        return "SHOW DATABASES";
    }

    /**
     * MySQL 支持写操作，写语句走单独的可写连接池。
     */
    @Override
    public boolean supportsWrite() {
        return true;
    }

    /**
     * 只读连接池强制 readOnlyPropagatesToServer=true，连接在服务端也是只读事务，经由存储函数等途径的写入同样被挡住；
     * 可写连接池强制为 false，驱动不再向服务端同步只读状态。
     */
    @Override
    public String jdbcUrl(DatasourceDef def, GuardPolicy policy, boolean write) {
        Map<String, String> config = def.config();
        // 主机、端口里夹带的路径和查询串（如 h:3306/other?x=）会改写默认库和连接参数，只接受普通的主机名、IP 和数字端口；
        // 端口未填时用 MySQL 默认端口
        String host = JdbcAddress.host(config);
        String portText = JdbcAddress.port(config, DEFAULT_PORT);
        // 库名与库范围的默认库同源，未配置默认库时 URL 不带库名
        String schema = SchemaScope.fromConfig(config).defaultSchema();
        String path = schema == null ? "" : URLEncoder.encode(schema, StandardCharsets.UTF_8);
        StringBuilder url = new StringBuilder("jdbc:mysql://").append(host).append(':').append(portText)
                .append('/').append(path).append("?connectTimeout=5000&socketTimeout=")
                .append((policy.timeoutSeconds() + 10) * 1000L);
        String extra = JdbcAddress.extraParams(config);
        // 使用者的附加参数在前
        if (extra != null) {
            url.append('&').append(extra);
        }
        // 强制项必须放在最后，驱动对重复参数取最后一个，使用者的附加参数无法覆盖；
        // 服务端游标会让结果集元数据丢失原始列名，按列名脱敏就能被别名绕过，所以强制关闭游标读取；
        // tinyint(1) 不当成布尔（存 5 会变成 true），YEAR 不当成日期（2026 会变成 2026-01-01）；
        // 流式读取前后驱动默认各发一条 SET net_write_timeout，关掉省两次往返，读取期间由服务端默认的写超时兜底
        url.append("&allowMultiQueries=false&allowLoadLocalInfile=false"
                + "&allowLoadLocalInfileInPath=&readOnlyPropagatesToServer=").append(!write)
                .append("&autoDeserialize=false"
                + "&useCursorFetch=false&tinyInt1isBit=false&yearIsDateType=false&netTimeoutForStreamingResults=0");
        // 可写连接池的影响行数固定按匹配行数统计（不是实际改动的行数），最大影响行数的口径不随附加参数变化
        if (write) {
            url.append("&useAffectedRows=false");
        }
        // 逐行读取时驱动在收到第一批数据后就停止计时，由服务端按同一超时中断查询语句；
        // 这一项会覆盖使用者在附加参数里设置的 sessionVariables
        return url.append("&sessionVariables=max_execution_time=").append(policy.timeoutSeconds() * 1000L)
                .toString();
    }

    /**
     * 时间类型取服务端原文：驱动把零日期、月份为 0 的日期转成 Java 类型时会报错，超过 24 小时或为负的 TIME 转出来是错的；
     * BIT(n) 按无符号整数返回，驱动给的是字节数组；长文本（TEXT、JSON）只读开头需要的字符，二进制只数长度。
     * 流式读取时驱动仍会把整行收进内存，这里只避免再把整段内容转成字符串或复制一份字节数组。
     */
    @Override
    public ColumnRead columnRead(int jdbcType, String typeName) {
        String name = typeName == null ? "" : typeName.toUpperCase(Locale.ROOT);
        // 时间类型
        if (TEMPORAL_TYPES.contains(name)) {
            return ColumnRead.STRING;
        }
        // 位串
        if ("BIT".equals(name)) {
            return ColumnRead.UNSIGNED_BITS;
        }
        return switch (jdbcType) {
            // TEXT、MEDIUMTEXT、LONGTEXT、JSON
            case Types.LONGVARCHAR, Types.LONGNVARCHAR, Types.CLOB, Types.NCLOB -> ColumnRead.CHARACTER_STREAM;
            // BINARY、VARBINARY、各种 BLOB
            case Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY, Types.BLOB -> ColumnRead.BINARY_LENGTH;
            default -> ColumnRead.OBJECT;
        };
    }

    @Override
    public Optional<RuntimeException> translate(SQLException e) {
        // 这些 SQL 输入错误和服务端内部错误都可能是 HY000。只按已知错误码给提示，避免回显参数值。
        if (!"HY000".equals(e.getSQLState()) || e instanceof SQLTransientException) {
            return Optional.empty();
        }
        return switch (e.getErrorCode()) {
            case 1525 -> Optional.of(new ToolUserException("SQL 中的值无效，请检查日期、时间等取值和格式"));
            case 3691 -> Optional.of(new ToolUserException("正则表达式的圆括号不匹配"));
            case 3696 -> Optional.of(new ToolUserException("正则表达式缺少右方括号 ]"));
            case 3697 -> Optional.of(new ToolUserException("正则表达式的字符范围无效，请检查范围的起止顺序"));
            default -> Optional.empty();
        };
    }

    /**
     * 1345（ER_VIEW_NO_EXPLAIN）：账号对视图的底层表没有权限，或对视图没有 SHOW VIEW 权限，不能 EXPLAIN，查询本身却能执行。
     * 3012（ER_EXPLAIN_NOT_SUPPORTED）只出现在 EXPLAIN FOR CONNECTION，护栏已拒绝这种写法，不列入；1235 等「不支持」类
     * 错误真正执行时同样会报，按使用者错误处理。
     */
    @Override
    public Set<Integer> unexplainableErrorCodes() {
        return UNEXPLAINABLE;
    }

    /**
     * 流式读取的结果集没读完就关闭时，驱动会把剩余的行全部读完。
     */
    @Override
    public boolean drainsUnreadRowsOnClose() {
        return true;
    }

    @Override
    public int fetchSize() {
        // MySQL 驱动约定 Integer.MIN_VALUE 表示流式逐行读取，否则执行时会把整个结果集读进内存
        return Integer.MIN_VALUE;
    }

    @Override
    public String listTablesSql() {
        return "SELECT table_name AS name, table_type AS type, table_comment AS comment, table_rows AS estimated_rows "
                + "FROM information_schema.tables WHERE table_schema = ? AND table_name LIKE ? ORDER BY table_name";
    }

    @Override
    public String describeColumnsSql() {
        return "SELECT column_name AS name, column_type AS type, is_nullable AS nullable, column_key AS key_type, "
                + "column_default AS default_value, column_comment AS comment FROM information_schema.columns "
                + "WHERE table_schema = ? AND table_name = ? ORDER BY ordinal_position";
    }

    @Override
    public String describeIndexesSql() {
        return "SELECT index_name AS name, non_unique, seq_in_index, column_name, cardinality, "
                + "index_type FROM information_schema.statistics WHERE table_schema = ? AND table_name = ? "
                + "ORDER BY index_name, seq_in_index";
    }

    @Override
    public String tableCommentSql() {
        return "SELECT table_comment FROM information_schema.tables WHERE table_schema = ? AND table_name = ?";
    }

    /**
     * 样例查询也跑 EXPLAIN：表可能是视图，聚合、去重、带条件或排序的视图看起来是单表样例查询，实际要扫完整张表。
     * 只有计划恰好一行、是简单查询、不是派生表，且没有过滤、排序、临时表时，才确认是基表（或可合并的简单视图）的样例查询、
     * 不报全表扫描；确认不了就按普通查询的规则判断。代价是样例查询在开启预检时多一次 EXPLAIN 往返。
     */
    @Override
    public List<FullScan> fullScans(Connection conn, String sql, List<Object> params, long threshold, int timeoutSeconds,
                                    boolean sampleScan) throws SQLException {
        List<PlanRow> plan = new ArrayList<>();
        try (PreparedStatement st = conn.prepareStatement("EXPLAIN " + sql)) {
            // 执行计划查询同样受超时约束
            st.setQueryTimeout(timeoutSeconds);
            // 绑定与实际执行相同的参数
            for (int i = 0; i < params.size(); i++) {
                st.setObject(i + 1, params.get(i));
            }
            try (ResultSet rs = st.executeQuery()) {
                while (rs.next()) {
                    plan.add(new PlanRow(rs.getString("select_type"), rs.getString("table"), rs.getString("type"),
                            rs.getLong("rows"), rs.getString("Extra")));
                }
            }
        }
        // 确认是只读开头几行的样例查询，不按全表扫描拦截
        if (sampleScan && isPlainSampleScan(plan)) {
            return List.of();
        }
        List<FullScan> scans = new ArrayList<>();
        for (PlanRow row : plan) {
            // 只关心全表扫描（ALL）和全索引扫描（index），预估行数达到阈值才算
            if (("ALL".equalsIgnoreCase(row.type()) || "index".equalsIgnoreCase(row.type())) && row.rows() >= threshold) {
                scans.add(new FullScan(row.table(), row.rows()));
            }
        }
        return scans;
    }

    // 执行计划是否就是一张表按顺序读开头几行：只有一行、简单查询、不是派生表，Extra 为空或只是用索引覆盖
    private static boolean isPlainSampleScan(List<PlanRow> plan) {
        if (plan.size() != 1) {
            return false;
        }
        PlanRow row = plan.get(0);
        String extra = row.extra() == null ? "" : row.extra().trim();
        return "SIMPLE".equalsIgnoreCase(row.selectType()) && row.table() != null && !row.table().startsWith("<")
                && (extra.isEmpty() || PLAIN_SAMPLE_EXTRA.equalsIgnoreCase(extra));
    }

    /**
     * 执行计划的一行。
     *
     * @param selectType 查询类型
     * @param table      表名，派生表、UNION 结果形如 &lt;derived2&gt;
     * @param type       访问方式
     * @param rows       预估行数
     * @param extra      附加信息
     */
    private record PlanRow(String selectType, String table, String type, long rows, String extra) {
    }
}
