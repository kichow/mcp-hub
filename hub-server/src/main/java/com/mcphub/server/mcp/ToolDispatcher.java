package com.mcphub.server.mcp;

import com.mcphub.core.Args;
import com.mcphub.core.Caller;
import com.mcphub.core.Connector;
import com.mcphub.core.ConnectorHandle;
import com.mcphub.core.DataPermission;
import com.mcphub.core.DatasourceDef;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.GuardRejectedException;
import com.mcphub.core.HubTool;
import com.mcphub.core.ToolInvocation;
import com.mcphub.core.ToolResult;
import com.mcphub.core.ToolUserException;
import com.mcphub.server.SecretRedaction;
import com.mcphub.server.admin.PermissionService;
import com.mcphub.server.audit.AuditWriter;
import com.mcphub.server.runtime.ConnectorRegistry;
import com.mcphub.server.runtime.DatasourceRuntime;
import com.mcphub.server.store.AuditRow;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 工具调用的统一入口：找工具、解析数据源、校验授权和分组、取句柄、执行、写审计，并把异常映射成返回给客户端的消息。
 */
@Component
public class ToolDispatcher {

    private static final Logger LOG = LoggerFactory.getLogger(ToolDispatcher.class);
    // 审计表 datasource_code 列的长度，调用方传入的编码超长时截断，避免审计写入失败
    private static final int MAX_CODE = 64;
    // sql 参数超长时沿用护栏的「无法解析」类别：语句太长，平台拒绝解析
    static final String SQL_TOO_LONG_RULE = "PARSE_ERROR";
    // 未授权、不存在、已停用统一的提示，调用方无法据此枚举数据源编码
    private static final String UNAVAILABLE = "数据源 %s 不存在、已停用或无权访问";
    // 数据源不存在时用来做等价授权查询的主键，不会命中任何授权
    private static final long MISSING_DATASOURCE_ID = 0L;
    // 嵌套参数逐层检查的最大深度
    private static final int MAX_DEPTH = 8;

    private final ConnectorRegistry registry;
    private final DatasourceRuntime runtime;
    private final PermissionService permissions;
    private final AuditWriter audit;
    private final DispatchLimits limits;

    /**
     * 使用默认参数上限，供测试使用。
     */
    public ToolDispatcher(ConnectorRegistry registry, DatasourceRuntime runtime, PermissionService permissions,
                          AuditWriter audit) {
        this(registry, runtime, permissions, audit, DispatchLimits.defaults());
    }

    @Autowired
    public ToolDispatcher(ConnectorRegistry registry, DatasourceRuntime runtime, PermissionService permissions,
                          AuditWriter audit, DispatchLimits limits) {
        this.registry = registry;
        this.runtime = runtime;
        this.permissions = permissions;
        this.audit = audit;
        this.limits = limits;
    }

