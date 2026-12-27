package com.mcphub.dm;

import com.alibaba.druid.sql.ast.SQLExpr;
import com.alibaba.druid.sql.ast.SQLName;
import com.alibaba.druid.sql.ast.SQLObject;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.expr.SQLIdentifierExpr;
import com.alibaba.druid.sql.ast.expr.SQLMethodInvokeExpr;
import com.alibaba.druid.sql.ast.expr.SQLPropertyExpr;
import com.alibaba.druid.sql.ast.expr.SQLSequenceExpr;
import com.alibaba.druid.sql.ast.statement.SQLExprTableSource;
import com.alibaba.druid.sql.ast.statement.SQLJoinTableSource;
import com.alibaba.druid.sql.ast.statement.SQLSelectQueryBlock;
import com.alibaba.druid.sql.ast.statement.SQLSubqueryTableSource;
import com.alibaba.druid.sql.ast.statement.SQLTableSource;
import com.alibaba.druid.sql.ast.statement.SQLUnionQueryTableSource;
import com.alibaba.druid.sql.ast.statement.SQLWithSubqueryClause;
import com.alibaba.druid.sql.visitor.SQLASTVisitorAdapter;
import com.mcphub.jdbc.UnvisitedChildren;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/**
 * 找出表达式里不带括号的限定引用中被当作模式名的前缀。
 * <p>
 * 达梦允许不写括号调用无参函数，{@code OTHER.F} 既可能是“表或别名.列”，也可能是“模式.函数”。前缀能解析到当前可见的
 * 表、别名或 CTE 时是列引用；解析不到时按模式名处理，交给护栏按模式范围校验。三段式 {@code A.B.C} 的 A 一律是模式名。
 * <p>
 * 名字按达梦规则比较：不带引号的折成大写，带引号的保持原样，然后精确比较。
 * <p>
 * 可见范围比达梦更窄，宁可多拒：查询块只看到自己 FROM 里的表和别名（表有别名时只认别名），以及外层查询块的
 * （关联子查询）；JOIN 的 ON 只看到它左边的表；FROM 里的子查询、CTE 的定义体、FROM 里的表函数看不到外层的任何名字。
 */
final class QualifiedNameSchemas extends SQLASTVisitorAdapter {

    // 当前可见的查询块，每层是该块 FROM 里可引用的名字（按达梦规则折叠）
    private Deque<Set<String>> scopes = new ArrayDeque<>();

    // 被当作模式名的前缀原文
    private final List<String> schemas = new ArrayList<>();

    // 表名和函数调用的前缀，不是表达式里的限定引用
    private final Set<SQLObject> skipped = Collections.newSetFromMap(new IdentityHashMap<>());

    /**
     * 遍历语句，返回被当作模式名的前缀。
     *
     * @param stmt 语句
     * @return 模式名原文（可带引号）
     */
    static List<String> of(SQLStatement stmt) {
        QualifiedNameSchemas visitor = new QualifiedNameSchemas();
        stmt.accept(visitor);
        return visitor.schemas;
    }

    @Override
    public void preVisit(SQLObject x) {
        // Druid 的 accept 不遍历、但会打印进 SQL 的子节点（窗口边界、外层 LIMIT 等）
        for (SQLObject child : UnvisitedChildren.of(x)) {
            child.accept(this);
        }
        // FROM、JOIN 里的表名
        if (x instanceof SQLExprTableSource source && source.getExpr() instanceof SQLName table) {
            skipped.add(table);
        }
        // 函数调用的前缀由护栏按函数调用校验
        if (x instanceof SQLMethodInvokeExpr call && call.getOwner() != null) {
            skipped.add(call.getOwner());
        }
    }

    @Override
    public boolean visit(SQLSelectQueryBlock x) {
        // 进入查询块：它 FROM 里的名字对块内的表达式和关联子查询可见
        Set<String> names = new HashSet<>();
        collectNames(x.getFrom(), names);
        scopes.push(names);
        return true;
    }

    @Override
    public void endVisit(SQLSelectQueryBlock x) {
        scopes.pop();
    }

    @Override
    public boolean visit(SQLJoinTableSource x) {
        acceptIfPresent(x.getLeft());
        acceptIfPresent(x.getRight());
        // ON、USING 只能看到这个连接两侧的表（即它左边的全部表），看不到 FROM 里更靠后的表；外层查询块照常可见
        Set<String> joined = new HashSet<>();
        collectNames(x, joined);
        Set<String> block = scopes.poll();
        scopes.push(joined);
        try {
            acceptIfPresent(x.getCondition());
            x.getUsing().forEach(this::acceptIfPresent);
            acceptIfPresent(x.getUdj());
        } finally {
            scopes.pop();
            if (block != null) {
                scopes.push(block);
            }
        }
        return false;
    }

    @Override
    public boolean visit(SQLSubqueryTableSource x) {
        // FROM 里的子查询看不到外层的名字
        isolated(x.getSelect());
        return false;
    }

