package com.mcphub.core;

import java.util.Map;

/**
 * 数据源定义，由运行时从平台库加载后交给连接器。
 *
 * @param id            主键
 * @param code          业务编码，工具调用时用它指定数据源
 * @param name          展示名称
 * @param type          连接器类型，对应 {@link Connector#type()}
 * @param env           所属环境
 * @param remark        备注
 * @param config        非敏感配置
 * @param secrets       已解密的敏感配置，不得进入日志、审计和返回
 * @param guard         护栏覆盖项
 * @param enabled       是否启用
 * @param secretsBroken 密文无法解密（如主密钥变更）
 * @param version       乐观锁版本，配置变更时递增
 */
public record DatasourceDef(long id, String code, String name, String type, Env env, String remark,
                            Map<String, String> config, Map<String, String> secrets, GuardOverrides guard,
                            boolean enabled, boolean secretsBroken, long version) {

    /**
     * 字符串形式不包含密文取值，只列出密文的键，防止进入日志。
     *
     * @return 脱敏后的字符串
     */
    @Override
    public String toString() {
        // secrets 只输出键，不输出值
        return "DatasourceDef[id=" + id + ", code=" + code + ", name=" + name + ", type=" + type + ", env=" + env
                + ", remark=" + remark + ", config=" + config + ", secrets="
                + (secrets == null ? null : secrets.keySet()) + ", guard=" + guard + ", enabled=" + enabled
                + ", secretsBroken=" + secretsBroken + ", version=" + version + "]";
    }
}
