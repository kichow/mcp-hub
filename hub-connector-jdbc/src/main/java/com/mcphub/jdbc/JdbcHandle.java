package com.mcphub.jdbc;

import com.mcphub.core.ConnectorHandle;
import com.mcphub.core.DataPermission;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.GuardRejectedException;
import com.mcphub.core.PrecheckMode;
import com.mcphub.core.SchemaNames;
import com.mcphub.core.ToolUserException;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLSyntaxErrorException;
import java.sql.SQLTimeoutException;
import java.sql.SQLTransientConnectionException;
import java.sql.SQLTransientException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.spi.LoggingEventBuilder;

/**
 * 关系库数据源的连接句柄：持有只读连接池和懒加载的可写连接池，所有语句先过 SQL 护栏，再按策略预检和限制后执行。
 * 读请求永远只走只读连接池，写操作只走可写连接池。
 */
public final class JdbcHandle implements ConnectorHandle {

    private static final Logger LOG = LoggerFactory.getLogger(JdbcHandle.class);

    // 列库时排除的元数据库
    private static final String INFORMATION_SCHEMA = "information_schema";

    // 权限类错误的固定提示，不带出账号和客户端地址
    static final String PERMISSION_DENIED = "没有权限访问该库、表或函数，请联系管理员调整数据库账号权限";

    // 数据库权限错误码：库、表、函数无权限
    private static final java.util.Set<Integer> PERMISSION_CODES = java.util.Set.of(1044, 1142, 1143, 1370);

    // 消息里出现 'user'@'host' 形式时视为带出了账号信息
    private static final Pattern ACCOUNT_IN_MESSAGE = Pattern.compile("'[^']*'@'[^']*'");

    // 透传给使用者的错误里，账号部分换成这个占位
    static final String ACCOUNT_HIDDEN = "<已隐藏>";

    // 对模型有用、只涉及使用者自己 SQL 的 SQLState 类别：语法与对象不存在、占位符个数不对、子查询多行、数据越界
    private static final java.util.Set<String> USER_STATE_CLASSES = java.util.Set.of("42", "07", "21", "22");

    // MySQL 服务端按 max_execution_time 中断语句时的错误码，按查询超时处理
    private static final int SERVER_EXECUTION_TIMEOUT = 3024;

    // SQLState 为 HY000 时仍然只涉及使用者 SQL 的错误码：排序规则冲突、分组函数误用、子查询多行、数值越界
    private static final java.util.Set<Integer> USER_HY000_CODES = java.util.Set.of(1267, 1111, 1242, 1690);

    // Connector/J 把取值转换失败报成这个 SQLState
    private static final String DRIVER_VALUE_CONVERSION = "S1009";

    // 拒绝模式下预检本身失败时的提示
    static final String PRECHECK_FAILED = "执行计划预检失败：账号无权查看执行计划或语句无法解释，请联系管理员关闭预检或授予权限";

    // 警告模式下预检本身失败时随结果返回的警告
    private static final String PRECHECK_SKIPPED = "执行计划预检失败（账号无权查看执行计划或语句无法解释），已跳过预检直接执行";

    // 探测连接时的超时秒数
    private static final int PING_TIMEOUT_SECONDS = 5;

    // 方言不支持写操作时的提示
    static final String WRITE_UNSUPPORTED = "该数据源不支持写操作";

    // 影响行数超过上限时的规则编码
    static final String AFFECTED_ROWS = "AFFECTED_ROWS";

    // 没有配置可写连接池时的工厂：只给不涉及写操作的测试用
    private static final Supplier<HikariDataSource> NO_WRITE_POOL = () -> {
        throw new IllegalStateException("未配置可写连接池");
    };

