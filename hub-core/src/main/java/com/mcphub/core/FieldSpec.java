package com.mcphub.core;

import java.util.List;

/**
 * 连接器配置字段的描述，管理端据此渲染表单。
 *
 * @param key          配置键
 * @param label        展示名称
 * @param type         字段类型
 * @param required     是否必填
 * @param secret       是否为密文字段（加密存储，不回显）
 * @param defaultValue 默认值，可为 null
 * @param options      SELECT 类型的可选项，其他类型可为空
 * @param hint         填写提示
 * @param endpoint     是否属于连接地址或账号；修改这类字段后必须重新填写密文，不能用于密文字段
 * @param exposed      是否在 list_datasources 中返回给工具使用者；不能用于密文字段
 */
public record FieldSpec(String key, String label, FieldType type, boolean required, boolean secret,
                        String defaultValue, List<String> options, String hint, boolean endpoint, boolean exposed) {
}
