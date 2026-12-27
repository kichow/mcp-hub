package com.mcphub.jdbc;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLExpr;
import com.alibaba.druid.sql.ast.SQLName;
import com.alibaba.druid.sql.ast.SQLObject;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.expr.SQLCharExpr;
import com.alibaba.druid.sql.ast.expr.SQLMethodInvokeExpr;
import com.alibaba.druid.sql.ast.expr.SQLPropertyExpr;
import com.alibaba.druid.sql.visitor.SQLASTVisitor;
import com.alibaba.druid.sql.visitor.SQLASTVisitorAdapter;
import com.mcphub.core.DatasourceDef;
import com.mcphub.core.GuardPolicy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

/**
 * 关系库方言：提供护栏的方言规则、连接地址和元数据查询语句。
 */
public interface SqlDialect {

    /**
     * Druid 解析器使用的数据库类型。
     *
     * @return Druid 数据库类型
     */
    DbType dbType();

    /** 解析本方言支持的语句。首次检查和对最终 SQL 的复核使用相同入口。 */
    default List<SQLStatement> parseStatements(String sql) {
        return SQLUtils.parseStatements(sql, dbType(), false);
    }

    /** 是否按原始拼写比较授权库名。 */
    default boolean schemaCaseSensitive() {
        return false;
    }

    /**
     * 系统库名单，永远拒绝访问。
     *
     * @return 小写的系统库名
     */
    Set<String> systemSchemas();

    /**
     * 即使所在的库放行也拒绝访问的表，例如会暴露其他会话正在执行的语句的元数据表。
     *
     * @return 小写的“库名.表名”
     */
    Set<String> deniedTables();

    /**
     * 函数黑名单，语句里调用这些函数一律拒绝。
     *
     * @return 小写的函数名
     */
    Set<String> deniedFunctions();

    /**
     * 判断表是否禁止访问，即使所在的库放行。默认按 {@link #deniedTables()} 精确匹配“库名.表名”。
     *
     * @param schema 去掉引号的小写库名，未写库名时为默认库；连默认库也没有时为 null
     * @param table  去掉引号的小写表名
     * @return 禁止访问时为 true
     */
    default boolean isDeniedTable(String schema, String table) {
        return schema != null && deniedTables().contains(schema + "." + table);
    }

    /**
     * 元数据库里带库名列的表：可查的库有限制的调用方查询它们时，只返回可查范围内的库的行。
     * 不在这里、也不在 {@link #metadataFreeTables()} 里的元数据表，受限时一律拒绝。默认没有，即不过滤。
     *
     * @return 小写表名到库名列（大写）的映射
     */
    default java.util.Map<String, List<String>> metadataSchemaColumns() {
        return java.util.Map.of();
    }

    /**
     * 返回元数据过滤时与可见库名比较的表达式。默认用小写库名，可空的关联列（如外键）
     * 没有引用目标时用可见的占位库名。用编号存模式的方言可以在这里转换。
     *
     * @param column 带内层表别名的元数据列
     * @param nullSchema 空关联列的占位库名
     * @return 小写库名表达式
     */
    default SQLExpr metadataSchemaValue(SQLPropertyExpr column, String nullSchema) {
        SQLExpr lower = new SQLMethodInvokeExpr("LOWER", null, column);
        return new SQLMethodInvokeExpr("COALESCE", null, lower, new SQLCharExpr(nullSchema));
    }

    /**
     * 元数据库里与库无关的表（字符集、排序规则、引擎等），受限时也原样放行。
     *
     * @return 小写表名
     */
    default Set<String> metadataFreeTables() {
        return Set.of();
    }

    /**
     * 表引用是不是元数据表。可查的库有限制时，元数据表按 {@link #metadataSchemaColumns()} 过滤，
     * 既没登记过滤列、也不在 {@link #metadataFreeTables()} 里的拒绝。默认认 information_schema 下的表。
     *
     * @param schema 去掉引号的小写库名，没写库名时为 null
     * @param table  去掉引号的小写表名
     * @return 是元数据表时为 true
     */
    default boolean isMetadataTable(String schema, String table) {
        return "information_schema".equals(schema);
    }

    /**
     * 拒绝没登记的元数据表时，附在提示后面的替代写法。默认没有。
     *
     * @return 提示，没有时为空串
     */
    default String metadataDeniedHint() {
        return "";
    }

    /**
     * 过滤元数据表的子查询里的 LIMIT 上限，只为让数据库先单独算出过滤后的结果，不合并到外层。默认是 MySQL 允许的最大值。
     *
     * @return 数字字面量
     */
    default String metadataMaterializeLimit() {
        return "18446744073709551615";
    }