    private final HikariDataSource dataSource;
    private final Supplier<HikariDataSource> writePoolFactory;
    // 创建和关闭可写连接池时持有的锁
    private final Object writePoolLock = new Object();
    // 可写连接池，第一次写操作时创建
    private HikariDataSource writePool;
    // 句柄已关闭，不再创建可写连接池
    private boolean closed;
    private final SqlDialect dialect;
    private final GuardPolicy policy;
    private final SchemaScope scope;
    private final SqlGuard guard;
    private final ResultShaper shaper;

    /**
     * 创建没有可写连接池的句柄，只给不涉及写操作的测试用，连接池由句柄负责关闭。
     *
     * @param dataSource 已配置好的只读连接池
     * @param dialect    方言
     * @param policy     护栏策略
     * @param scope      库范围
     */
    JdbcHandle(HikariDataSource dataSource, SqlDialect dialect, GuardPolicy policy, SchemaScope scope) {
        this(dataSource, NO_WRITE_POOL, dialect, policy, scope);
    }

    /**
     * 创建句柄，两个连接池都由句柄负责关闭。
     *
     * @param dataSource       已配置好的只读连接池
     * @param writePoolFactory 创建可写连接池，第一次写操作时调用一次
     * @param dialect          方言
     * @param policy           护栏策略
     * @param scope            库范围
     */
    JdbcHandle(HikariDataSource dataSource, Supplier<HikariDataSource> writePoolFactory, SqlDialect dialect,
               GuardPolicy policy, SchemaScope scope) {
        this.dataSource = dataSource;
        this.writePoolFactory = writePoolFactory;
        this.dialect = dialect;
        this.policy = policy;
        this.scope = scope;
        this.guard = new SqlGuard(dialect);
        this.shaper = new ResultShaper(policy, dialect);
    }

    // 只给测试用（包内可见）：检查打开后的连接池配置
    HikariDataSource dataSource() {
        return dataSource;
    }

    // 只给测试用（包内可见）：可写连接池，还没创建时为 null
    HikariDataSource writePoolIfCreated() {
        synchronized (writePoolLock) {
            return writePool;
        }
    }

    // 取可写连接池，第一次调用时创建；句柄关闭后不再创建
    private HikariDataSource writePool() {
        synchronized (writePoolLock) {
            if (closed) {
                throw new IllegalStateException("数据源已关闭");
            }
            if (writePool == null) {
                writePool = writePoolFactory.get();
            }
            return writePool;
        }
    }

    /**
     * 当前数据源的库范围。
     *
     * @return 库范围
     */
    public SchemaScope scope() {
        return scope;
    }

    @Override
    public void ping() {
        try (Connection conn = dataSource.getConnection(); Statement st = conn.createStatement()) {
            st.setQueryTimeout(PING_TIMEOUT_SECONDS);
            st.execute(dialect.pingSql());
        } catch (SQLException e) {
            // 不带出连接细节，原因保留在 cause 里供服务端日志使用
            throw new IllegalStateException("数据源探测失败", e);
        }
    }

    @Override
    public List<String> privilegeWarnings() {
        // 方言不做检查时不占用连接
        if (!dialect.supportsPrivilegeCheck()) {
            return List.of();
        }
        try (Connection conn = dataSource.getConnection()) {
            return List.copyOf(dialect.privilegeWarnings(conn, PING_TIMEOUT_SECONDS));
        } catch (SQLException | RuntimeException e) {
            // 检查只是提示，失败时不影响测试连接的结果，也不给警告
            logDiagnostic(LOG.atDebug(), dataSource, "检查数据库账号权限失败", e);
            return List.of();
        }
    }

