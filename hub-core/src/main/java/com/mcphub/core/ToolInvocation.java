package com.mcphub.core;

import java.util.Map;

/**
 * 一次工具调用的上下文。
 *
 * @param caller     调用方
 * @param datasource 数据源定义，不针对数据源的工具为 null
 * @param handle     连接句柄，不针对数据源的工具为 null
 * @param policy     护栏策略，不针对数据源的工具为 null
 * @param args       调用参数
 * @param permission 调用方在数据源上的有效数据权限，不针对数据源的工具为 null
 */
public record ToolInvocation(Caller caller, DatasourceDef datasource, ConnectorHandle handle, GuardPolicy policy,
                             Map<String, Object> args, DataPermission permission) {
}