    /**
     * 判断函数调用是否禁止。默认按 {@link #deniedFunctions()} 精确匹配。
     * <p>
     * 护栏对每个调用用函数名判断一次；带前缀的调用（库名.函数名、包名.函数名）还会在库范围校验之前
     * 用“前缀.函数名”整体再判断一次，方言可据此拒绝整个包。
     *
     * @param name 去掉引号的小写函数名，或小写的“前缀.函数名”
     * @return 禁止调用时为 true
     */
    default boolean isDeniedFunction(String name) {
        return deniedFunctions().contains(name);
    }

    /**
     * 判断带前缀引用的伪列是否禁止，例如会推进序列的 seq.NEXTVAL。默认不禁止任何伪列。
     *
     * @param name 去掉引号的小写伪列名（点号后面的名字）
     * @return 禁止引用时为 true
     */
    default boolean isDeniedPseudoColumn(String name) {
        return false;
    }

    /**
     * 变量是否会跨调用保留在池里的连接上。只接收词法器识别出的变量原文，不含字符串和列名。
     */
    default boolean isDeniedVariable(String variable) {
        return false;
    }

    /**
     * 判断不带括号的名字引用是否禁止。有的数据库允许不写括号调用无参函数，这类调用在语法上和字段引用一样。
     * 默认不禁止任何名字。护栏只对表达式里的名字生效，表名、表别名、列别名、CTE 名字不受影响。
     *
     * @param owner 去掉引号的小写前缀（点号前面的名字），不带前缀时为 null
     * @param name  去掉引号的小写名字
     * @return 禁止引用时为 true
     */
    default boolean isDeniedIdentifier(String owner, String name) {
        return false;
    }

    /**
     * 创建能完整遍历本方言语法树的访问器，进入每个节点时回调。方言专有的语法树节点只接受对应方言的访问器，
     * 默认的通用访问器只适用于通用语法树。
     *
     * @param onEnter 进入节点时的回调
     * @return 访问器
     */
    default SQLASTVisitor nodeVisitor(Consumer<SQLObject> onEnter) {
        return new SQLASTVisitorAdapter() {
            @Override
            public void preVisit(SQLObject x) {
                onEnter.accept(x);
            }
        };
    }

    /**
     * 最外层是集合运算（UNION、MINUS 等）时，是否不在 SQL 里补或改 LIMIT，只由执行时的 setMaxRows 限制行数。
     * 解析器把集合运算末尾的 LIMIT 挂到别处（如右侧分支）的方言需要这样做，否则补上的 LIMIT 再解析就变了样。默认否。
     *
     * @return 只由 setMaxRows 限制时为 true
     */
    default boolean capsSetOperationByMaxRows() {
        return false;
    }

    /**
     * 判断语法树节点是否会在重新生成 SQL 时被本方言的打印器丢掉。这类写法执行时与原文含义不同，护栏一律拒绝。
     * 默认没有这类节点。
     *
     * @param node 语法树节点
     * @return 会被丢掉时为 true
     */
    default boolean isDroppedWhenPrinted(SQLObject node) {
        return false;
    }

    /**
     * 取语法树上所有表名位置的名字，护栏逐个按 {@link #isDeniedTable} 判断。与统计访问器收集的表引用不同，
     * 这里包括与 CTE 同名、被统计访问器当成 CTE 引用的表名，以及 CTE 自己的名字（CTE 名字用 {@link SQLName} 包装）。
     * 默认不返回任何名字，只按统计访问器收集的表引用判断。
     *
     * @param stmt 语句
     * @return 表名位置的名字
     */
    default List<SQLName> tableSourceNames(SQLStatement stmt) {
        return List.of();
    }

    /**
     * 取表达式里不带括号的限定引用中被当作模式名的前缀。有的数据库允许不写括号调用无参函数，{@code OTHER.F}
     * 可能是模式 OTHER 里的函数，护栏对返回的每个前缀按模式范围校验。默认不返回任何前缀。
     *
     * @param stmt 语句
     * @return 模式名原文（可带引号）
     */
    default List<String> expressionSchemas(SQLStatement stmt) {
        return List.of();
    }

    /**
     * 判断 SHOW 语句是否在白名单内。
     *
     * @param stmt Druid 解析出的 SHOW 语句
     * @return 允许执行时为 true
     */
    boolean isAllowedShow(SQLStatement stmt);

    /** 拒绝 SHOW 时给出适合当前方言的替代写法。 */
    default String showHelp() {
        return "请用 sql_list_tables 和 sql_describe_table 查看表与字段";
    }