    /**
     * 用只读连接池执行方言的列库语句，排除系统库和元数据库，按方言的大小写规则过滤允许名单。
     */
    @Override
    public List<String> schemas() {
        String sql = dialect.listSchemasSql();
        if (sql == null) {
            throw new UnsupportedOperationException("该数据源不支持读取库列表");
        }
        boolean exact = dialect.schemaCaseSensitive();
        Set<String> allowed = SchemaNames.keys(scope.allowed(), exact);
        java.util.TreeSet<String> names = new java.util.TreeSet<>();
        try (Connection conn = dataSource.getConnection(); Statement st = conn.createStatement()) {
            st.setQueryTimeout(PING_TIMEOUT_SECONDS);
            try (ResultSet rs = st.executeQuery(sql)) {
                while (rs.next()) {
                    String name = rs.getString(1);
                    String lower = name == null ? null : name.toLowerCase(java.util.Locale.ROOT);
                    // 系统库和元数据库不作为候选
                    if (lower == null || dialect.systemSchemas().contains(lower) || INFORMATION_SCHEMA.equals(lower)) {
                        continue;
                    }
                    if (allowed.isEmpty() || allowed.contains(SchemaNames.key(name, exact))) {
                        names.add(name);
                    }
                }
            }
        } catch (SQLException e) {
            // 不带出连接细节，原因保留在 cause 里供服务端日志使用
            throw new IllegalStateException("读取库列表失败", e);
        }
        return List.copyOf(names);
    }

    @Override
    public void close() {
        HikariDataSource write;
        synchronized (writePoolLock) {
            closed = true;
            write = writePool;
        }
        try {
            ConnectorHandle.closePool(dataSource::close);
        } finally {
            // 可写连接池创建过才需要关闭
            if (write != null) {
                ConnectorHandle.closePool(write::close);
            }
        }
    }

    /**
     * 执行一条只读 SQL，只走只读连接池。
     *
     * @param sql    使用者提交的 SQL
     * @param params 占位符参数，按顺序绑定
     * @param access 调用方的权限；无论是否标为写工具，都按只读工具检查，写语句一律拒绝
     * @return 整理后的查询结果
     */
    public QueryResult query(String sql, List<Object> params, SqlAccess access) {
        return read(sql, params, access).result();
    }

    /**
     * 执行一条只读 SQL，只走只读连接池；与 {@link #query} 相同，另外返回护栏识别出的语句类型。
     *
     * @param sql    使用者提交的 SQL
     * @param params 占位符参数，按顺序绑定
     * @param access 调用方的权限；无论是否标为写工具，都按只读工具检查，写语句一律拒绝
     * @return 语句类型和整理后的查询结果
     */
    public ReadResult read(String sql, List<Object> params, SqlAccess access) {
        List<Object> values = scalarParams(params);
        // 读请求永远按只读工具检查，写语句在护栏里被拒绝
        SqlAccess readAccess = access.writeTool() ? new SqlAccess(access.permission(), false) : access;
        // 护栏检查并改写，之后只执行改写后的 SQL
        CheckedSql checked = guard.check(sql, scope, policy, readAccess);
        List<String> warnings = new ArrayList<>();
        try (Connection conn = dataSource.getConnection()) {
            // 只对查询做执行计划预检，不支持预检的方言除外；样例查询也要预检，由方言按执行计划确认表不是视图
            if (checked.kind() == StatementKind.SELECT && policy.precheck() != PrecheckMode.OFF
                    && dialect.supportsPrecheck()) {
                precheck(dataSource, conn, checked, values, warnings);
            }
            return new ReadResult(checked.kind(), run(conn, checked, values, warnings));
        } catch (SQLException e) {
            throw translate(e);
        }
    }

