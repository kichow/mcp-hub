package com.mcphub.server.store;

/**
 * hub_datasource 表的原始行，密文未解密。
 */
record DatasourceRow(long id, String code, String name, String type, String env, String config,
                     String secretConfig, String guard, boolean enabled, String remark, long version) {
}
