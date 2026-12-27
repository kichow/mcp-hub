package com.mcphub.jdbc;

import com.alibaba.druid.sql.ast.SQLObject;
import com.alibaba.druid.sql.ast.SQLOver;
import com.alibaba.druid.sql.ast.statement.SQLSelect;
import com.alibaba.druid.sql.ast.statement.SQLSelectQueryBlock;
import java.util.ArrayList;
import java.util.List;

/**
 * Druid 1.2.28 通用语法树节点的 accept 不会遍历、但会打印进 SQL 的子节点。完整遍历语法树的访问器在进入这些节点时
 * 要自己遍历这里列出的子节点，否则其中的子查询、表引用、限定引用都检查不到。
 * <p>
 * 只列通用节点漏掉的字段；方言专有节点（如 MySQL 查询块的 WITH、QUALIFY）由方言的访问器补上。
 */
public final class UnvisitedChildren {

    private UnvisitedChildren() {
    }

    /**
     * 取节点上 accept 不会遍历的子节点。
     *
     * @param node 刚进入的节点
     * @return 需要另外遍历的子节点，没有时为空列表
     */
    public static List<SQLObject> of(SQLObject node) {
        List<SQLObject> children = new ArrayList<>();
        switch (node) {
            // 窗口的起止边界，如 ROWS BETWEEN 1 + (SELECT ...) PRECEDING
            case SQLOver over -> {
                add(children, over.getWindowingBetweenBegin());
                add(children, over.getWindowingBetweenEnd());
            }
            // 括号查询外层的 LIMIT、OFFSET，如 (SELECT ...) LIMIT 1 OFFSET (SELECT ...)
            case SQLSelect select -> add(children, select.getLimit());
            // ORDER SIBLINGS BY、CLUSTER BY、FOR UPDATE OF
            case SQLSelectQueryBlock block -> {
                add(children, block.getOrderBySiblings());
                if (block.getClusterBy() != null) {
                    children.addAll(block.getClusterBy());
                }
                if (block.getForUpdateOf() != null) {
                    children.addAll(block.getForUpdateOf());
                }
            }
            default -> {
            }
        }
        return children;
    }

    /**
     * 子节点不为空时加入列表。
     *
     * @param children 列表
     * @param child    子节点
     */
    private static void add(List<SQLObject> children, SQLObject child) {
        if (child != null) {
            children.add(child);
        }
    }
}