    /**
     * 在事务里执行一条写语句（INSERT、UPDATE、DELETE），只走可写连接池。影响行数超过上限时回滚并拒绝，否则提交；
     * 执行中出现任何异常都先回滚。
     *
     * @param sql    使用者提交的 SQL
     * @param params 占位符参数，按顺序绑定
     * @param access 调用方的权限；无论是否标为写工具，都按写工具检查
     * @return 影响行数和提示
     */
    public WriteResult execute(String sql, List<Object> params, SqlAccess access) {
        // 不支持写的数据源先拒绝，不让使用者看到语句类型之类的提示
        if (!dialect.supportsWrite()) {
            throw new ToolUserException(WRITE_UNSUPPORTED);
        }
        List<Object> values = scalarParams(params);
        SqlAccess writeAccess = access.writeTool() ? access : new SqlAccess(access.permission(), true);
        // 护栏检查并改写，之后只执行改写后的 SQL
        CheckedSql checked = guard.check(sql, scope, policy, writeAccess);
        // 护栏按写工具检查时只放行写语句，这里再兜一次底
        if (!checked.kind().write()) {
            throw new GuardRejectedException(SqlGuard.STATEMENT_TYPE, "sql_execute 只支持 INSERT、UPDATE、DELETE 语句");
        }
        HikariDataSource pool = writePool();
        Connection conn;
        try {
            conn = pool.getConnection();
        } catch (SQLException e) {
            throw translate(pool, e);
        }
        try {
            return executeInTransaction(pool, conn, checked, values);
        } finally {
            closeWriteConnection(pool, conn);
        }
    }

    // 在连接的事务里执行：预检、执行、按影响行数提交或回滚；出错时先回滚再翻译
    private WriteResult executeInTransaction(HikariDataSource pool, Connection conn, CheckedSql checked,
                                             List<Object> values) {
        List<String> warnings = new ArrayList<>();
        try {
            // UPDATE、DELETE 按数据源的执行前检查做 EXPLAIN，影响行数上限挡不住无索引写语句的大范围加锁
            StatementKind kind = checked.kind();
            if ((kind == StatementKind.UPDATE || kind == StatementKind.DELETE) && policy.precheck() != PrecheckMode.OFF
                    && dialect.supportsPrecheck()) {
                precheck(pool, conn, checked, values, warnings);
            }
            long affected;
            try (PreparedStatement ps = conn.prepareStatement(checked.sql())) {
                ps.setQueryTimeout(policy.timeoutSeconds());
                for (int i = 0; i < values.size(); i++) {
                    ps.setObject(i + 1, values.get(i));
                }
                affected = ps.executeLargeUpdate();
            }
            // 超过上限时拒绝，由下面统一回滚，库里的数据不变；行数是驱动返回的匹配行数
            if (affected > policy.maxAffectedRows()) {
                throw new GuardRejectedException(AFFECTED_ROWS, "匹配 " + affected + " 行，超过上限 "
                        + policy.maxAffectedRows() + " 行，已回滚");
            }
            conn.commit();
            return new WriteResult(kind, affected, warnings);
        } catch (SQLException e) {
            rollback(pool, conn);
            // 超时被中断的连接回滚后也不再复用，提示里说明已回滚
            if (isTimeout(e)) {
                pool.evictConnection(conn);
                throw new ToolUserException("执行超时（超过 " + policy.timeoutSeconds() + " 秒），已中断并回滚");
            }
            throw translate(pool, e);
        } catch (RuntimeException e) {
            // 预检拒绝、影响行数超限等：回滚后连接不留未结束的事务
            rollback(pool, conn);
            throw e;
        }
    }

    // 回滚当前事务；回滚失败时这个连接不再复用，不掩盖原来的异常
    private static void rollback(HikariDataSource pool, Connection conn) {
        try {
            conn.rollback();
        } catch (SQLException | RuntimeException e) {
            logDiagnostic(LOG.atWarn(), pool, "回滚写事务失败，连接不再复用", e);
            pool.evictConnection(conn);
        }
    }

    // 归还连接；归还失败只记日志，不影响已有的结果或异常
    private static void closeWriteConnection(HikariDataSource pool, Connection conn) {
        try {
            conn.close();
        } catch (SQLException e) {
            logDiagnostic(LOG.atDebug(), pool, "归还写连接失败", e);
        }
    }

    // 占位符参数只接受 null、字符串、数值和布尔；对象和数组交给驱动会被静默转成别的值
    private static List<Object> scalarParams(List<Object> params) {
        // 未传参数按空列表处理
        if (params == null) {
            return List.of();
        }
        for (int i = 0; i < params.size(); i++) {
            Object p = params.get(i);
            if (p != null && !(p instanceof String || p instanceof Number || p instanceof Boolean)) {
                throw new ToolUserException("参数 params 的第 " + (i + 1) + " 个值只能是字符串、数值、布尔或 null，"
                        + "不支持对象和数组");
            }
        }
        return params;
    }

