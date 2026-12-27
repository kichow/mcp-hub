package com.mcphub.xxljob;

import com.mcphub.core.ConnectorHandle;
import com.mcphub.core.DatasourceDef;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.MessagePayload;
import com.mcphub.core.ResultPage;
import com.mcphub.core.ToolResult;
import com.mcphub.core.ToolUserException;
import com.mcphub.xxljob.XxlJobConnector.Settings;
import com.mcphub.xxljob.XxlJobToolProvider.Operation;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.util.Map;
import java.util.Set;

/** 独立的只读连接池。使用单条带范围条件的查询，避免先查 ID 再查详情时权限范围改变。 */
final class XxlJobHandle implements ConnectorHandle {
    private final HikariDataSource pool = new HikariDataSource();
    private final Settings settings;
    private final GuardPolicy policy;
    private final JobSchema schema;

    XxlJobHandle(DatasourceDef def, Settings settings, GuardPolicy policy) {
        this.settings = settings;
        this.policy = policy;
        try {
            int timeout = policy.timeoutSeconds() * 1000;
            int connect = Math.min(5000, timeout);
            pool.setJdbcUrl("jdbc:mysql://" + settings.server().authority() + "/" + settings.database()
                    + "?sslMode=" + settings.tls() + "&connectTimeout=" + connect + "&socketTimeout=" + (timeout + 2000)
                    + "&sessionVariables=max_execution_time=" + timeout
                    + "&readOnlyPropagatesToServer=true&useServerPrepStmts=true&tinyInt1isBit=false"
                    + "&allowMultiQueries=false&allowLoadLocalInfile=false&autoDeserialize=false");
            pool.setUsername(def.config().get("username"));
            pool.setPassword(def.secrets().get("password"));
            pool.setMaximumPoolSize(3);
            pool.setMinimumIdle(0);
            pool.setConnectionTimeout(connect);
            pool.setInitializationFailTimeout(-1);
            pool.setReadOnly(true);
            pool.setPoolName("hub-xxljob-" + def.code());
            try (var connection = pool.getConnection()) {
                schema = JobSchema.detect(connection, policy.timeoutSeconds());
            }
        } catch (SQLException | RuntimeException e) {
            close();
            throw failure(e);
        }
    }

    @Override
    public void ping() {
        // 三种投影涵盖要用的所有列，使用空结果核实列权限，不取任何业务行。
        try (var c = pool.getConnection(); var stmt = c.createStatement()) {
            stmt.setQueryTimeout(policy.timeoutSeconds());
            for (var op : new Operation[] {Operation.LIST_EXECUTORS, Operation.GET_JOB, Operation.GET_LOG}) {
                try (var ignored = stmt.executeQuery(schema.select(op, settings.allowMessage()) + " WHERE 1=0")) {
                    // 只有显式开启执行结果消息才要求 handle_msg 的读取权限。
                }
            }
        } catch (SQLException e) {
            throw failure(e);
        }
    }

    ToolResult query(Operation op, Map<String, Object> args, Set<String> mine) {
        int limit = op.detail() ? 1 : ResultPage.requested(args.get("limit"), policy);
        var page = new ResultPage(policy, limit, Map.of());
        var query = JobQuery.build(schema, settings, op, args, mine, page.limit());
        var reader = new JobRows(settings.zone(), page, new MessagePayload(policy, page));
        try (var c = pool.getConnection(); var stmt = c.prepareStatement(query.sql())) {
            stmt.setQueryTimeout(policy.timeoutSeconds());
            for (int i = 0; i < query.bindings().size(); i++) {
                stmt.setObject(i + 1, query.bindings().get(i));
            }
            try (var rows = stmt.executeQuery()) {
                while (rows.next()) {
                    if (page.full()) {
                        page.truncate();
                        break;
                    }
                    if (!page.add(reader.read(rows, op, query.includeMessage()))) {
                        break;
                    }
                }
            }
            return page.finish();
        } catch (SQLException e) {
            throw failure(e);
        }
    }

    // JDBC 原始异常可能包含主机、库名、账号、查询和参数，不进入 MCP 响应或审计。
    private static RuntimeException failure(Exception e) {
        if (e instanceof SQLException sql) {
            if (sql instanceof SQLTimeoutException || sql.getErrorCode() == 3024) {
                return new ToolUserException("XXL-JOB 查询超时，请缩短时间范围或指定任务");
            }
            if (sql.getErrorCode() == 1142 || sql.getErrorCode() == 1143 || sql.getErrorCode() == 1146
                    || sql.getErrorCode() == 1054) {
                return new IllegalStateException("请检查 XXL-JOB 调度表、字段和只读账号的查询权限");
            }
        }
        return new IllegalStateException("无法读取 XXL-JOB 调度库，请检查地址、TLS、凭据、表结构和权限");
    }

    @Override
    public void close() {
        ConnectorHandle.closePool(pool::close);
    }
}