    /**
     * 取"查看表结构"类语句（如 MySQL 的 DESCRIBE 表）查看的表。
     *
     * @param stmt Druid 解析出的语句
     * @return 语句里写的表名，可带库名（如 db.t，保留原有引号）；不是这类语句时为空
     */
    Optional<String> describedTable(SQLStatement stmt);

    /**
     * 取方言专有的、已放行的 SHOW 语句查看的库；通用的 SHOW TABLES、COLUMNS、INDEX、CREATE TABLE 由护栏自己处理。
     *
     * @param stmt Druid 解析出的 SHOW 语句
     * @return 语句里写的库名（保留原有引号）；查看的是默认库（没写库名）时为空串；语句不涉及具体的库时为空
     */
    Optional<String> showSchema(SQLStatement stmt);

    /**
     * 方言专属的错误翻译，{@link JdbcHandle} 先问方言，方言不处理时再走通用规则。返回的 {@link
     * com.mcphub.core.ToolUserException} 会原样交给使用者，消息里的账号片段仍由句柄抹掉；其他异常按通用错误处理。
     * 默认不处理任何错误。
     *
     * @param e 数据库异常
     * @return 翻译后的异常；不处理时为空
     */
    default Optional<RuntimeException> translate(SQLException e) {
        return Optional.empty();
    }

    /**
     * 结果集里一列的读取方式。默认一律用 getObject，大对象和驱动私有类型由结果整理统一处理。
     *
     * @param jdbcType {@link java.sql.Types} 里的类型
     * @param typeName 数据库端的类型名
     * @return 读取方式
     */
    default ColumnRead columnRead(int jdbcType, String typeName) {
        return ColumnRead.OBJECT;
    }

    /** 展开驱动特有的对象（如 ClickHouse 的数组、元组）。返回值仍走统一的长度、脱敏和总量检查。 */
    default Object normalizeValue(Object value) throws SQLException {
        return value;
    }

    /**
     * 允许方言边展开对象边截断，避免先构造整段文本。超长时返回 {@link TruncatedText}，
     * 由结果整理器统一补上长度说明、提示截断、脱敏并核算字节。其他值仍按原方式处理。
     *
     * @param value    驱动返回的原值
     * @param maxChars 单字段保留的码点数，非 SELECT 为 {@link Integer#MAX_VALUE}
     */
    default Object normalizeValue(Object value, int maxChars) throws SQLException {
        return normalizeValue(value);
    }

    /** 已截断的文本开头（不含长度说明）和完整文本的码点数。 */
    record TruncatedText(String head, long totalChars) {
    }

    /** 驱动只返回列别名时，补充直接改名的来源列供脱敏使用。 */
    default Map<String, Set<String>> aliasSources(SQLStatement stmt) {
        return Map.of();
    }

    /**
     * 把使用者在元数据工具（列表、表结构）里写的库名、表名或 LIKE 模式换成数据库里保存的写法。默认去掉两端空白和反引号。
     *
     * @param name 使用者写的名字
     * @return 用于元数据查询的名字
     */
    default String metadataName(String name) {
        String s = name.trim();
        return s.length() >= 2 && s.startsWith("`") && s.endsWith("`") ? s.substring(1, s.length() - 1) : s;
    }

    /**
     * 元数据查询没有结果时附带的提示，帮助使用者发现名字的大小写写法不对。默认没有。
     *
     * @return 提示；没有时为 null
     */
    default String emptyMetadataHint() {
        return null;
    }

    /**
     * 探测连接是否可用的语句。默认为 {@code SELECT 1}。
     *
     * @return 探测语句
     */
    default String pingSql() {
        return "SELECT 1";
    }

    /**
     * 是否检查连接账号的权限；不检查时句柄不取连接、不调用 {@link #privilegeWarnings}。默认不检查。
     *
     * @return 检查时为 true
     */
    default boolean supportsPrivilegeCheck() {
        return false;
    }

    /**
     * 检查当前连接账号的写权限，账号能写数据时返回警告；只在 {@link #supportsPrivilegeCheck()} 为 true 时调用。
     * 句柄会兜住这里抛出的任何异常，按没有警告处理。
     *
     * @param conn           数据源连接
     * @param timeoutSeconds 查询超时秒数
     * @return 警告文案，没有时为空列表
     * @throws SQLException 查询权限失败
     */
    default List<String> privilegeWarnings(Connection conn, int timeoutSeconds) throws SQLException {
        return List.of();
    }

    /**
     * 是否支持执行计划预检；不支持时查询前不调用 {@link #fullScans}，无论护栏策略如何配置。
     *
     * @return 支持时为 true
     */
    default boolean supportsPrecheck() {
        return true;
    }