    /**
     * 返回查询的执行计划。
     *
     * @param sql        要解释的查询语句
     * @param permission 调用方的有效权限，只用其中的可查的库
     * @return 执行计划
     */
    public QueryResult explain(String sql, DataPermission permission) {
        return explainRead(sql, permission).result();
    }

    /**
     * 返回查询的执行计划，另外返回护栏识别出的语句类型。看结构的工具只按可查的库限制，不看调用方允许的语句：
     * 套上 EXPLAIN 后同样走护栏，多语句、非查询语句都会在护栏里被拒绝。
     *
     * @param sql        要解释的查询语句
     * @param permission 调用方的有效权限，只用其中的可查的库
     * @return 语句类型和执行计划
     */
    public ReadResult explainRead(String sql, DataPermission permission) {
        return read("EXPLAIN " + sql, List.of(), new SqlAccess(structureOnly(permission), false));
    }

    // 看结构的工具用的权限：读类语句都允许，库范围沿用调用方的可查的库和可查系统库，不能改任何库
    private static DataPermission structureOnly(DataPermission permission) {
        return new DataPermission(DataPermission.READ_STATEMENTS, permission.readSchemas(), Set.of(), false,
                permission.readSystemSchemas());
    }

    /**
     * 列出库里的表。
     *
     * @param schema     库名，为空时用数据源的默认库
     * @param pattern    表名的 LIKE 模式，为空时列出全部
     * @param permission 调用方的有效权限，库必须在其中的可查的库里（为空表示不额外限制）
     * @return 表名、类型、注释等信息
     */
    public QueryResult listTables(String schema, String pattern, DataPermission permission) {
        String target = resolveSchema(schema, permission);
        // 模式同样按方言换成库里保存的写法（达梦不加引号的折成大写）
        String like = pattern == null || pattern.isBlank() ? "%" : dialect.metadataName(pattern);
        try {
            QueryResult r = metadata(dialect.listTablesSql(), List.of(target, like), List.of());
            String hint = dialect.emptyMetadataHint();
            // 没有结果时提示名字的大小写规则
            if (r.rows().isEmpty() && hint != null) {
                return SqlResultBudget.withHint(r, hint, policy.maxResultBytes());
            }
            return r;
        } catch (SQLException e) {
            throw translate(e);
        }
    }

    /**
     * 描述一张表的字段和索引。
     *
     * @param table      表名，可写成 库名.表名
     * @param permission 调用方的有效权限，表所在的库必须在其中的可查的库里（为空表示不额外限制）
     * @return 表结构
     */
    public TableDescription describe(String table, DataPermission permission) {
        String name = table.trim();
        String schemaPart = null;
        int dot = name.indexOf('.');
        // 带库名的写法拆成库名和表名
        if (dot > 0) {
            schemaPart = name.substring(0, dot);
            name = name.substring(dot + 1);
        }
        // 名字按方言换成库里保存的写法（MySQL 去掉反引号，达梦不加引号的折成大写）
        name = dialect.metadataName(name);
        String schema = resolveSchema(schemaPart, permission);
        List<Object> params = List.of(schema, name);
        try {
            QueryResult comment = metadata(dialect.tableCommentSql(), params, List.of());
            // 查不到表注释行说明表不存在，或账号看不到它；方言有大小写提示时一并给出
            if (comment.rows().isEmpty()) {
                String hint = dialect.emptyMetadataHint();
                throw new ToolUserException("表 " + schema + "." + name + " 不存在或无权查看"
                        + (hint == null ? "" : "；" + hint));
            }
            Object commentText = comment.rows().get(0).get(0);
            QueryResult columns = metadata(dialect.describeColumnsSql(), params, List.of());
            QueryResult indexes = describeIndexes(params);
            return SqlResultBudget.description(schema, name, commentText == null ? "" : commentText.toString(),
                    columns, indexes, policy.maxResultBytes());
        } catch (SQLException e) {
            throw translate(e);
        }
    }

