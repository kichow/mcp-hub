package com.mcphub.core;

import java.util.Map;
import tools.jackson.core.JacksonException;

/**
 * 对外暴露给 MCP 客户端的一个工具。
 */
public interface HubTool {

    /** 无法按工具约定整理审计内容时，禁止回退到完整参数。 */
    String AUDIT_UNAVAILABLE = "审计摘要生成失败";

    /**
     * 工具名称。
     *
     * @return 工具名
     */
    String name();

    /**
     * 工具描述，展示给 MCP 客户端。
     *
     * @return 描述文本
     */
    String description();

    /**
     * 入参的 JSON Schema。
     *
     * @return JSON Schema 对象
     */
    Map<String, Object> inputSchema();

    /**
     * 工具所属分组，用于匹配数据源。
     *
     * @return 分组名；返回 null 表示该工具不针对数据源
     */
    String toolGroup();

    /**
     * 是否只读：只读工具不修改数据，MCP 工具定义里据此标注 readOnlyHint；会修改数据的工具覆盖为 false。
     *
     * @return 默认 true
     */
    default boolean readOnly() {
        return true;
    }

    /** 用于禁止额外参数的数据源工具。先确认调用权限，再按当前操作的声明检查参数名。 */
    default void checkDatasourceArguments(ToolInvocation inv, String unsupportedMessage) {
        if (inv.permission() == null) {
            throw new IllegalStateException("缺少调用方的数据权限");
        }
        if (!(inputSchema().get("properties") instanceof Map<?, ?> fields)) {
            throw new IllegalStateException("工具未声明参数字段");
        }
        if (!fields.keySet().containsAll(inv.args().keySet())) {
            throw new ToolUserException(unsupportedMessage);
        }
    }

    /**
     * 审计里记录的调用内容，默认是参数的 JSON。
     *
     * @param args 调用参数
     * @return 审计文本
     */
    default String auditText(Map<String, Object> args) {
        try {
            // 参数序列化为 JSON 作为审计文本
            return Json.MAPPER.writeValueAsString(args);
        } catch (JacksonException e) {
            return AUDIT_UNAVAILABLE;
        }
    }

    /**
     * 执行工具。
     *
     * @param inv 调用上下文
     * @return 工具结果
     */
    ToolResult call(ToolInvocation inv);

    /**
     * 持有共享的 JSON 序列化器，避免接口字段对外公开。
     */
    final class Json {

        private static final tools.jackson.databind.json.JsonMapper MAPPER =
                tools.jackson.databind.json.JsonMapper.builder().build();

        private Json() {
        }
    }
}
