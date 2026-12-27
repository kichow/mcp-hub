package com.mcphub.dm;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.ast.SQLExpr;
import com.alibaba.druid.sql.ast.SQLName;
import com.alibaba.druid.sql.ast.SQLObject;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.expr.SQLIdentifierExpr;
import com.alibaba.druid.sql.ast.expr.SQLMethodInvokeExpr;
import com.alibaba.druid.sql.ast.expr.SQLPropertyExpr;
import com.alibaba.druid.sql.ast.statement.SQLExprTableSource;
import com.alibaba.druid.sql.ast.statement.SQLWithSubqueryClause;
import com.alibaba.druid.sql.visitor.SQLASTVisitorAdapter;
import com.mcphub.core.DatasourceDef;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.ToolUserException;
import com.mcphub.jdbc.FullScan;
import com.mcphub.jdbc.JdbcAddress;
import com.mcphub.jdbc.SchemaScope;
import com.mcphub.jdbc.SqlDialect;
import com.mcphub.jdbc.StatementTimeoutSignal;
import com.mcphub.jdbc.UnvisitedChildren;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 达梦 DM8 方言。
 * <p>
 * 解析用 {@link DbType#dm}。Druid 1.2.28 没有达梦专用解析器，{@code DbType.dm} 走通用语法（通用的解析器、词法器、
 * 统计访问器和输出访问器），并不委托给 Oracle 语法。对照恶意输入表：通用语法认得 {@code EXPLAIN SELECT}，
 * 也能把 {@code EXPLAIN DELETE} 判为语句类型不符；Oracle 语法只认 {@code EXPLAIN PLAN FOR}，两者都解析失败，
 * 且 Oracle 统计访问器遍历不到 {@code LATERAL} 子查询里的表（{@code LATERAL (SELECT * FROM V$SESSIONS)} 会被放行）。
 * 通用语法不认得 {@code CONNECT BY}、闪回查询、{@code SAMPLE}、数据库链接等 Oracle 写法，一律按解析失败拒绝。
 * 重新生成的分页写法是 {@code LIMIT n} 和 {@code LIMIT m, n}，两种写法均有 DM8 实库回归用例。
 * <p>
 * 达梦把不加引号的标识符折成大写，护栏比较模式名、表名、函数名时一律去掉引号后忽略大小写。
 * 达梦没有 MySQL 式的 SHOW、DESCRIBE，看表结构走元数据工具；执行计划是文本树，不做预检。
 */
public class DmDialect implements SqlDialect {

    // 系统模式，永远拒绝访问；SYSDBA 是管理员的默认模式，业务数据不该放在那里
    private static final Set<String> SYSTEM_SCHEMAS = Set.of("sys", "sysdba", "sysauditor", "syssso", "ctisys",
            "sysjob", "sysstat");

    // 不论在哪个模式下都拒绝的表名前缀：DBA_ 字典视图能看全库对象
    private static final String DBA_VIEW_PREFIX = "dba_";

    // SYS 模式下的系统字典表（SYSOBJECTS、SYSTEXTS、SYSUSERS 等）有公共同义词，不写模式名也能查到，按名字整体拒绝；
    // 带下划线的业务表（如 sys_user）不受影响
    private static final Pattern SYSTEM_TABLE = Pattern.compile("sys[a-z0-9$#]+");

    // 函数黑名单（精确匹配）：睡眠会占住连接，BFILENAME 能读服务器文件
    private static final Set<String> DENIED_FUNCTIONS = Set.of("sleep", "bfilename");

    // 函数名前缀黑名单：DBMS_ 系统包、SP_ 系统过程、SF_ 系统函数、FILE_ 文件函数、UTL_ 文件和网络包
    private static final List<String> DENIED_FUNCTION_PREFIXES = List.of("dbms_", "sp_", "sf_", "file_", "utl_");

    // 系统包前缀：包里的无参函数可以不写括号调用（如 DBMS_RANDOM.VALUE），带这些前缀的引用一律拒绝
    private static final List<String> DENIED_PACKAGE_PREFIXES = List.of("dbms_", "utl_");

    // 不写括号也会被当成系统函数调用的名字前缀；FILE_ 不在其中，file_name 这类字段太常见
    private static final List<String> DENIED_IDENTIFIER_PREFIXES = List.of("sf_", "sp_");

    // 会推进序列的伪列，取值等同写入
    private static final String NEXTVAL = "nextval";

    // 可以放进连接地址的模式名：ASCII 字母、数字、_、$、#，以字母或 _ 开头，最长 128 个字符
    private static final Pattern PLAIN_SCHEMA = Pattern.compile("[A-Za-z_][A-Za-z0-9_$#]{0,127}");

    // 元数据查询没有结果时的提示
    private static final String EMPTY_METADATA_HINT = "达梦里不加引号的名字是大写，查找时已按大写处理；名字含小写字母时请加双引号，如 \"MySchema\"";

    // 探测连接的语句，达梦的单行查询写 FROM DUAL
    private static final String PING_SQL = "SELECT 1 FROM DUAL";

    // 达梦默认端口
    private static final String DEFAULT_PORT = "5236";

    // 建立连接的超时毫秒数，与驱动默认值相同，使用者可在连接参数里调整
    private static final int CONNECT_TIMEOUT_MS = 5000;

    // 每批从服务端取的行数
    private static final int FETCH_SIZE = 100;

    // 账号可见的表和视图，元数据查询以它为主表；行数估计取自表的统计信息，视图没有；列名避开 NAME、TYPE 等关键字
    private static final String TABLES_AND_VIEWS = "SELECT OWNER, TABLE_NAME AS OBJ_NAME, 'TABLE' AS OBJ_TYPE, "
            + "NUM_ROWS AS OBJ_ROWS FROM ALL_TABLES UNION ALL SELECT OWNER, VIEW_NAME, 'VIEW', NULL FROM ALL_VIEWS";

    // 字典视图公共同义词所在的模式：不写模式名、写 SYS 或 PUBLIC 都能查到
    private static final Set<String> METADATA_OWNERS = Set.of("sys", "public");

    // ALL_ 字典视图：带出账号能看到的所有模式的对象；可查的模式有限制时，没登记过滤列的一律拒绝
    private static final String ALL_VIEW_PREFIX = "all_";

    // V 视图（VSYSOBJECTS 等）：系统字典表的同名视图，与 SYS 字典表一样始终拒绝；带下划线的业务表（如 vsys_config）不受影响
    private static final Pattern SYSTEM_TABLE_VIEW = Pattern.compile("vsys[a-z0-9$#]+");

    // 在 DM8 逐一验证过滤列。ALL_MVIEWS 存模式编号，其余用模式名或用户名。未登记的 ALL_ 视图受限时拒绝。
    private static final Map<String, List<String>> METADATA_SCHEMA_COLUMNS = Map.ofEntries(
            Map.entry("all_tables", List.of("OWNER")),
            Map.entry("all_all_tables", List.of("OWNER")),
            Map.entry("all_views", List.of("OWNER")),
            Map.entry("all_tab_columns", List.of("OWNER")),
            Map.entry("all_tab_cols", List.of("OWNER")),
            Map.entry("all_tab_comments", List.of("OWNER")),
            Map.entry("all_col_comments", List.of("OWNER")),
            Map.entry("all_indexes", List.of("OWNER", "TABLE_OWNER")),
            Map.entry("all_ind_columns", List.of("INDEX_OWNER", "TABLE_OWNER")),
            Map.entry("all_ind_expressions", List.of("INDEX_OWNER", "TABLE_OWNER")),
            Map.entry("all_constraints", List.of("OWNER", "R_OWNER")),
            Map.entry("all_cons_columns", List.of("OWNER")),
            Map.entry("all_objects", List.of("OWNER")),
            Map.entry("all_sequences", List.of("SEQUENCE_OWNER")),
            Map.entry("all_synonyms", List.of("OWNER", "TABLE_OWNER")),
            Map.entry("all_source", List.of("OWNER")),
            Map.entry("all_procedures", List.of("OWNER")),
            Map.entry("all_arguments", List.of("OWNER")),
            Map.entry("all_triggers", List.of("OWNER", "TABLE_OWNER")),
            Map.entry("all_dependencies", List.of("OWNER", "REFERENCED_OWNER")),
            Map.entry("all_users", List.of("USERNAME")),
            Map.entry("all_part_tables", List.of("OWNER")),
            Map.entry("all_tab_partitions", List.of("TABLE_OWNER")),
            Map.entry("all_mviews", List.of("SCHID")),
            Map.entry("all_types", List.of("OWNER")));

    // USER_ 字典视图：只含登录账号名下的对象，没有模式列可以过滤；一个账号可以拥有多个模式，按登录账号过滤挡不住
    // 它名下其他模式，受限时一律拒绝，改用 ALL_ 视图按 OWNER 查。没登记的 USER_ 视图分不出是不是业务表，原样放行
    private static final Set<String> USER_VIEWS = Set.of("user_tables", "user_all_tables", "user_views",
            "user_tab_columns", "user_tab_cols", "user_tab_comments", "user_col_comments", "user_indexes",
            "user_ind_columns", "user_ind_expressions", "user_constraints", "user_cons_columns", "user_objects",
            "user_sequences", "user_synonyms", "user_source", "user_procedures", "user_arguments", "user_triggers",
            "user_dependencies", "user_users", "user_types", "user_mviews", "user_part_tables", "user_tab_partitions",
            "user_tab_privs", "user_col_privs");

    // 过滤字典视图的子查询里的 LIMIT 上限（INT 最大值），只为不让子查询合并到外层，字典视图不会有这么多行
    private static final String METADATA_MATERIALIZE_LIMIT = "2147483647";

    // 语句执行超时，驱动 DBError.EC_RN_STMT_TIMEOUT
    private static final int STATEMENT_TIMEOUT = -7049;
    // DM8 8.1.4.80 在 setQueryTimeout 到期时返回会话请求超时，SQLState 也是 22000。
    private static final int SESSION_REQUEST_TIMEOUT = -608;

    // 驱动给没登记 SQLState 的错误码补的默认值
    private static final String DEFAULT_STATE = "22000";

    // 驱动补默认 SQLState 但核实过只涉及使用者 SQL 的错误码：
    // -2106 无效的表或视图名、-2111 无效的列名（达梦官方 FAQ 和社区）；-5004 单行子查询返回多行（驱动 EC_SRC_MULTI_ROWS）；
    // 驱动 DBError 里明确登记为 22000 的数据类错误（数据转换、精度、字符串长度、类型不匹配等）
    private static final Set<Integer> QUERY_ERROR_CODES = Set.of(-2106, -2111, -5004, -6801, -6149, -6125, -6123,
            -6122, -6120, -6114, -6113, -6111, -6106, -6105, -6101);

    @Override
    public DbType dbType() {
        return DbType.dm;
    }

    @Override
    public Set<String> systemSchemas() {
        return SYSTEM_SCHEMAS;
    }

    @Override
    public Set<String> deniedTables() {
        return Set.of();
    }

    @Override
    public Set<String> deniedFunctions() {
        return DENIED_FUNCTIONS;
    }

    /**
     * 按表名拒绝，不看所在模式：这些名字通过公共同义词在任何模式下都能解析到系统对象。
     */
    @Override
    public boolean isDeniedTable(String schema, String table) {
        // 名字带 $ 的是动态视图一类的系统对象（V$、GV$、V_$、X$ 等），会带出其他会话正在执行的 SQL
        if (table.indexOf('$') >= 0) {
            return true;
        }
        // V 视图（VSYSOBJECTS 等）与同名 SYS 字典表结构、用途相同，同样始终拒绝
        return table.startsWith(DBA_VIEW_PREFIX) || SYSTEM_TABLE.matcher(table).matches()
                || SYSTEM_TABLE_VIEW.matcher(table).matches();
    }

    @Override
    public Map<String, List<String>> metadataSchemaColumns() {
        return METADATA_SCHEMA_COLUMNS;
    }

    @Override
    public SQLExpr metadataSchemaValue(SQLPropertyExpr column, String nullSchema) {
        if ("SCHID".equals(column.getName())) {
            // 内部生成的过滤条件才使用此函数。编号无法解析时不以占位库名放行。
            SQLExpr name = new SQLMethodInvokeExpr("SF_GET_SCHEMA_NAME_BY_ID", null, column);
            return new SQLMethodInvokeExpr("LOWER", null, name);
        }
        return SqlDialect.super.metadataSchemaValue(column, nullSchema);
    }

    /**
     * 字典视图是公共同义词，不写模式名、写 SYS 或 PUBLIC 都能查到：这几种写法下，ALL_ 开头的名字、登记的 USER_ 视图和
     * V 视图都算字典视图。写别的模式名时是那个模式里的表；information_schema 下的表也算，达梦没有登记，受限时拒绝。
     * 已接受的代价：可查的模式有限制时，默认模式里名字以 ALL_ 开头、或与登记的 USER_ 视图同名的业务表也按字典视图处理，
     * 需写成「模式名.表名」；列名、别名以 ALL_ 开头不受影响，但这样开头的函数名会被拒绝。
     */
    @Override
    public boolean isMetadataTable(String schema, String table) {
        if ("information_schema".equals(schema)) {
            return true;
        }
        if (schema != null && !METADATA_OWNERS.contains(schema)) {
            return false;
        }
        return table.startsWith(ALL_VIEW_PREFIX) || USER_VIEWS.contains(table) || SYSTEM_TABLE_VIEW.matcher(table).matches();
    }

    @Override
    public String metadataDeniedHint() {
        return "查表、字段、约束等请用 ALL_TABLES、ALL_TAB_COLUMNS、ALL_CONSTRAINTS 这类 ALL_ 视图，会按你能查的模式过滤";
    }

    @Override
    public String metadataMaterializeLimit() {
        return METADATA_MATERIALIZE_LIMIT;
    }

    /**
     * 名字的每一段（包名、函数名）分别按精确名单和前缀名单判断，DBMS_LOCK.SLEEP 的包名和函数名都会命中。
     */
    @Override
    public boolean isDeniedFunction(String name) {
        for (String part : name.split("\\.")) {
            // 精确名单
            if (DENIED_FUNCTIONS.contains(part)) {
                return true;
            }
            // 前缀名单
            if (DENIED_FUNCTION_PREFIXES.stream().anyMatch(part::startsWith)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 拒绝 NEXTVAL：取序列的下一个值会推进序列；CURRVAL 只读，放行。
     */
    @Override
    public boolean isDeniedPseudoColumn(String name) {
        return NEXTVAL.equals(name);
    }

    /**
     * 达梦允许不写括号调用无参函数：前缀是系统包（DBMS_、UTL_）的引用、名字以 SF_、SP_ 开头的引用一律拒绝。
     * 已接受的代价：名字以 sp_、sf_ 开头的业务字段也会被拒绝（表名和别名不受影响）。
     */
    @Override
    public boolean isDeniedIdentifier(String owner, String name) {
        // 系统包里的成员
        if (owner != null && DENIED_PACKAGE_PREFIXES.stream().anyMatch(owner::startsWith)) {
            return true;
        }
        // 系统函数和系统过程的名字，带不带前缀都算
        return DENIED_IDENTIFIER_PREFIXES.stream().anyMatch(name::startsWith);
    }

    /**
     * 达梦的 WITH 里一个 CTE 只能看到排在它前面的 CTE，而 Druid 把同名的表都当成 CTE 引用；为免系统视图被同名 CTE
     * 遮住而漏查，表名位置上的每个名字以及每个 CTE 的名字都交给护栏按禁止访问的表判断。
     */
    @Override
    public List<SQLName> tableSourceNames(SQLStatement stmt) {
        List<SQLName> names = new ArrayList<>();
        stmt.accept(new SQLASTVisitorAdapter() {
            @Override
            public void preVisit(SQLObject x) {
                // Druid 的 accept 不遍历、但会打印进 SQL 的子节点
                for (SQLObject child : UnvisitedChildren.of(x)) {
                    child.accept(this);
                }
                // FROM、JOIN 里的表名，不论是否与 CTE 同名
                if (x instanceof SQLExprTableSource source && source.getExpr() instanceof SQLName table) {
                    names.add(table);
                }
                // CTE 自己的名字
                if (x instanceof SQLWithSubqueryClause.Entry entry && entry.getAlias() != null) {
                    names.add(new SQLIdentifierExpr(entry.getAlias()));
                }
            }
        });
        return names;
    }

    /**
     * 表达式里的限定引用，前缀不是当前可见的表、别名或 CTE 时按模式名校验，三段式的第一段一律是模式名。
     * 已接受的代价：前缀不是可见表的 {@code seq.CURRVAL} 里的 seq 也按模式名校验，需写成 {@code 模式.seq.CURRVAL}。
     */
    @Override
    public List<String> expressionSchemas(SQLStatement stmt) {
        return QualifiedNameSchemas.of(stmt);
    }

    /**
     * 通用语法把 MINUS 末尾的 ORDER BY、LIMIT 解析到右侧分支上，括号写法再解析也不稳定；
     * 集合运算一律不改写 SQL，行数上限由执行时的 setMaxRows 保证。
     */
    @Override
    public boolean capsSetOperationByMaxRows() {
        return true;
    }

    @Override
    public boolean isAllowedShow(SQLStatement stmt) {
        // 达梦没有 SHOW 语句
        return false;
    }

    @Override
    public Optional<String> describedTable(SQLStatement stmt) {
        // 达梦没有 DESCRIBE 语句
        return Optional.empty();
    }

    @Override
    public Optional<String> showSchema(SQLStatement stmt) {
        return Optional.empty();
    }

    /**
     * 与达梦解析 SQL 的规则一致：加双引号的名字原样使用（两个双引号表示一个），不加引号的折成大写。只折 ASCII 字母，
     * 与护栏比较名字时只把 ASCII 字母当成大小写等价的做法一致。
     */
    @Override
    public String metadataName(String name) {
        String s = name.trim();
        // 加了双引号：去掉两端引号，还原转义的双引号
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            return s.substring(1, s.length() - 1).replace("\"\"", "\"");
        }
        StringBuilder upper = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            upper.append(c >= 'a' && c <= 'z' ? (char) (c - ('a' - 'A')) : c);
        }
        return upper.toString();
    }

    @Override
    public String emptyMetadataHint() {
        return EMPTY_METADATA_HINT;
    }

    @Override
    public boolean supportsPrecheck() {
        // 执行计划是文本树，解析成本高、版本差异大，不做预检
        return false;
    }

    @Override
    public String schemaNoun() {
        // 达梦的库名位置是模式
        return "模式";
    }

    /**
     * 达梦驱动 DmJdbcDriver11 8.1.5.45 的连接参数，参数名取自驱动 jar 里的 {@code dm.jdbc.driver.Configuration}
     * 和 {@code dm/jdbc/resource/messages_zh_CN.properties} 的参数说明。驱动只按 {@code &} 分隔参数、不做 URL 解码，
     * 参数名不分大小写，同名参数取最后一个，所以平台强制项一律放在使用者的连接参数之后。
     * 达梦不支持写操作，不会有可写连接池，write 不影响地址。
     */
    @Override
    public String jdbcUrl(DatasourceDef def, GuardPolicy policy, boolean write) {
        Map<String, String> config = def.config();
        // 驱动在查询参数之后才解析主机和端口，夹带的路径（如 h:5236/OTHER）会覆盖当前模式，只接受普通的主机名、IP 和数字端口
        String host = JdbcAddress.host(config);
        String portText = JdbcAddress.port(config, DEFAULT_PORT);
        // 当前模式与模式范围的默认模式同源；没有默认模式时会话落在账号自己的模式上，护栏却把不写模式名的表当作
        // 无需校验，模式白名单和系统模式拒绝都会落空，所以达梦必须配置默认模式
        String schema = SchemaScope.fromConfig(config).defaultSchema();
        if (schema == null) {
            throw new IllegalArgumentException("达梦数据源必须配置默认模式");
        }
        // 默认模式不是连接地址字段，改它不必重新填写密码；只接受普通标识符，不能借 & 等字符追加账号等连接参数
        if (!PLAIN_SCHEMA.matcher(schema).matches()) {
            throw new IllegalArgumentException("默认模式只能由字母、数字、_、$、# 组成，以字母或 _ 开头，最长 128 个字符");
        }
        StringBuilder url = new StringBuilder("jdbc:dm://").append(host).append(':').append(portText)
                .append("?connectTimeout=").append(CONNECT_TIMEOUT_MS);
        String extra = JdbcAddress.extraParams(config);
        // 使用者的附加参数在前
        if (extra != null) {
            url.append('&').append(extra);
        }
        // 强制项放在最后，使用者的附加参数无法覆盖：
        // schema 是登录后的当前模式（驱动执行 set schema "名字"，区分大小写），必须与护栏的默认模式一致；
        // socketTimeout 是网络读写超时（毫秒），比语句超时多留 10 秒，数据库无响应时不会一直挂住；
        // columnLabelFirst 默认为 true，此时 getColumnName 返回别名，按原列名脱敏会被别名绕过，必须关闭；
        // compatibleMode 为 Oracle 兼容时驱动的 setReadOnly 只改本地标志、不在服务端把会话设为只读，强制关闭兼容模式；
        // quoteReplace 会把双引号改成单引号，执行的 SQL 就与护栏检查过的不同，强制不替换
        return url.append("&schema=").append(schema)
                .append("&socketTimeout=").append((policy.timeoutSeconds() + 10) * 1000L)
                .append("&columnLabelFirst=false&compatibleMode=off&quoteReplace=0")
                .toString();
    }

    @Override
    public String pingSql() {
        return PING_SQL;
    }

    @Override
    public int fetchSize() {
        // 达梦驱动按 fetchSize 分批从服务端取数，不会在执行时把整个结果集读进内存
        return FETCH_SIZE;
    }

    @Override
    public String listTablesSql() {
        return "SELECT O.OBJ_NAME AS \"name\", O.OBJ_TYPE AS \"type\", C.COMMENTS AS \"comment\", "
                + "O.OBJ_ROWS AS \"estimated_rows\" FROM (" + TABLES_AND_VIEWS + ") O "
                + "LEFT JOIN ALL_TAB_COMMENTS C ON C.OWNER = O.OWNER AND C.TABLE_NAME = O.OBJ_NAME "
                + "WHERE O.OWNER = ? AND O.OBJ_NAME LIKE ? ORDER BY O.OBJ_NAME";
    }

    @Override
    public String describeColumnsSql() {
        return "SELECT T.COLUMN_NAME AS \"name\", T.DATA_TYPE AS \"type\", T.DATA_LENGTH AS \"length\", "
                + "T.DATA_PRECISION AS \"precision\", T.DATA_SCALE AS \"scale\", T.NULLABLE AS \"nullable\", "
                + "T.DATA_DEFAULT AS \"default_value\", C.COMMENTS AS \"comment\" FROM ALL_TAB_COLUMNS T "
                + "LEFT JOIN ALL_COL_COMMENTS C ON C.OWNER = T.OWNER AND C.TABLE_NAME = T.TABLE_NAME "
                + "AND C.COLUMN_NAME = T.COLUMN_NAME WHERE T.OWNER = ? AND T.TABLE_NAME = ? ORDER BY T.COLUMN_ID";
    }

    @Override
    public String describeIndexesSql() {
        return "SELECT I.INDEX_NAME AS \"name\", I.UNIQUENESS AS \"uniqueness\", "
                + "C.COLUMN_POSITION AS \"seq_in_index\", C.COLUMN_NAME AS \"column_name\", "
                + "I.INDEX_TYPE AS \"index_type\" FROM ALL_INDEXES I JOIN ALL_IND_COLUMNS C "
                + "ON C.INDEX_OWNER = I.OWNER AND C.INDEX_NAME = I.INDEX_NAME "
                + "WHERE I.TABLE_OWNER = ? AND I.TABLE_NAME = ? ORDER BY I.INDEX_NAME, C.COLUMN_POSITION";
    }

    /**
     * 表或视图存在时恰好返回一行（没有注释时为 NULL），不存在时不返回行；注释视图只有写过注释的对象才一定有行，
     * 所以以表和视图清单为主表。
     */
    @Override
    public String tableCommentSql() {
        return "SELECT C.COMMENTS FROM (" + TABLES_AND_VIEWS + ") O "
                + "LEFT JOIN ALL_TAB_COMMENTS C ON C.OWNER = O.OWNER AND C.TABLE_NAME = O.OBJ_NAME "
                + "WHERE O.OWNER = ? AND O.OBJ_NAME = ?";
    }

    @Override
    public List<FullScan> fullScans(Connection conn, String sql, List<Object> params, long threshold, int timeoutSeconds,
                                    boolean sampleScan) {
        // 不支持预检，句柄不会调用这里
        return List.of();
    }

    /**
     * 只处理能从驱动或达梦官方资料核实含义的错误码。驱动给没登记 SQLState 的服务端错误码一律补上 22000，
     * 通用规则会把 22 类当作数据错误原样返回，其中也有认证失败（-6015、-2501）这类可能带出账号的错误，
     * 所以 22000 只放行核实过的错误码，其余改走通用错误；驱动登记了 SQLState 的错误仍交给通用规则。
     */
    @Override
    public Optional<RuntimeException> translate(SQLException e) {
        // 语句执行超时：按 setQueryTimeout 传给服务端的超时中断，由句柄换成统一的超时提示
        if (e.getErrorCode() == STATEMENT_TIMEOUT || e.getErrorCode() == SESSION_REQUEST_TIMEOUT) {
            return Optional.of(new StatementTimeoutSignal());
        }
        // 核实过只涉及使用者自己 SQL 的错误，原样返回
        if (QUERY_ERROR_CODES.contains(e.getErrorCode())) {
            return Optional.of(new ToolUserException(e.getMessage() == null ? "" : e.getMessage()));
        }
        // 驱动补的默认 SQLState，看不出是不是查询本身造成的
        if (e.getErrorCode() < 0 && DEFAULT_STATE.equals(e.getSQLState())) {
            return Optional.of(new IllegalStateException("数据源执行失败", e));
        }
        return Optional.empty();
    }
}