    /**
     * 护栏提示里对库的叫法：MySQL 叫「库」，达梦叫「模式」。
     *
     * @return 名词
     */
    default String schemaNoun() {
        return "库";
    }

    /**
     * 是否支持写操作（sql_execute）。不支持时句柄在护栏检查之前就拒绝写调用，也不创建可写连接池。默认不支持。
     *
     * @return 支持时为 true
     */
    default boolean supportsWrite() {
        return false;
    }

    /**
     * 列出全部库名的语句，结果第一列是库名；管理员配置权限时取库名候选用。为 null 表示不支持。默认不支持。
     *
     * @return 语句，不支持时为 null
     */
    default String listSchemasSql() {
        return null;
    }

    /**
     * 生成只读连接池的 JDBC 连接地址。
     *
     * @param def    数据源定义
     * @param policy 数据源的护栏策略
     * @return JDBC 连接地址
     */
    default String jdbcUrl(DatasourceDef def, GuardPolicy policy) {
        return jdbcUrl(def, policy, false);
    }

    /**
     * 生成数据源的 JDBC 连接地址，读写两个连接池的强制参数可以不同。
     *
     * @param def    数据源定义
     * @param policy 数据源的护栏策略
     * @param write  是否给可写连接池用；只在 {@link #supportsWrite()} 为 true 时会传 true
     * @return JDBC 连接地址
     */
    String jdbcUrl(DatasourceDef def, GuardPolicy policy, boolean write);

    /** 每条新建的只读物理连接交给连接池前执行，失败则丢弃连接。默认不额外执行 SQL。 */
    default String readConnectionInitSql(DatasourceDef def) {
        return null;
    }

    /**
     * 查询语句的 fetchSize，决定驱动逐行读取还是一次把整个结果集读进内存。
     *
     * @return 传给 {@link java.sql.Statement#setFetchSize(int)} 的值，取值含义由驱动决定
     */
    int fetchSize();

    /** 对参数越界未按 JDBC 约定抛出 SQLException 的驱动，在绑定前检查参数数目。 */
    default void checkParameterCount(PreparedStatement statement, int supplied) throws SQLException {
    }

    /**
     * 列出库中表的元数据查询语句。
     *
     * @return 元数据查询语句
     */
    String listTablesSql();

    /**
     * 查询表字段的元数据查询语句。
     *
     * @return 元数据查询语句
     */
    String describeColumnsSql();

    /**
     * 查询表索引的元数据查询语句。
     *
     * @return 元数据查询语句
     */
    String describeIndexesSql();

    /** 数据库版本或账号权限不支持完整索引查询时，方言可用同样的库、表参数查询基础信息。 */
    default Optional<IndexFallback> indexFallback(SQLException error) {
        return Optional.empty();
    }

    record IndexFallback(String sql, String warning) {
    }

    /**
     * 查询表注释的元数据查询语句。
     *
     * @return 元数据查询语句
     */
    String tableCommentSql();

    /**
     * 跑执行计划，找出预估行数超过阈值的全表扫描。
     *
     * @param conn      数据源连接
     * @param sql       通过护栏检查后的 SQL，可能含 ? 占位符
     * @param params    占位符参数，与实际执行时绑定的值一致
     * @param threshold 全表扫描阈值（行）
     * @param timeoutSeconds 执行计划查询的超时秒数
     * @param sampleScan 护栏认为是看样例数据的查询（单表、无过滤排序等）；表可能是视图，方言按执行计划确认它确实只读
     *                   一张基表的开头几行时不报全表扫描，确认不了就按普通查询判断
     * @return 超过阈值的全表扫描，没有时为空列表
     * @throws SQLException 执行计划查询失败
     */
    List<FullScan> fullScans(Connection conn, String sql, List<Object> params, long threshold, int timeoutSeconds,
                             boolean sampleScan) throws SQLException;

    /**
     * 执行计划查询报出这些错误码时，说明是预检本身做不了（如账号看不到视图的底层表、不能 EXPLAIN），而不是使用者的
     * SQL 有问题。只有这些错误按「预检失败」处理，其余错误照常交给 {@link #translate} 和通用规则。默认为空，即任何错误
     * 都不算预检失败。
     *
     * @return 错误码
     */
    default Set<Integer> unexplainableErrorCodes() {
        return Set.of();
    }

    /**
     * 结果集没读完就关闭时，驱动是否要把剩余的行读完（如 MySQL 的流式读取）。是的话，读到总量上限提前停止时句柄直接
     * 中止并驱逐连接，不再关闭结果集。默认否。
     *
     * @return 关闭时会读完剩余行时为 true
     */
    default boolean drainsUnreadRowsOnClose() {
        return false;
    }
}