    private QueryResult describeIndexes(List<Object> params) throws SQLException {
        try {
            return metadata(dialect.describeIndexesSql(), params, List.of());
        } catch (SQLException e) {
            SqlDialect.IndexFallback fallback = dialect.indexFallback(e).orElseThrow(() -> e);
            return metadata(fallback.sql(), params, List.of(fallback.warning()));
        }
    }

    // 解析并校验目标库：未指定时用配置的默认库（原样使用），指定时按方言换成库里保存的写法；
    // 库范围规则与 SQL 护栏读语句一致：先按数据源允许的库，再按调用方的可查的库
    private String resolveSchema(String schema, DataPermission permission) {
        String target = schema == null || schema.isBlank() ? scope.defaultSchema() : dialect.metadataName(schema);
        // 既没指定也没有默认库时无法确定查哪个库
        if (target == null) {
            throw new ToolUserException("未指定库，请填写库名，或为数据源配置默认库");
        }
        guard.checkReadable(target, scope, permission);
        return target;
    }

    // 执行计划预检：发现全表扫描时按策略拒绝或给出警告
    private void precheck(HikariDataSource pool, Connection conn, CheckedSql checked, List<Object> params,
                          List<String> warnings) throws SQLException {
        List<FullScan> scans;
        try {
            scans = dialect.fullScans(conn, checked.sql(), params, policy.fullScanThreshold(), policy.timeoutSeconds(),
                    checked.sampleScan());
        } catch (SQLException e) {
            // 只有方言认定的「语句无法解释」错误才算预检本身失败；其余（使用者 SQL 的错误、权限、超时等）照常按原因返回
            if (!dialect.unexplainableErrorCodes().contains(e.getErrorCode())) {
                throw e;
            }
            // 预检本身失败（如只授权了视图、看不到底层表的账号不能 EXPLAIN）
            logDiagnostic(LOG.atInfo(), pool, "执行计划预检失败", e);
            // 拒绝模式下无法确认是否全表扫描，不执行
            if (policy.precheck() == PrecheckMode.REJECT) {
                throw new ToolUserException(PRECHECK_FAILED);
            }
            // 警告模式下跳过预检照常执行
            warnings.add(PRECHECK_SKIPPED);
            return;
        }
        List<String> messages = new ArrayList<>();
        for (FullScan scan : scans) {
            messages.add("表 " + scan.table() + " 预计全表扫描约 " + scan.estimatedRows() + " 行，超过阈值 "
                    + policy.fullScanThreshold() + "，请加上能走索引的条件");
        }
        // 没有超阈值的扫描，直接放行
        if (messages.isEmpty()) {
            return;
        }
        // 拒绝模式下直接中止
        if (policy.precheck() == PrecheckMode.REJECT) {
            throw new GuardRejectedException("FULL_SCAN", String.join("；", messages));
        }
        // 警告模式下继续执行，并把提示随结果返回
        warnings.addAll(messages);
    }

    // 字段列表超限时可能会中止流式连接，下一次元数据查询重新从池中借连接。
    private QueryResult metadata(String sql, List<Object> params, List<String> warnings) throws SQLException {
        CheckedSql checked = new CheckedSql(sql, StatementKind.SHOW, null, LimitChange.NONE, false, false);
        try (Connection conn = dataSource.getConnection()) {
            return run(conn, checked, params, warnings);
        }
    }

