package com.mcphub.jdbc;

/**
 * 结果集的一列。
 *
 * @param name 列名，有别名时是别名
 * @param type 数据库端的类型名
 */
public record Column(String name, String type) {
}