    /**
     * 执行一次工具调用；除未知工具外，每次调用恰好写一条审计。
     * 入口生成一个请求编号，通用错误提示、服务端日志和审计记录都用这同一个值。
     *
     * @param toolName 工具名
     * @param args     调用参数，可为 null
     * @param caller   调用方
     * @param clientIp 客户端 IP
     * @return 成功为 {"result", "rowCount"?, "warnings"?}，失败为 {"error", "rule"?}，都带本次的请求编号
     */
    public DispatchOutcome dispatch(String toolName, Map<String, Object> args, Caller caller, String clientIp) {
        // 每次调用只生成一次请求编号，成功、拒绝、出错都记进审计
        String requestId = UUID.randomUUID().toString();
        HubTool tool = registry.tool(toolName).orElse(null);
        // 未知工具没有执行任何东西，名称又由客户端任意给出，直接返回错误、不记审计
        if (tool == null) {
            return failure(new ToolUserException("未知工具 " + toolName).getMessage(), null, requestId);
        }
        Map<String, Object> a = args == null ? Map.of() : args;
        long start = System.nanoTime();
        String code = null;
        DatasourceDef def = null;
        ToolResult result = null;
        // 默认按出错记审计，异常未被下面任何分支识别（如 Error）时也有记录
        String outcome = "ERROR";
        String rule = null;
        String message = null;
        try {
            ConnectorHandle handle = null;
            GuardPolicy policy = null;
            // 不针对数据源的工具没有数据权限
            DataPermission permission = null;
            // 针对数据源的工具：解析数据源、校验分组和授权、取句柄
            if (tool.toolGroup() != null) {
                code = Args.requireString(a, "datasource");
                String c = code;
                def = runtime.find(c).orElse(null);
                if (def == null) {
                    // 不存在时也做一次与授权检查等价的查库，未授权和不存在的响应耗时没有可测的差别
                    permissions.granted(caller, MISSING_DATASOURCE_ID);
                    throw new ToolUserException(UNAVAILABLE.formatted(c));
                }
                // 先校验授权再看分组，未授权的调用方得不到数据源的任何信息（包括类型和是否存在）；审计里未授权单独标记为 DENIED
                permission = permissions.effective(caller, def).orElse(null);
                if (permission == null) {
                    outcome = "DENIED";
                    throw new ToolUserException(UNAVAILABLE.formatted(code));
                }
                checkGroup(tool, def);
                checkArgs(tool, a);
                // 长度检查在打开连接之前
                checkLimits(a);
                policy = runtime.policy(def);
                handle = runtime.handle(def);
            } else {
                checkLimits(a);
            }
            // 工具按调用方在数据源上的有效权限执行
            result = tool.call(new ToolInvocation(caller, def, handle, policy, a, permission));
            outcome = "SUCCESS";
            return success(result, requestId);
        } catch (GuardRejectedException e) {
            // 护栏拒绝：消息和规则原样返回
            outcome = "REJECTED";
            rule = e.rule();
            message = e.getMessage();
            return failure(message, rule, requestId);
        } catch (ToolUserException e) {
            // 使用方式错误：消息原样返回；未授权时 outcome 已是 DENIED
            message = e.getMessage();
            return failure(message, null, requestId);
        } catch (Throwable e) {
            // 中断不能被吞掉：异常链里有 InterruptedException 时恢复线程的中断标记
            if (interrupted(e)) {
                Thread.currentThread().interrupt();
            }
            // 只返回带请求编号的通用描述。服务端保留诊断信息，但先遮盖驱动异常中出现的凭据。
            if (def != null && def.secrets() != null && !def.secrets().isEmpty()) {
                LOG.error("工具调用失败，请求编号 {}，工具 {}，数据源 {}\n{}",
                        requestId, tool.name(), code, SecretRedaction.trace(e, def.secrets()));
            } else {
                LOG.error("工具调用失败，请求编号 {}，工具 {}，数据源 {}", requestId, tool.name(), code, e);
            }
            message = internalError(requestId);
            return failure(message, null, requestId);
        } finally {
            int durationMs = (int) ((System.nanoTime() - start) / 1_000_000);
            try {
                audit.write(new AuditRow(caller.tokenId(), caller.userName(), tool.name(),
                        def == null ? null : def.id(), def == null ? cut(code) : def.code(),
                        def == null ? null : def.env().code(), auditText(tool, a), durationMs,
                        result == null ? null : result.rowCount(), outcome, rule, message, clientIp, requestId,
                        result == null ? null : result.statementKind(), result == null ? null : result.affectedRows(),
                        caller.adminId(), caller.adminName()));
            } catch (Throwable e) {
                // 审计组装或提交失败只记错误日志，不能替换已经确定的调用结果
                LOG.error("提交审计失败：工具 {}，数据源 {}，结果 {}", tool.name(), code, outcome, e);
            }
        }
    }

    /**
     * 返回给客户端的通用错误描述，只带请求编号，原始异常由调用方写进服务端日志。
     *
     * @param requestId 请求编号
     * @return 错误描述
     */
    static String internalError(String requestId) {
        return "数据源连接或执行失败，请联系管理员查看服务端日志（请求编号 " + requestId + "）";
    }

    // 沿异常链查找 InterruptedException，层数设上限防止异常链成环
    private static boolean interrupted(Throwable e) {
        int depth = 0;
        for (Throwable t = e; t != null && depth < 20; t = t.getCause(), depth++) {
            if (t instanceof InterruptedException) {
                return true;
            }
        }
        return false;
    }