    // 绑定参数、设置超时和行数上限后执行，并整理结果
    QueryResult run(Connection conn, CheckedSql checked, List<Object> params, List<String> warnings)
            throws SQLException {
        // 超时、读取中途出错或收尾失败时这个连接不再放回连接池
        boolean evict = false;
        // 提前停止时连接已中止，之后关闭语句的错误不影响返回
        boolean aborted = false;
        QueryResult result = null;
        try (PreparedStatement ps = conn.prepareStatement(checked.sql())) {
            ps.setQueryTimeout(policy.timeoutSeconds());
            // 按方言逐行读取，超过总量上限时只保留能装下的完整行
            ps.setFetchSize(dialect.fetchSize());
            // 行数限制不在 SQL 里的语句（SHOW 等，或方言不改写的集合运算）用 setMaxRows 兜底；setMaxRows(0) 表示不限行数，
            // LIMIT 0 时同样按上限兜底。SQL 已带 LIMIT 时不设，MySQL 驱动就不会在执行前后来回发 SET SQL_SELECT_LIMIT
            if (!checked.limitInSql()) {
                ps.setMaxRows(checked.limit() != null && checked.limit() > 0 ? checked.limit() : policy.maxRows());
            }
            dialect.checkParameterCount(ps, params.size());
            for (int i = 0; i < params.size(); i++) {
                ps.setObject(i + 1, params.get(i));
            }
            ResultSet rs;
            try {
                rs = ps.executeQuery();
            } catch (SQLException e) {
                // 语法错、无此列这类错误在执行阶段就结束了，连接上没有残留，照常复用；超时被中断的连接不再复用
                evict = isTimeout(e);
                throw e;
            }
            ResultShaper.Shaped shaped;
            try {
                shaped = shaper.read(rs, checked, warnings);
            } catch (ToolUserException e) {
                // 字节上限不代表连接损坏。仅对关闭时会继续读完剩余行的驱动中止连接。
                if (dialect.drainsUnreadRowsOnClose()) {
                    abortRead(conn);
                } else {
                    evict = !closeResult(rs);
                }
                throw e;
            } catch (SQLException | RuntimeException e) {
                evict = true;
                throw e;
            }
            result = shaped.result();
            // 读到总量上限提前停止，而关闭结果集会把剩余的行全部读完（MySQL 流式读取）时：
            // 先标记驱逐再中止连接，直接丢掉没读的数据，不再在收尾时读完
            if (shaped.stoppedEarly() && dialect.drainsUnreadRowsOnClose()) {
                abortRead(conn);
                aborted = true;
                return result;
            }
            evict = !closeResult(rs);
            return result;
        } catch (SQLException e) {
            // 连接已中止，关闭语句时的错误在意料之中
            if (aborted) {
                logDiagnostic(LOG.atDebug(), dataSource, "中止连接后关闭语句失败", e);
                return result;
            }
            throw e;
        } finally {
            if (evict) {
                dataSource.evictConnection(conn);
            }
        }
    }

    // 关闭失败的连接不再复用，保留已经拿到的结果或原有的超限提示。
    private boolean closeResult(ResultSet rs) {
        try {
            rs.close();
            return true;
        } catch (SQLException e) {
            logDiagnostic(LOG.atDebug(), dataSource, "关闭结果集失败", e);
            return false;
        }
    }

    private void abortRead(Connection conn) {
        dataSource.evictConnection(conn);
        try {
            conn.abort(Runnable::run);
        } catch (SQLException e) {
            // 连接已驱逐，不让中止失败覆盖已有结果或原始的上限提示。
            logDiagnostic(LOG.atDebug(), dataSource, "中止连接失败", e);
        }
    }

    // 驱动消息和异常链可能带有凭据、地址或查询内容，连接器日志只保留异常类型和数字错误码。
    private static void logDiagnostic(LoggingEventBuilder log, HikariDataSource pool, String operation, Exception error) {
        String type = error.getClass().getName();
        if (error instanceof SQLException sql) {
            type += " (code=" + sql.getErrorCode() + ")";
        }
        log.log("数据源 {} {}，异常类型 {}", pool.getPoolName(), operation, type);
    }