    @Override
    public boolean visit(SQLUnionQueryTableSource x) {
        isolated(x.getUnion());
        return false;
    }

    @Override
    public boolean visit(SQLWithSubqueryClause.Entry x) {
        // CTE 的定义体看不到引用它的查询里的名字
        isolated(x.getSubQuery());
        isolated(x.getExpr());
        isolated(x.getReturningStatement());
        return false;
    }

    @Override
    public boolean visit(SQLExprTableSource x) {
        // 表函数等不是表名的写法（如 LATERAL (...)、TABLE(...)）看不到外层的名字
        if (!(x.getExpr() instanceof SQLName) && x.getExpr() != null) {
            isolated(x.getExpr());
            return false;
        }
        return true;
    }

    @Override
    public boolean visit(SQLPropertyExpr x) {
        // 表名、函数前缀不检查
        if (skipped.contains(x)) {
            return false;
        }
        List<String> parts = parts(x);
        // 前缀不是名字（如表达式的属性）时照常遍历前缀
        if (parts == null) {
            x.getOwner().accept(this);
            return false;
        }
        check(parts);
        return false;
    }

    @Override
    public boolean visit(SQLSequenceExpr x) {
        // seq.CURRVAL 与 seq 一起按限定引用处理
        List<String> parts = parts(x.getSequence());
        if (parts != null) {
            parts.add(x.getFunction() == null ? "" : x.getFunction().name());
            check(parts);
        }
        return false;
    }

    /**
     * 判断限定引用的前缀：两段式的前缀解析不到可见的表或别名时、三段及以上时，第一段按模式名记录。
     *
     * @param parts 各段原文，至少两段
     */
    private void check(List<String> parts) {
        String first = parts.get(0);
        if (parts.size() == 2 && visible(first)) {
            return;
        }
        schemas.add(first);
    }

    /**
     * 判断名字是否为当前或外层查询块里可见的表或别名。
     *
     * @param name 名字原文
     * @return 可见时为 true
     */
    private boolean visible(String name) {
        String key = fold(name);
        return scopes.stream().anyMatch(s -> s.contains(key));
    }

    /**
     * 遍历可能为空的子树。
     *
     * @param node 子树
     */
    private void acceptIfPresent(SQLObject node) {
        if (node != null) {
            node.accept(this);
        }
    }

    /**
     * 在没有任何外层名字的环境里遍历子树。
     *
     * @param node 子树
     */
    private void isolated(SQLObject node) {
        if (node == null) {
            return;
        }
        Deque<Set<String>> saved = scopes;
        scopes = new ArrayDeque<>();
        try {
            node.accept(this);
        } finally {
            scopes = saved;
        }
    }

    /**
     * 收集 FROM 里可被限定引用的名字：有别名时只取别名，没有别名的表取表名。
     *
     * @param source FROM 子句
     * @param names  收集结果
     */
    private static void collectNames(SQLTableSource source, Set<String> names) {
        if (source == null) {
            return;
        }
        // 连接的两侧
        if (source instanceof SQLJoinTableSource join) {
            collectNames(join.getLeft(), names);
            collectNames(join.getRight(), names);
            return;
        }
        if (source.getAlias() != null) {
            names.add(fold(source.getAlias()));
            return;
        }
        // 没有别名的表用表名引用
        if (source instanceof SQLExprTableSource table && table.getExpr() instanceof SQLName name) {
            names.add(fold(name.getSimpleName()));
        }
    }

    /**
     * 把限定引用拆成各段原文。
     *
     * @param expr 限定引用
     * @return 各段原文；前缀里有不是名字的部分时为 null
     */
    private static List<String> parts(SQLExpr expr) {
        List<String> parts = new ArrayList<>();
        SQLExpr current = expr;
        while (current instanceof SQLPropertyExpr p) {
            parts.add(0, p.getName());
            current = p.getOwner();
        }
        if (!(current instanceof SQLIdentifierExpr root)) {
            return null;
        }
        parts.add(0, root.getName());
        return parts;
    }

    /**
     * 按达梦规则折叠名字：带引号的保持原样（去掉引号，两个连写的引号还原成一个），不带引号的只把 ASCII 字母折成大写；
     * 之后精确比较。
     *
     * @param name 名字原文
     * @return 比较用的名字
     */
    static String fold(String name) {
        // 双引号（以及通用词法器认的反引号）括起来的名字区分大小写
        if (name.length() >= 2 && (name.charAt(0) == '"' || name.charAt(0) == '`')
                && name.charAt(name.length() - 1) == name.charAt(0)) {
            String quote = String.valueOf(name.charAt(0));
            return name.substring(1, name.length() - 1).replace(quote + quote, quote);
        }
        // 达梦只把 ASCII 小写字母折成大写，ſ、ı 等字符保持不变
        StringBuilder out = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            out.append(c >= 'a' && c <= 'z' ? (char) (c - ('a' - 'A')) : c);
        }
        return out.toString();
    }
}
