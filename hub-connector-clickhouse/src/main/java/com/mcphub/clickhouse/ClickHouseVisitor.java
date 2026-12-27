package com.mcphub.clickhouse;

import com.alibaba.druid.sql.ast.SQLLimit;
import com.alibaba.druid.sql.ast.SQLName;
import com.alibaba.druid.sql.ast.SQLObject;
import com.alibaba.druid.sql.ast.expr.SQLCharExpr;
import com.alibaba.druid.sql.ast.expr.SQLInListExpr;
import com.alibaba.druid.sql.ast.expr.SQLMethodInvokeExpr;
import com.alibaba.druid.sql.ast.statement.SQLExprTableSource;
import com.alibaba.druid.sql.dialect.clickhouse.ast.CKSelectQueryBlock;
import com.alibaba.druid.sql.dialect.clickhouse.visitor.CKASTVisitor;
import com.mcphub.core.GuardRejectedException;
import com.mcphub.jdbc.SqlGuard;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;

/** 补齐 Druid 未遍历的 ClickHouse 子句，拒绝共享护栏无法约束的访问方式。 */
final class ClickHouseVisitor implements CKASTVisitor {

    private static final Set<String> GENERATORS = Set.of("numbers", "numbers_mt", "generate_series");
    private static final Set<String> IN_FUNCTIONS = Set.of("in", "notin", "globalin", "globalnotin");
    private final Consumer<SQLObject> onEnter;

    ClickHouseVisitor(Consumer<SQLObject> onEnter) {
        this.onEnter = onEnter;
    }

    @Override
    public void preVisit(SQLObject node) {
        onEnter.accept(node);
        if (node instanceof CKSelectQueryBlock block) {
            if (block.getFormat() != null || block.getSettings() != null && !block.getSettings().isEmpty()) {
                throw denied("不允许在查询中指定 FORMAT 或 SETTINGS");
            }
            if (block.isWithTies() || block.isWithTotals() || block.isWithFill()) {
                throw denied("查询请使用普通 LIMIT，不支持 WITH TIES、WITH TOTALS 或 WITH FILL");
            }
            // 通用 SQLSelectQueryBlock 的 accept 没有访问这两个 ClickHouse 扩展字段。
            if (block.getPreWhere() != null) {
                block.getPreWhere().accept(this);
            }
            if (block.getSample() != null) {
                block.getSample().accept(this);
            }
        }
        if (node instanceof SQLLimit limit && limit.getBy() != null && !limit.getBy().isEmpty()) {
            throw denied("LIMIT BY 不能限制总行数，请使用普通 LIMIT");
        }
        if (node instanceof SQLExprTableSource table && !(table.getExpr() instanceof SQLName)) {
            if (!(table.getExpr() instanceof SQLMethodInvokeExpr f) || f.getOwner() != null
                    || !GENERATORS.contains(f.getMethodName().toLowerCase(Locale.ROOT))) {
                throw denied("ClickHouse 只允许查询已授权的表和本地数字序列");
            }
        }
        // ClickHouse 的 IN 可以隐式读取右侧表名，统计访问器不会将它识别为表引用。
        if (node instanceof SQLInListExpr in && in.getTargetList().stream().anyMatch(SQLName.class::isInstance)) {
            throw denied("IN 右侧请写常量列表或显式 SELECT 子查询");
        }
        if (node instanceof SQLMethodInvokeExpr f) {
            String name = f.getMethodName().toLowerCase(Locale.ROOT);
            var args = f.getArguments();
            if (IN_FUNCTIONS.contains(name) && args.size() == 2 && args.get(1) instanceof SQLName) {
                throw denied("IN 右侧请写常量列表或显式 SELECT 子查询");
            }
            // 可核对当前连接的只读状态，其他设置可能含账号或服务端信息。
            if (name.startsWith("getsetting") && !(name.equals("getsetting") && args.size() == 1
                    && args.getFirst() instanceof SQLCharExpr key && "readonly".equals(key.getText()))) {
                throw denied("不允许读取 ClickHouse 的其他连接设置");
            }
        }
    }

    private static GuardRejectedException denied(String message) {
        return new GuardRejectedException(SqlGuard.DANGEROUS_SYNTAX, message);
    }
}