    // 是否为查询超时：驱动计时超时、服务端按执行时间上限中断，或方言认出的超时
    private boolean isTimeout(SQLException e) {
        return e instanceof SQLTimeoutException || e.getErrorCode() == SERVER_EXECUTION_TIMEOUT
                || dialect.translate(e).filter(StatementTimeoutSignal.class::isInstance).isPresent();
    }

    // 把数据库异常映射为使用者能理解的错误，其余包装后交给上层脱敏
    RuntimeException translate(SQLException e) {
        return translate(dataSource, e);
    }

    private RuntimeException translate(HikariDataSource pool, SQLException e) {
        Optional<RuntimeException> byDialect = dialect.translate(e);
        // 方言认得的错误以方言为准；要透传给使用者的消息同样抹掉账号片段
        if (byDialect.isPresent()) {
            RuntimeException mapped = byDialect.get();
            // 方言认出的服务端超时，提示与驱动计时超时保持一致
            if (mapped instanceof StatementTimeoutSignal) {
                return timeout();
            }
            return mapped instanceof ToolUserException ? new ToolUserException(hideAccount(mapped.getMessage()))
                    : mapped;
        }
        // 查询超时：驱动计时超时，或服务端按执行时间上限（MySQL 3024）中断
        if (e instanceof SQLTimeoutException || e.getErrorCode() == SERVER_EXECUTION_TIMEOUT) {
            return timeout();
        }
        String state = e.getSQLState() == null ? "" : e.getSQLState();
        String message = e.getMessage() == null ? "" : e.getMessage();
        // Connector/J 取值转换失败（如非法日期转 Java 类型），只涉及查到的数据
        if (DRIVER_VALUE_CONVERSION.equals(state)) {
            return new ToolUserException(hideAccount(message));
        }
        // 连接和认证类错误可能带出地址和账号，不透传
        if (state.startsWith("08") || state.startsWith("28")) {
            return new IllegalStateException("数据源执行失败", e);
        }
        // 权限类错误不记录原文，返回时把其中的账号和客户端地址换成占位
        boolean hasAccount = ACCOUNT_IN_MESSAGE.matcher(message).find();
        if (PERMISSION_CODES.contains(e.getErrorCode()) || hasAccount) {
            logDiagnostic(LOG.atWarn(), pool, "权限错误", e);
            // 是权限错误码但找不到账号片段时，不确定原文里有什么，返回固定提示
            return new ToolUserException(hasAccount ? hideAccount(message) : PERMISSION_DENIED);
        }
        // 连接池等待超时；带 cause 的是真实的连接失败，不当作繁忙处理
        if (e instanceof SQLTransientConnectionException && e.getCause() == null) {
            return new ToolUserException("数据源繁忙，请稍后重试");
        }
        // 语法、占位符、子查询多行、数据越界、排序规则冲突等，信息只涉及使用者自己的 SQL
        if (isUsersOwnSqlError(e, state)) {
            return new ToolUserException(hideAccount(message));
        }
        // 其他错误可能带出地址或账号，不放进 ToolUserException
        return new IllegalStateException("数据源执行失败", e);
    }

    // 语法、占位符、子查询多行、数据越界、排序规则冲突等，信息只涉及使用者自己的 SQL
    private static boolean isUsersOwnSqlError(SQLException e, String state) {
        return !(e instanceof SQLTransientException) && (e instanceof SQLSyntaxErrorException
                || state.length() >= 2 && USER_STATE_CLASSES.contains(state.substring(0, 2))
                || state.equals("HY000") && USER_HY000_CODES.contains(e.getErrorCode()));
    }

    // 查询超时的统一提示，带上超时秒数
    private ToolUserException timeout() {
        return new ToolUserException("查询超时（超过 " + policy.timeoutSeconds() + " 秒），已中断");
    }

    // 把消息里所有 'user'@'host' 片段换成占位
    private static String hideAccount(String message) {
        return ACCOUNT_IN_MESSAGE.matcher(message).replaceAll(ACCOUNT_HIDDEN);
    }
}