    // 工具分组与数据源连接器的分组必须一致，否则提示应使用的工具
    private void checkGroup(HubTool tool, DatasourceDef def) {
        Connector connector = registry.find(def.type()).orElseThrow(
                () -> new ToolUserException("数据源 " + def.code() + " 的类型 " + def.type() + " 暂不支持"));
        if (!tool.toolGroup().equals(connector.toolGroup())) {
            throw new ToolUserException("数据源 " + def.code() + " 是 " + def.type() + " 类型，请使用 "
                    + connector.toolGroup() + "_* 工具");
        }
    }

    /**
     * 打开连接前按入参 Schema 检查必填参数和数组参数，参数错误不必等连接成功才发现。
     *
     * @param tool 工具
     * @param args 调用参数
     */
    private static void checkArgs(HubTool tool, Map<String, Object> args) {
        Map<String, Object> schema = tool.inputSchema();
        // 必填参数缺失或为空白时提示缺少参数
        if (schema.get("required") instanceof List<?> required) {
            required.forEach(k -> Args.requireString(args, String.valueOf(k)));
        }
        // 声明为数组的参数传了别的类型时提示必须是数组
        if (schema.get("properties") instanceof Map<?, ?> props) {
            props.forEach((k, v) -> {
                if (v instanceof Map<?, ?> p && "array".equals(p.get("type"))) {
                    Args.list(args, String.valueOf(k));
                }
            });
        }
    }

    /**
     * 参数长度检查：sql 超过 hub.guard.max-sql-chars 按护栏拒绝，其他字符串（含数组和对象里的）超过 MAX_ARG_CHARS 按参数错误。
     *
     * @param args 调用参数
     */
    private void checkLimits(Map<String, Object> args) {
        if (args.get("sql") instanceof String sql && limits.maxSqlChars() > 0 && sql.length() > limits.maxSqlChars()) {
            throw new GuardRejectedException(SQL_TOO_LONG_RULE, "SQL 长度 " + sql.length() + " 个字符，超过上限 "
                    + limits.maxSqlChars() + " 个字符，请精简语句或分多次查询");
        }
        args.forEach((k, v) -> {
            if (!"sql".equals(k) && tooLong(v, 0)) {
                throw new ToolUserException("参数 " + k + " 过长（超过 " + DispatchLimits.MAX_ARG_CHARS + " 个字符）");
            }
        });
    }

    // 递归检查字符串、数组和对象里的字符串，深度设上限
    private static boolean tooLong(Object v, int depth) {
        if (v instanceof String s) {
            return s.length() > DispatchLimits.MAX_ARG_CHARS;
        }
        if (depth >= MAX_DEPTH) {
            return false;
        }
        if (v instanceof List<?> l) {
            return l.stream().anyMatch(e -> tooLong(e, depth + 1));
        }
        if (v instanceof Map<?, ?> m) {
            return m.values().stream().anyMatch(e -> tooLong(e, depth + 1));
        }
        return false;
    }

    // 审计文本由工具决定。生成失败不能绕过工具对敏感参数的过滤。
    private static String auditText(HubTool tool, Map<String, Object> args) {
        try {
            return tool.auditText(args);
        } catch (RuntimeException e) {
            return HubTool.AUDIT_UNAVAILABLE;
        }
    }

    private static String cut(String s) {
        return s == null || s.length() <= MAX_CODE ? s : s.substring(0, MAX_CODE);
    }

    // 成功结果：空的行数和警告省略
    private static DispatchOutcome success(ToolResult r, String requestId) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("result", r.content());
        if (r.rowCount() != null) {
            m.put("rowCount", r.rowCount());
        }
        if (r.warnings() != null && !r.warnings().isEmpty()) {
            m.put("warnings", r.warnings());
        }
        return new DispatchOutcome(false, m, requestId);
    }

    // 错误结果：规则只在护栏拒绝时出现
    private static DispatchOutcome failure(String message, String rule, String requestId) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("error", message);
        if (rule != null) {
            m.put("rule", rule);
        }
        return new DispatchOutcome(true, m, requestId);
    }
}
