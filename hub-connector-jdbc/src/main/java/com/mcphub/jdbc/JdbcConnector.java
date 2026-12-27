package com.mcphub.jdbc;

import com.mcphub.core.Connector;
import com.mcphub.core.ConnectorHandle;
import com.mcphub.core.DataPermission;
import com.mcphub.core.DatasourceDef;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.PrecheckMode;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 关系库连接器的公共实现：用 Hikari 连接池打开只读连接，支持写操作的方言另有一个懒加载的可写连接池，
 * 方言差异由子类通过 {@link SqlDialect} 提供。
 */
public abstract class JdbcConnector implements Connector {

    // 每个数据源最多的连接数
    private static final int MAX_POOL_SIZE = 5;
    // 每个数据源可写连接池最多的连接数
    private static final int MAX_WRITE_POOL_SIZE = 2;
    // 获取连接的等待毫秒数
    private static final long CONNECTION_TIMEOUT_MS = 5000;
    // 连接池初始化时保留一个空闲连接：初始化探测用的连接留给 open 里的首次取连接，打开数据源只握手一次
    private static final int OPENING_MIN_IDLE = 1;

    // 预热护栏用的语句：带表名和条件，走一遍解析、遍历、打印和词法检查
    private static final String WARM_UP_SQL = "SELECT a FROM t WHERE b = 1";
    private static final SchemaScope WARM_UP_SCOPE = new SchemaScope(null, Set.of());
    // 预热用的权限：只允许 SELECT，不限库
    private static final DataPermission WARM_UP_PERMISSION = new DataPermission(Set.of("SELECT"), Set.of(), Set.of(),
            false);
    private static final GuardPolicy WARM_UP_POLICY = new GuardPolicy(200, 1000, 10, PrecheckMode.OFF, 100000L, 1000,
            2000, 256 * 1024, false, List.of());

    /**
     * 子类的方言。
     *
     * @return 方言
     */
    protected abstract SqlDialect dialect();

    @Override
    public final String toolGroup() {
        return "sql";
    }

    @Override
    public boolean supportsWrite() {
        return dialect().supportsWrite();
    }

    @Override
    public boolean schemaCaseSensitive() {
        return dialect().schemaCaseSensitive();
    }

    /**
     * 允许访问的库取自数据源配置里的库范围，与句柄打开后护栏使用的 {@link SchemaScope} 同一个来源。
     */
    @Override
    public Set<String> allowedSchemas(Map<String, String> config) {
        return SchemaScope.fromConfig(config).allowed();
    }

    @Override
    public Set<String> systemSchemas() {
        return dialect().systemSchemas();
    }

    /**
     * 与 {@link #allowedSchemas} 同一个来源：数据源配置里的库范围。
     */
    @Override
    public boolean systemSchemasReadable(Map<String, String> config) {
        return SchemaScope.fromConfig(config).systemSchemasReadable();
    }

    /**
     * 预热 SQL 护栏：解析一条简单 SQL，让解析器等类在启动时加载完，首次真实调用不再多花约 200 毫秒。由自动配置在启动时调用。
     */
    public void warmUp() {
        new SqlGuard(dialect()).check(WARM_UP_SQL, WARM_UP_SCOPE, WARM_UP_POLICY,
                new SqlAccess(WARM_UP_PERMISSION, false));
    }

    @Override
    public JdbcHandle open(DatasourceDef def, GuardPolicy policy) {
        // 不带配置的构造方式下连接池在首次取连接时才初始化，失败时由下面统一关闭
        HikariDataSource ds = new HikariDataSource();
        try {
            configure(ds, def, policy);
            // 打开时立即取一次连接：连接池初始化时自己探测，数据源不可达或密码错误时很快在这里失败；
            // 探测成功的连接留在池里，正好给这次取连接用
            try (Connection ignored = ds.getConnection()) {
                // 打开后不再常驻空闲连接
                ds.getHikariConfigMXBean().setMinimumIdle(0);
                // 可写连接池等第一次写操作时才创建，读请求永远只用这里的只读连接池
                return new JdbcHandle(ds, () -> newWriteDataSource(def, policy), dialect(), policy,
                        SchemaScope.fromConfig(def.config()));
            }
        } catch (SQLException | RuntimeException e) {
            // 失败时不留下半成品连接池；原因保留在 cause 里，消息不带地址和账号
            ConnectorHandle.closePool(ds::close);
            throw new IllegalStateException("数据源连接失败", driverCause(e));
        }
    }

    // 连接池的初始化异常、取连接超时把驱动的连接或认证错误包在 cause 里，取出它，管理端测试连接据此显示驱动信息
    private static Throwable driverCause(Throwable e) {
        for (Throwable x = e; x != null; x = x.getCause()) {
            if (x instanceof SQLException && !(x instanceof SQLTransientConnectionException)) {
                return x;
            }
        }
        return e;
    }

    /**
     * 按数据源创建尚未初始化的连接池。只给测试用（包内可见），检查连接池配置；open 自己不调用它。
     *
     * @param def    数据源定义
     * @param policy 护栏策略
     * @return 连接池，由调用方关闭
     */
    HikariDataSource newDataSource(DatasourceDef def, GuardPolicy policy) {
        HikariDataSource ds = new HikariDataSource();
        configure(ds, def, policy);
        return ds;
    }

    /**
     * 按数据源创建尚未初始化的可写连接池，首次取连接时才建立连接。包内可见，由句柄在第一次写操作时调用，测试也用它检查配置。
     *
     * @param def    数据源定义
     * @param policy 护栏策略
     * @return 可写连接池，由句柄关闭
     */
    HikariDataSource newWriteDataSource(DatasourceDef def, GuardPolicy policy) {
        HikariDataSource ds = new HikariDataSource();
        ds.setJdbcUrl(dialect().jdbcUrl(def, policy, true));
        account(ds, def);
        ds.setMaximumPoolSize(MAX_WRITE_POOL_SIZE);
        // 写操作不常有，不常驻空闲连接
        ds.setMinimumIdle(0);
        ds.setConnectionTimeout(CONNECTION_TIMEOUT_MS);
        // 可写、手动提交：句柄在事务里执行，按影响行数决定提交还是回滚
        ds.setReadOnly(false);
        ds.setAutoCommit(false);
        // 首次取连接时才初始化，数据源不可达时由那次写操作报错
        ds.setInitializationFailTimeout(-1);
        ds.setPoolName("hub-w-" + def.code());
        return ds;
    }

    // 连接账号和密码
    private static void account(HikariDataSource ds, DatasourceDef def) {
        ds.setUsername(def.config().get("username"));
        ds.setPassword(def.secrets() == null ? null : def.secrets().get("password"));
    }

    // 连接地址、账号和池参数
    private void configure(HikariDataSource ds, DatasourceDef def, GuardPolicy policy) {
        ds.setJdbcUrl(dialect().jdbcUrl(def, policy));
        account(ds, def);
        ds.setMaximumPoolSize(MAX_POOL_SIZE);
        // 初始化探测（initializationFailTimeout 用默认值，失败立即报错）的连接在最小空闲为 0 时会被断开，
        // 首次取连接只能再握手一次；打开时设为 1 把它留下，打开成功后再调回 0
        ds.setMinimumIdle(OPENING_MIN_IDLE);
        ds.setConnectionTimeout(CONNECTION_TIMEOUT_MS);
        // 只读连接池：方言把只读状态同步到服务端，连经由存储函数等途径的写入也被挡住
        ds.setReadOnly(true);
        ds.setConnectionInitSql(dialect().readConnectionInitSql(def));
        ds.setPoolName("hub-" + def.code());
    }
}
