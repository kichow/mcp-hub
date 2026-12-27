package com.mcphub.jdbc;

/**
 * 护栏识别的语句类型：读类 SELECT、SHOW、DESCRIBE、EXPLAIN，写类 INSERT、UPDATE、DELETE。
 */
public enum StatementKind {
    SELECT(false),
    SHOW(false),
    DESCRIBE(false),
    EXPLAIN(false),
    INSERT(true),
    UPDATE(true),
    DELETE(true);

    // 是否会修改数据
    private final boolean write;

    StatementKind(boolean write) {
        this.write = write;
    }

    /**
     * 是否为写类语句。
     *
     * @return 写类语句时为 true
     */
    public boolean write() {
        return write;
    }

    /**
     * 权限里使用的语句关键字。
     *
     * @return 大写关键字
     */
    public String keyword() {
        return name();
    }
}
