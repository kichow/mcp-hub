package com.mcphub.jdbc;

/**
 * 结果集里一列的读取方式，由方言按列类型决定，每次查询每列只算一次。
 */
public enum ColumnRead {
    // 用 getObject 取驱动给的 Java 对象；大对象（Clob、Blob）只读需要的部分，驱动私有类型转成字符串
    OBJECT,
    // 用 getString 取服务端原文，用于驱动转 Java 类型会失败或失真的列（如 MySQL 的零日期、超过 24 小时的 TIME）
    STRING,
    // 按无符号二进制位串读成整数（如 MySQL 的 BIT(n)）
    UNSIGNED_BITS,
    // 用字符流只读开头需要的字符，不把整段文本转成字符串
    CHARACTER_STREAM,
    // 用字节流只数长度，不复制内容
    BINARY_LENGTH
}
