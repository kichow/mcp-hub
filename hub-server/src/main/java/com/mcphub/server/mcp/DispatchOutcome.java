package com.mcphub.server.mcp;

/**
 * 一次工具分发的结果，由 MCP 入口序列化成文本内容。
 *
 * @param error     是否为错误结果
 * @param content   成功时为 {"result", "rowCount"?, "warnings"?}，错误时为 {"error", "rule"?}
 * @param requestId 本次调用的请求编号，与审计记录、通用错误提示里的一致
 */
public record DispatchOutcome(boolean error, Object content, String requestId) {
}
