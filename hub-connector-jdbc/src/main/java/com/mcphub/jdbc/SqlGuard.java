package com.mcphub.jdbc;

import static com.mcphub.core.SchemaNames.asciiLower;

import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLExpr;
import com.alibaba.druid.sql.ast.SQLLimit;
import com.alibaba.druid.sql.ast.SQLName;
import com.alibaba.druid.sql.ast.SQLObject;
import com.alibaba.druid.sql.ast.SQLOver;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.expr.SQLAllColumnExpr;
import com.alibaba.druid.sql.ast.expr.SQLAggregateExpr;
import com.alibaba.druid.sql.ast.expr.SQLBetweenExpr;
import com.alibaba.druid.sql.ast.expr.SQLCaseExpr;
import com.alibaba.druid.sql.ast.expr.SQLCastExpr;
import com.alibaba.druid.sql.ast.expr.SQLBinaryOpExpr;
import com.alibaba.druid.sql.ast.expr.SQLBinaryOpExprGroup;
import com.alibaba.druid.sql.ast.expr.SQLBinaryOperator;
import com.alibaba.druid.sql.ast.expr.SQLBooleanExpr;
import com.alibaba.druid.sql.ast.expr.SQLCharExpr;
import com.alibaba.druid.sql.ast.expr.SQLInListExpr;
import com.alibaba.druid.sql.ast.expr.SQLIdentifierExpr;
import com.alibaba.druid.sql.ast.expr.SQLIntegerExpr;
import com.alibaba.druid.sql.ast.expr.SQLListExpr;
import com.alibaba.druid.sql.ast.expr.SQLMethodInvokeExpr;
import com.alibaba.druid.sql.ast.expr.SQLNotExpr;
import com.alibaba.druid.sql.ast.expr.SQLNumberExpr;
import com.alibaba.druid.sql.ast.expr.SQLPropertyExpr;
import com.alibaba.druid.sql.ast.expr.SQLUnaryExpr;
import com.alibaba.druid.sql.ast.expr.SQLUnaryOperator;
import com.alibaba.druid.sql.ast.statement.SQLDescribeStatement;
import com.alibaba.druid.sql.ast.statement.SQLExplainStatement;
import com.alibaba.druid.sql.ast.statement.SQLExprTableSource;
import com.alibaba.druid.sql.ast.statement.SQLJoinTableSource;
import com.alibaba.druid.sql.ast.statement.SQLShowDatabasesStatement;
import com.alibaba.druid.sql.ast.statement.SQLSubqueryTableSource;
import com.alibaba.druid.sql.ast.statement.SQLSelect;
import com.alibaba.druid.sql.ast.statement.SQLSelectItem;
import com.alibaba.druid.sql.ast.statement.SQLSelectOrderByItem;
import com.alibaba.druid.sql.ast.statement.SQLSelectGroupByClause;
import com.alibaba.druid.sql.ast.statement.SQLSelectQuery;
import com.alibaba.druid.sql.ast.statement.SQLSelectQueryBlock;
import com.alibaba.druid.sql.ast.statement.SQLSelectStatement;
import com.alibaba.druid.sql.ast.statement.SQLShowColumnsStatement;
import com.alibaba.druid.sql.ast.statement.SQLShowCreateTableStatement;
import com.alibaba.druid.sql.ast.statement.SQLShowIndexesStatement;
import com.alibaba.druid.sql.ast.statement.SQLShowStatement;
import com.alibaba.druid.sql.ast.statement.SQLShowTablesStatement;
import com.alibaba.druid.sql.ast.statement.SQLTableSource;
import com.alibaba.druid.sql.ast.statement.SQLUnionOperator;
import com.alibaba.druid.sql.ast.statement.SQLUnionQuery;
import com.alibaba.druid.sql.ast.statement.SQLWithSubqueryClause;
import com.alibaba.druid.sql.dialect.mysql.ast.statement.MySqlDeleteStatement;
import com.alibaba.druid.sql.dialect.mysql.ast.statement.MySqlInsertStatement;
import com.alibaba.druid.sql.dialect.mysql.ast.statement.MySqlUpdateStatement;
import com.alibaba.druid.sql.parser.Lexer;
import com.alibaba.druid.sql.parser.SQLParserUtils;
import com.alibaba.druid.sql.parser.Token;
import com.alibaba.druid.sql.visitor.SQLASTVisitor;
import com.alibaba.druid.sql.visitor.SQLASTVisitorAdapter;
import com.alibaba.druid.sql.visitor.SchemaStatVisitor;
import com.alibaba.druid.sql.visitor.VisitorFeature;
import com.mcphub.core.DataPermission;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.GuardRejectedException;
import com.mcphub.core.SchemaNames;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * SQL 护栏：按设计 7.4 的顺序校验语句，通过后返回从语法树重新生成的 SQL，后续只执行它。
 * <p>
 * 语句类型和库范围按调用方的数据权限判断：读工具只接受读类语句，写工具只接受 INSERT、UPDATE、DELETE；读到的库要在
 * 数据源允许的库和可查的库里，写入目标表要在可改的库里。写语句只识别 MySQL 的语句类（只有 MySQL 支持写操作），
 * 其他方言的写语句按不支持的语句拒绝。
 * <p>
 * 语法树上的检查（语句类型、表的库范围、LIMIT）之外，危险写法和函数黑名单在重新生成的 SQL 的词法单元上检查，
 * 因为 Druid 的统计访问器遍历不到所有位置（如 VALUES 构造），而提示位置的 MySQL 可执行注释会被原样打印回去。
 * Druid 没有通用接口取 DESCRIBE 的表名和方言专有 SHOW 语句的库名，这两处通过方言的
 * {@link SqlDialect#describedTable} 和 {@link SqlDialect#showSchema} 取得；读语句的判断不引用任何具体数据库的语句类，
 * 只有上面说的写语句例外。
 */
public final class SqlGuard {

    // 规则编码：解析失败
    public static final String PARSE_ERROR = "PARSE_ERROR";
    // 规则编码：一次多条语句
    public static final String MULTI_STATEMENT = "MULTI_STATEMENT";
    // 规则编码：语句类型不在白名单
    public static final String STATEMENT_TYPE = "STATEMENT_TYPE";
    // 规则编码：SHOW 子类型不在白名单
    public static final String SHOW_TYPE = "SHOW_TYPE";
    // 规则编码：引用了系统库或名单外的库
    public static final String SCHEMA_DENIED = "SCHEMA_DENIED";
    // 规则编码：危险写法
    public static final String DANGEROUS_SYNTAX = "DANGEROUS_SYNTAX";
    // 规则编码：调用了黑名单函数
    public static final String DANGEROUS_FUNCTION = "DANGEROUS_FUNCTION";
    // 规则编码：UPDATE、DELETE 不带 WHERE 或 WHERE 恒成立
    public static final String UNCONDITIONAL_WRITE = "UNCONDITIONAL_WRITE";

    // 复核重新生成的 SQL 最多走几轮，超过仍不是不动点就拒绝
    private static final int MAX_FIXPOINT_ROUNDS = 2;

    // 短链直接沿用原树，长链才值得新建分组。
    private static final int COMPARISON_GROUP_THRESHOLD = 64;

    // 复核到不了不动点时的提示
    private static final String FIXPOINT_FAILED = "无法确认语句的实际执行形式";

    // 可以不写括号调用的函数，Druid 把其中一部分解析成普通标识符；只认不带引号的写法，带反引号的是列名
    private static final Set<String> NILADIC_FUNCTIONS = Set.of("utc_date", "utc_time", "utc_timestamp",
            "current_user", "current_role", "localtime", "localtimestamp", "current_date", "current_time",
            "current_timestamp");

    // 元数据库，方言将其列为系统库时仍按系统库规则拒绝
    private static final String INFORMATION_SCHEMA = "information_schema";

    // 改写元数据表时内层用的别名，过滤列都用它限定
    private static final String METADATA_ALIAS = "hub_mf";

    private final SqlDialect dialect;

    // 从语法树重新生成 SQL 的打印方式
    private final Function<SQLStatement, String> printer;

    /**
     * 创建护栏。
     *
     * @param dialect 数据源对应的方言
     */
    public SqlGuard(SqlDialect dialect) {
        this.dialect = dialect;
        this.printer = this::print;
    }

    /**
     * 创建使用指定打印方式的护栏，测试不动点检查用。
     *
     * @param dialect 数据源对应的方言
     * @param printer 从语法树生成 SQL 的打印方式
     */
    SqlGuard(SqlDialect dialect, Function<SQLStatement, String> printer) {
        this.dialect = dialect;
        this.printer = printer;
    }

    /**
     * 按调用方的权限校验语句，不通过时抛出带规则编码的拒绝异常。
     *
     * @param sql    使用者传入的 SQL 原文
     * @param scope  数据源的库范围
     * @param policy 数据源的护栏策略
     * @param access 调用方的数据权限和来源工具
     * @return 通过校验的语句，其中的 SQL 是从语法树重新生成的
     * @throws GuardRejectedException 任一规则不通过
     */
    public CheckedSql check(String sql, SchemaScope scope, GuardPolicy policy, SqlAccess access) {
        try {
            CheckedSql first = doCheck(sql, scope, policy, access);
            String current = first.sql();
            // 执行的是重新生成的 SQL：再解析，对它的语法树重跑全部检查，直到重新生成的结果与解析的 SQL 完全一致（不动点）；
            // 跳过注释时打印器可能留下多余空白，允许多走一轮把空白规整掉，仍不一致就拒绝
            for (int round = 0; round < MAX_FIXPOINT_ROUNDS; round++) {
                CheckedSql next = recheck(current, scope, policy, access);
                // 复核时语句类型、行数限制和写入目标的库都不能变
                if (next.kind() != first.kind() || !Objects.equals(next.limit(), first.limit())
                        || !Objects.equals(next.writeTargetSchema(), first.writeTargetSchema())) {
                    break;
                }
                // 到达不动点：要执行的 SQL 正是刚复核过的语法树打印出来的；样例查询按最终的语法树判断，
                // 行数改动类型要对照使用者的原文，只有第一轮知道（之后各轮的 LIMIT 已写在 SQL 里）
                if (next.sql().equals(current)) {
                    // 通过全部检查后，再按可查的库过滤元数据表；过滤只改写元数据表引用，不再复核
                    String executed = filterMetadata(current, scope, access.permission());
                    return new CheckedSql(executed, first.kind(), first.limit(), first.limitChange(), next.sampleScan(),
                            first.limitInSql(), first.writeTargetSchema(), next.aliasSources());
                }
                // 只允许空白不同（跳过注释留下的空白）；词法单元有任何不同都说明含义可能变了，拒绝
                if (!sameTokens(current, next.sql())) {
                    break;
                }
                current = next.sql();
            }
            throw new GuardRejectedException(PARSE_ERROR, FIXPOINT_FAILED);
        } catch (StackOverflowError e) {
            // 解析、遍历、打印都是递归实现，嵌套过深时按解析失败拒绝，避免错误抛给调用方
            throw new GuardRejectedException(PARSE_ERROR, "SQL 嵌套层次过深");
        }
    }

    /**
     * 复核重新生成的 SQL。重新生成的 SQL 解析失败说明打印结果不能原样执行，提示里不带使用者没写过的那段 SQL 的位置。
     *
     * @param sql    重新生成的 SQL
     * @param scope  数据源的库范围
     * @param policy 数据源的护栏策略
     * @param access 调用方的数据权限和来源工具
     * @return 复核结果
     */
    private CheckedSql recheck(String sql, SchemaScope scope, GuardPolicy policy, SqlAccess access) {
        try {
            return doCheck(sql, scope, policy, access);
        } catch (GuardRejectedException e) {
            if (PARSE_ERROR.equals(e.rule())) {
                throw new GuardRejectedException(PARSE_ERROR, FIXPOINT_FAILED);
            }
            throw e;
        }
    }

    /**
     * 按顺序执行各项检查。
     *
     * @param sql    使用者传入的 SQL 原文
     * @param scope  数据源的库范围
     * @param policy 数据源的护栏策略
     * @param access 调用方的数据权限和来源工具
     * @return 通过校验的语句
     */
    private CheckedSql doCheck(String sql, SchemaScope scope, GuardPolicy policy, SqlAccess access) {
        // 解析，并确认只有一条语句
        SQLStatement stmt = parseSingle(sql);
        // 语句类型白名单
        StatementKind kind = classify(stmt, access.writeTool());
        // 语句类型要与工具相符，并且在调用方的权限里
        checkAccess(kind, access);
        // 可查的库有限制时不能列出全部库
        if (stmt instanceof SQLShowDatabasesStatement && visibleSchemas(scope, access.permission()) != null) {
            throw new GuardRejectedException(SCHEMA_DENIED, "你能查的库有限制，不能列出全部库；"
                    + "能查哪些库见 list_datasources 返回的 permission.readSchemas");
        }
        // 写语句只接受单表写法，取出写入的目标表
        SQLName target = kind.write() ? writeTarget(stmt) : null;
        Set<SQLObject> targets = Collections.newSetFromMap(new IdentityHashMap<>());
        if (target != null) {
            targets.add(target);
        }
        Reach reach = new Reach(scope, access.permission(), targets);
        // 写入目标的库必须在可改的库里
        String targetSchema = target == null ? null : checkWriteTarget(target, reach);
        // 收集语法树里的表引用，库范围和样例查询判断都要用
        SchemaStatVisitor visitor = SQLUtils.createSchemaStatVisitor(dialect.dbType());
        stmt.accept(visitor);
        // 表所在的库必须在范围内
        checkTableSchemas(stmt, visitor, reach);
        // 只有 SELECT 改写行数限制
        Limit limit = kind == StatementKind.SELECT ? applyLimit(((SQLSelectStatement) stmt).getSelect(), policy) : null;
        // 统计访问器遍历不到某些位置（如 SUBSTRING 的 FOR、LIMIT 和 OFFSET、FILTER、PIVOT），按完整语法树再查一遍表引用
        int queryBlocks = checkAllTables(stmt, visitor, reach);
        // 重新生成的 SQL 就是最终执行的 SQL，后面的词法检查都针对它
        String regenerated = regenerate(stmt);
        List<Tok> tokens = tokenize(regenerated);
        // 完整遍历必须走到了每一个查询块，否则可能有表引用没检查到
        checkAllBlocksWalked(tokens, queryBlocks);
        // INSERT 的值里不能带子查询，否则等于从别处读出再写入
        if (kind == StatementKind.INSERT && tokens.stream().anyMatch(t -> t.token() == Token.SELECT)) {
            throw new GuardRejectedException(STATEMENT_TYPE, "INSERT 只支持 VALUES 写常量，值里不能带子查询");
        }
        // 带库名的函数调用同样受库范围约束，写语句里还要在可改的库里；INSERT 目标表后面的列名括号不是函数调用
        checkFunctionSchemas(tokens, reach, kind == StatementKind.INSERT ? insertTargetParen(tokens) : -1, kind.write());
        // 危险写法；INSERT 自身的 INTO、VALUES 不算
        checkDangerousSyntax(tokens, kind == StatementKind.INSERT);
        checkPseudoColumns(tokens);
        checkQuoteEscapes(regenerated);
        // 函数黑名单，含不带括号的调用
        checkDeniedFunctions(tokens);
        checkDeniedIdentifiers(stmt, tokens);
        // 表达式里被方言当作模式名的前缀同样受库范围约束
        checkExpressionSchemas(stmt, reach);
        // UPDATE、DELETE 不带 WHERE 或 WHERE 恒成立时，要有对应的权限
        if ((kind == StatementKind.UPDATE || kind == StatementKind.DELETE) && !access.permission().allowUnconditional()) {
            checkConditional(stmt);
        }
        // 看样例数据的查询，预检时不按全表扫描拦截
        boolean sampleScan = limit != null
                && isSampleScan(((SQLSelectStatement) stmt).getSelect(), visitor, limit, tokens, policy);
        // 非 SELECT 没有行数限制
        if (limit == null) {
            return new CheckedSql(regenerated, kind, null, LimitChange.NONE, false, false, targetSchema);
        }
        return new CheckedSql(regenerated, kind, limit.rows(), limit.change(), sampleScan, limit.inSql(), null,
                policy.masking() ? dialect.aliasSources(stmt) : java.util.Map.of());
    }

    /**
     * 调用方能看到元数据的库：数据源允许的库和调用方可查的库都有限制时取交集，只有一边有限制时取那一边；
     * 再加上元数据库本身，以及对调用方开放的系统库。两边都不限时返回 null，表示不过滤。
     *
     * @param scope      数据源的库范围
     * @param permission 调用方的数据权限
     * @return 按当前方言规则比较的库名；不限时为 null
     */
    Set<String> visibleSchemas(SchemaScope scope, DataPermission permission) {
        Set<String> datasource = new HashSet<>();
        scope.allowed().forEach(a -> datasource.add(schemaKey(a)));
        Set<String> mine = new HashSet<>();
        permission.readSchemas().forEach(r -> mine.add(schemaKey(r)));
        if (datasource.isEmpty() && mine.isEmpty()) {
            return null;
        }
        Set<String> visible = new HashSet<>(datasource.isEmpty() ? mine : datasource);
        if (!datasource.isEmpty() && !mine.isEmpty()) {
            visible.retainAll(mine);
        }
        if (!dialect.systemSchemas().contains(INFORMATION_SCHEMA)) {
            visible.add(INFORMATION_SCHEMA);
        }
        if (scope.systemSchemasReadable() && permission.readSystemSchemas()) {
            visible.addAll(dialect.systemSchemas());
        }
        return visible;
    }

    /**
     * 按调用方能看到的库过滤元数据表（MySQL 的 information_schema 表、达梦的字典视图，由方言认定）：把每个元数据表引用
     * 换成只含可见库的子查询，别名保持原样。与库无关的元数据表原样放行，方言没有登记的元数据表拒绝。
     * 调用方不受限，或方言没有登记元数据表时不改写。改写后再数一遍元数据表名出现的次数，与应有的次数对不上
     * （有没遍历到的引用）就拒绝。
     *
     * @param sql        通过全部检查的最终 SQL
     * @param scope      数据源的库范围
     * @param permission 调用方的数据权限
     * @return 要执行的 SQL；没有元数据表引用时原样返回
     * @throws GuardRejectedException 引用了不能过滤的元数据表，或引用的位置无法改写
     */
    private String filterMetadata(String sql, SchemaScope scope, DataPermission permission) {
        Set<String> visible = visibleSchemas(scope, permission);
        if (visible == null || dialect.metadataSchemaColumns().isEmpty()) {
            return sql;
        }
        // 默认库是元数据库时，不带库名的元数据表无法从词法上核对，直接拒绝
        if (scope.defaultSchema() != null && INFORMATION_SCHEMA.equals(asciiLower(scope.defaultSchema()))) {
            throw new GuardRejectedException(SCHEMA_DENIED, "数据源的默认库是 information_schema，你能查的库有限制，无法过滤元数据");
        }
        SQLStatement stmt = parseSingle(sql);
        // SHOW 和看表结构只涉及元数据库自身的结构，不会带出其他库
        if (stmt instanceof SQLShowStatement || dialect.describedTable(stmt).isPresent()) {
            return sql;
        }
        String noun = dialect.schemaNoun();
        List<SQLExprTableSource> refs = new ArrayList<>();
        walkAll(stmt, node -> {
            if (!(node instanceof SQLExprTableSource t) || t.getExpr() == null) {
                return;
            }
            if (t.getExpr() instanceof SQLName) {
                if (dialect.isMetadataTable(lowerName(t.getSchema()), lowerName(t.getTableName()))) {
                    refs.add(t);
                }
                return;
            }
            // 表名位置不是普通名字（如 TABLE(...)、ONLY (...)），里面带元数据表名时无法改写
            if (countMetadataNames(SQLUtils.toSQLString(t.getExpr(), dialect.dbType())) > 0) {
                throw new GuardRejectedException(SCHEMA_DENIED, "你能查的" + noun
                        + "有限制，这个位置的元数据表引用无法过滤，请写在 FROM 或 JOIN 里");
            }
        });
        if (refs.isEmpty() && countMetadataNames(sql) == 0) {
            return sql;
        }
        List<String> names = visible.stream().sorted().toList();
        for (SQLExprTableSource ref : refs) {
            String schema = lowerName(ref.getSchema());
            String table = lowerName(ref.getTableName());
            if (dialect.metadataFreeTables().contains(table)) {
                continue;
            }
            List<String> columns = dialect.metadataSchemaColumns().get(table);
            if (columns == null) {
                String hint = (schema == null ? "；同名的业务表请带上" + noun + "名" : "")
                        + (dialect.metadataDeniedHint().isEmpty() ? "" : "；" + dialect.metadataDeniedHint());
                throw new GuardRejectedException(SCHEMA_DENIED, "你能查的" + noun + "有限制，不能查询 "
                        + (schema == null ? table : schema + "." + table) + "，它会带出其他" + noun + "的信息" + hint);
            }
            replaceTableSource(ref, filteredMetadata(ref, columns, names));
        }
        String filtered = regenerate(stmt);
        // 应有的元数据表名出现次数：每个引用在子查询里出现一次，再加上语法树里确定不在表名位置的同名名字
        // （列名、别名、CTE 名字，含没写别名时拿表名作的别名）；对不上说明有引用没有遍历到
        if (countMetadataNames(filtered) != refs.size() + nonTableMetadataNames(parseSingle(filtered))) {
            throw new GuardRejectedException(SCHEMA_DENIED, "你能查的" + noun + "有限制，这个位置的元数据表引用无法过滤；"
                    + "元数据表只能写在 FROM、JOIN 里，列名不要带" + noun + "名限定");
        }
        return filtered;
    }

    /**
     * 数语法树里与元数据表同名、但确定不在表名位置的名字：表别名和 CTE 名字、列别名、作为列出现在
     * 选择列、条件、排序、分组、聚合、CASE 里的不带限定的名字。每个节点只算一次；其他位置的同名名字不算，
     * 由次数核对拒绝。名字按原文用同一个词法器数，与 {@link #countMetadataNames} 的口径一致：
     * 打印成字符串的写法（如单引号别名）两边都不算，不会多算出一次去抵掉没改写的引用。
     *
     * @param stmt 改写后重新解析的语句
     * @return 个数
     */
    private int nonTableMetadataNames(SQLStatement stmt) {
        int[] count = {0};
        walkAll(stmt, node -> {
            String name = null;
            if (node instanceof SQLTableSource source) {
                name = source.getAlias();
            } else if (node instanceof SQLSelectItem item) {
                name = item.getAlias();
            } else if (node instanceof SQLIdentifierExpr id && isColumnPosition(id.getParent())) {
                name = id.getName();
            }
            if (name != null) {
                count[0] += countMetadataNames(name);
            }
        });
        return count[0];
    }

    // 用方言的访问器完整遍历语法树，补上 Druid 不遍历、但会打印进 SQL 的子节点；每个节点只回调一次
    private void walkAll(SQLStatement stmt, Consumer<SQLObject> onEnter) {
        Set<SQLObject> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        SQLASTVisitor[] walker = new SQLASTVisitor[1];
        walker[0] = dialect.nodeVisitor(x -> {
            for (SQLObject child : UnvisitedChildren.of(x)) {
                child.accept(walker[0]);
            }
            if (seen.add(x)) {
                onEnter.accept(x);
            }
        });
        stmt.accept(walker[0]);
    }

    // 只能写列（表达式）、不能写表名的父节点
    private static boolean isColumnPosition(SQLObject parent) {
        return parent instanceof SQLSelectItem || parent instanceof SQLBinaryOpExpr || parent instanceof SQLInListExpr
                || parent instanceof SQLBetweenExpr || parent instanceof SQLSelectOrderByItem
                || parent instanceof SQLSelectGroupByClause || parent instanceof SQLAggregateExpr
                || parent instanceof SQLCaseExpr || parent instanceof SQLCaseExpr.Item || parent instanceof SQLCastExpr
                || parent instanceof SQLOver || parent instanceof SQLNotExpr || parent instanceof SQLUnaryExpr
                || parent instanceof SQLListExpr;
    }

    // 去掉引号的 ASCII 小写名字；没有名字时为 null
    private static String lowerName(String name) {
        return name == null ? null : asciiLower(SQLUtils.normalize(name));
    }

    // 只含可见库的元数据子查询：
    // SELECT * FROM 元数据表 hub_mf WHERE COALESCE(LOWER(hub_mf.列), 'information_schema') IN (...) AND ... LIMIT 上限
    // - 库名列为空的行（如没有外键引用）映射成一定在可见名单里的 information_schema；条件之间只用 AND，打印时丢括号也不会改变含义；
    // - 列名用内层别名限定：列名写错时直接报错，不会解析到外层查询的同名列而让过滤失效；
    // - 带 LIMIT 的派生表不会被合并、外层条件也不会下推进来，外层条件只作用在过滤后的行上，不能靠报错探出隐藏的库
    private SQLSubqueryTableSource filteredMetadata(SQLExprTableSource ref, List<String> columns, List<String> names) {
        SQLSelectQueryBlock block = SQLParserUtils.createSelectQueryBlock(dialect.dbType());
        block.addSelectItem(new SQLAllColumnExpr());
        // 内层按使用者原来的写法引用元数据表
        block.setFrom(new SQLExprTableSource(ref.getExpr().clone(), METADATA_ALIAS));
        block.setLimit(new SQLLimit(new SQLNumberExpr(new BigInteger(dialect.metadataMaterializeLimit()))));
        SQLExpr where = null;
        for (String column : columns) {
            SQLExpr schema = dialect.metadataSchemaValue(new SQLPropertyExpr(METADATA_ALIAS, column), INFORMATION_SCHEMA);
            SQLInListExpr in = new SQLInListExpr(schema);
            names.forEach(n -> in.addTarget(new SQLCharExpr(n)));
            where = where == null ? in : new SQLBinaryOpExpr(where, SQLBinaryOperator.BooleanAnd, in);
        }
        block.setWhere(where);
        // 没写别名时用原表名作别名，按表名限定的列（tables.table_name）照常可用
        String alias = ref.getAlias() != null ? ref.getAlias() : ref.getTableName();
        return new SQLSubqueryTableSource(new SQLSelect(block), alias);
    }

    // 在父节点里把表引用换成子查询；只支持 FROM 和 JOIN 两侧，其他位置拒绝
    private void replaceTableSource(SQLExprTableSource ref, SQLSubqueryTableSource replacement) {
        SQLObject parent = ref.getParent();
        if (parent instanceof SQLSelectQueryBlock block && block.getFrom() == ref) {
            block.setFrom(replacement);
            return;
        }
        if (parent instanceof SQLJoinTableSource join && join.replace(ref, replacement)) {
            return;
        }
        throw new GuardRejectedException(SCHEMA_DENIED, "你能查的" + dialect.schemaNoun()
                + "有限制，这个位置的元数据表引用无法过滤，请写在 FROM 或 JOIN 里");
    }

    // 数一数 SQL 里按表名写法出现的元数据表：「库.名字」按库和名字判断（名字不是标识符时只看库，如 information_schema.*），
    // 单独的名字按不带库名的表判断，点号后面的名字归前一段，不单独算。带反引号或双引号（ANSI_QUOTES 下是标识符）的也算，
    // 单引号字符串不算
    private int countMetadataNames(String sql) {
        List<Tok> tokens = tokenize(sql);
        int n = 0;
        for (int i = 0; i < tokens.size(); i++) {
            if (!isNameToken(tokens.get(i)) || i > 0 && tokens.get(i - 1).token() == Token.DOT) {
                continue;
            }
            String first = lowerName(tokens.get(i).source());
            boolean qualified = i + 1 < tokens.size() && tokens.get(i + 1).token() == Token.DOT;
            if (qualified) {
                String second = i + 2 < tokens.size() && isNameToken(tokens.get(i + 2))
                        ? lowerName(tokens.get(i + 2).source()) : "";
                n += dialect.isMetadataTable(first, second) ? 1 : 0;
            } else {
                n += dialect.isMetadataTable(null, first) ? 1 : 0;
            }
        }
        return n;
    }

    // 能当名字用的词法单元：普通标识符和加了引号的标识符
    private static boolean isNameToken(Tok t) {
        return t.token() == Token.IDENTIFIER || t.token() == Token.LITERAL_ALIAS;
    }

    /**
     * 解析 SQL，只接受恰好一条语句；结尾分号不会产生额外的语句。
     *
     * @param sql SQL 原文
     * @return 唯一的语句
     */
    private SQLStatement parseSingle(String sql) {
        // 空串无法解析
        if (sql == null || sql.isBlank()) {
            throw new GuardRejectedException(PARSE_ERROR, "SQL 不能为空");
        }
        List<SQLStatement> stmts;
        try {
            // 不保留注释：普通注释和注释位置的 MySQL 可执行注释都不进入语法树
            stmts = dialect.parseStatements(sql);
        } catch (GuardRejectedException e) {
            throw e;
        } catch (RuntimeException e) {
            // 解析器的错误信息只涉及使用者自己的 SQL，原样带回
            throw new GuardRejectedException(PARSE_ERROR, "SQL 解析失败：" + e.getMessage());
        }
        // 只有注释或分号时没有语句
        if (stmts.isEmpty()) {
            throw new GuardRejectedException(PARSE_ERROR, "SQL 中没有可执行的语句");
        }
        // 一次只能执行一条语句
        if (stmts.size() > 1) {
            throw new GuardRejectedException(MULTI_STATEMENT, "一次只能执行一条语句");
        }
        SQLStatement stmt = stmts.getFirst();
        if (stmt instanceof SQLSelectStatement select
                && select.getSelect().getQuery() instanceof SQLSelectQueryBlock block) {
            flattenComparisons(block);
        }
        return stmt;
    }

    /**
     * Druid 统计列时会从每个列名沿父节点向上找查询块，长 AND / OR 链的耗时随条件数平方增长。
     * 只摊平 SELECT 最外层 WHERE 中由同一运算符连接的比较式，保持各项顺序和内容。
     * 不全局开启分组解析，避免改变嵌套表达式的括号或写语句的常量判断。
     */
    private static void flattenComparisons(SQLSelectQueryBlock block) {
        if (!(block.getWhere() instanceof SQLBinaryOpExpr where)
                || (where.getOperator() != SQLBinaryOperator.BooleanOr
                    && where.getOperator() != SQLBinaryOperator.BooleanAnd)) {
            return;
        }
        // 只沿左支迭代。显式加括号的条件组、混合运算和其他写法都保留原树。
        List<SQLExpr> terms = new ArrayList<>();
        SQLExpr current = where;
        while (current instanceof SQLBinaryOpExpr chain && chain.getOperator() == where.getOperator()) {
            if (chain.isParenthesized() || !isComparison(chain.getRight())) {
                return;
            }
            terms.add(chain.getRight());
            current = chain.getLeft();
        }
        if (terms.size() + 1 < COMPARISON_GROUP_THRESHOLD || !isComparison(current)) {
            return;
        }
        SQLBinaryOpExprGroup group = new SQLBinaryOpExprGroup(where.getOperator(), where.getDbType());
        group.add(current);
        terms.reversed().forEach(group::add);
        block.setWhere(group);
    }

    private static boolean isComparison(SQLExpr expr) {
        return expr instanceof SQLBinaryOpExpr comparison && comparison.getOperator().isRelational();
    }

    /**
     * 判断语句类型，不在白名单内时拒绝。
     *
     * @param stmt      语句
     * @param writeTool 是否来自写工具，只影响拒绝时的提示
     * @return 语句类型
     */
    private StatementKind classify(SQLStatement stmt, boolean writeTool) {
        // 查询
        if (stmt instanceof SQLSelectStatement) {
            return StatementKind.SELECT;
        }
        // 写语句只认 MySQL 的语句类本身，子类和其他方言的写语句不认
        if (stmt.getClass() == MySqlInsertStatement.class) {
            return StatementKind.INSERT;
        }
        if (stmt.getClass() == MySqlUpdateStatement.class) {
            return StatementKind.UPDATE;
        }
        if (stmt.getClass() == MySqlDeleteStatement.class) {
            return StatementKind.DELETE;
        }
        // 部分方言有独立的 DESCRIBE 节点，只有方言确认了具体表名才允许执行。
        if (stmt instanceof SQLDescribeStatement && dialect.describedTable(stmt).isPresent()) {
            return StatementKind.DESCRIBE;
        }
        // 其他方言把 EXPLAIN 和 DESCRIBE 都解析成解释语句
        if (stmt instanceof SQLExplainStatement explain) {
            return classifyExplain(explain);
        }
        // SHOW 只放行方言白名单里的子类型
        if (stmt instanceof SQLShowStatement) {
            if (!dialect.isAllowedShow(stmt)) {
                throw new GuardRejectedException(SHOW_TYPE, "不支持该 SHOW 语句，" + dialect.showHelp());
            }
            return StatementKind.SHOW;
        }
        // 其他语句（REPLACE、DDL、SET、CALL 等）一律拒绝
        throw new GuardRejectedException(STATEMENT_TYPE, writeTool ? "sql_execute 只支持 INSERT、UPDATE、DELETE 语句"
                : "只允许 SELECT、SHOW、DESCRIBE、EXPLAIN 语句");
    }

    /**
     * 校验语句类型与工具相符，并且在调用方的权限里。
     *
     * @param kind   语句类型
     * @param access 调用方的数据权限和来源工具
     */
    private static void checkAccess(StatementKind kind, SqlAccess access) {
        // 写工具不执行读语句
        if (access.writeTool() && !kind.write()) {
            throw new GuardRejectedException(STATEMENT_TYPE, "sql_execute 只执行 INSERT、UPDATE、DELETE，"
                    + kind.keyword() + " 语句请改用 sql_query");
        }
        // 读工具不执行写语句
        if (!access.writeTool() && kind.write()) {
            throw new GuardRejectedException(STATEMENT_TYPE, "sql_query 只执行查询，写操作请用 sql_execute");
        }
        // 语句类型要在调用方的权限里
        if (!access.permission().allows(kind.keyword())) {
            throw new GuardRejectedException(STATEMENT_TYPE, "你的权限不允许 " + kind.keyword() + " 语句");
        }
    }

    /**
     * 校验写语句的写法并取出写入的目标表：INSERT 只接受 VALUES，UPDATE、DELETE 只接受单表写法。
     *
     * @param stmt 写语句
     * @return 目标表名
     */
    private static SQLName writeTarget(SQLStatement stmt) {
        return switch (stmt) {
            case MySqlInsertStatement s -> {
                // INSERT ... SELECT 会把别处的数据整批写入
                if (s.getQuery() != null) {
                    throw new GuardRejectedException(STATEMENT_TYPE, "INSERT 只支持 VALUES 写法，不支持 INSERT ... SELECT");
                }
                // ON DUPLICATE KEY UPDATE 会改动已有的行
                if (s.getDuplicateKeyUpdate() != null && !s.getDuplicateKeyUpdate().isEmpty()) {
                    throw new GuardRejectedException(STATEMENT_TYPE, "不支持 INSERT ... ON DUPLICATE KEY UPDATE");
                }
                if (s.getWith() != null) {
                    throw new GuardRejectedException(STATEMENT_TYPE, "不支持带 WITH 的 INSERT");
                }
                yield singleTable(s.getTableSource(), "INSERT");
            }
            case MySqlUpdateStatement s -> {
                // WITH 和 FROM 都会引入别的表参与写入
                if (s.getWith() != null || s.getFrom() != null) {
                    throw new GuardRejectedException(STATEMENT_TYPE, "不支持带 WITH 或 FROM 的 UPDATE");
                }
                yield singleTable(s.getTableSource(), "UPDATE");
            }
            case MySqlDeleteStatement s -> {
                // DELETE t FROM ...、DELETE FROM t USING ... 是多表删除的写法
                if (s.getWith() != null || s.getFrom() != null || s.getUsing() != null) {
                    throw new GuardRejectedException(STATEMENT_TYPE, "不支持多表 DELETE，一次只能删一张表的数据");
                }
                yield singleTable(s.getTableSource(), "DELETE");
            }
            default -> throw new GuardRejectedException(STATEMENT_TYPE, "不支持该写语句");
        };
    }

    /**
     * 取单表写法的表名；连接、多张表、子查询都拒绝。
     *
     * @param source  写语句的表
     * @param keyword 语句关键字，用于提示
     * @return 表名
     */
    private static SQLName singleTable(SQLTableSource source, String keyword) {
        if (source instanceof SQLExprTableSource table && table.getExpr() instanceof SQLName name) {
            return name;
        }
        throw new GuardRejectedException(STATEMENT_TYPE, "不支持多表 " + keyword + "，一次只能写一张表");
    }

    /**
     * 区分 EXPLAIN 查询和 DESCRIBE 表。
     *
     * @param explain 解释语句
     * @return EXPLAIN 或 DESCRIBE
     */
    private StatementKind classifyExplain(SQLExplainStatement explain) {
        // EXPLAIN ANALYZE 会完整执行内层查询，绕过 LIMIT 改写和执行计划预检
        if ("ANALYZE".equalsIgnoreCase(explain.getType())) {
            throw new GuardRejectedException(STATEMENT_TYPE, "不允许 EXPLAIN ANALYZE，它会真正执行查询");
        }
        // 带内层语句的是 EXPLAIN，被解释的必须是查询
        if (explain.getStatement() != null) {
            if (explain.getStatement() instanceof SQLSelectStatement) {
                return StatementKind.EXPLAIN;
            }
            throw new GuardRejectedException(STATEMENT_TYPE, "EXPLAIN 只能解释查询语句");
        }
        // 只带表名的是 DESCRIBE（含 EXPLAIN 表名的写法）
        if (dialect.describedTable(explain).isPresent()) {
            return StatementKind.DESCRIBE;
        }
        // EXPLAIN FOR CONNECTION 等会看到别的连接的语句，拒绝
        throw new GuardRejectedException(STATEMENT_TYPE, "只允许 EXPLAIN 查询语句或 DESCRIBE 表");
    }

    /**
     * 校验语句引用的所有表所在的库。
     *
     * @param stmt    语句
     * @param visitor 已遍历过语句的统计访问器
     * @param reach   库范围和调用方权限
     */
    private void checkTableSchemas(SQLStatement stmt, SchemaStatVisitor visitor, Reach reach) {
        // 访问器收集的表引用，覆盖子查询、CTE、UNION 各分支和 EXPLAIN 的内层查询；CTE 名字本身不在其中
        for (SQLName table : visitor.getOriginalTables()) {
            String schema = schemaOf(table);
            // 写入目标已按可改的库校验过，其余的表都按读校验
            if (!reach.writeTargets().contains(table)) {
                checkReadSchema(schema, reach);
            }
            checkDeniedTable(schema, table.getSimpleName(), reach.scope());
        }
        // 与 CTE 同名的表名和 CTE 自己的名字不在访问器的表引用里，由方言给出后同样按禁止访问的表判断
        for (SQLName table : dialect.tableSourceNames(stmt)) {
            checkDeniedTable(schemaOf(table), table.getSimpleName(), reach.scope());
        }
        // SHOW、DESCRIBE 的库名在语句对象上，访问器不一定收集；空串表示未写库名，按默认库计算
        statementSchema(stmt).ifPresent(schema -> checkReadSchema(schema.isEmpty() ? null : schema, reach));
    }

    /**
     * 按完整语法树检查统计访问器漏掉的表引用：库范围和禁止访问的表与 {@link #checkTableSchemas} 相同。
     *
     * @param stmt    语句
     * @param visitor 已遍历过语句的统计访问器
     * @param reach   库范围和调用方权限
     * @return 完整遍历走到的查询块个数
     */
    private int checkAllTables(SQLStatement stmt, SchemaStatVisitor visitor, Reach reach) {
        // 统计访问器已检查过的表引用
        Set<SQLObject> checked = Collections.newSetFromMap(new IdentityHashMap<>());
        checked.addAll(visitor.getOriginalTables());
        TableWalk walk = walkTables(stmt);
        for (SQLName table : walk.tables()) {
            if (checked.contains(table)) {
                continue;
            }
            String schema = schemaOf(table);
            // 不带库名且与 CTE 同名的是 CTE 引用，不按库范围校验，但仍按禁止访问的表判断
            boolean cteReference = table instanceof SQLIdentifierExpr id
                    && walk.cteNames().contains(asciiLower(SQLUtils.normalize(id.getName())));
            // 写入目标已按可改的库校验过
            if (!cteReference && !reach.writeTargets().contains(table)) {
                checkReadSchema(schema, reach);
            }
            checkDeniedTable(schema, table.getSimpleName(), reach.scope());
        }
        // 表引用都通过后，再拒绝打印时会丢掉的写法（如 MySQL 的 PIVOT），执行的语句会与原文含义不同
        if (walk.unprintable()) {
            throw new GuardRejectedException(DANGEROUS_SYNTAX, "不支持该写法：生成的 SQL 会丢掉它，执行结果与原文不同");
        }
        // 每一层 MINUS 末尾不带括号的 ORDER BY、LIMIT 都会被挂到右侧分支上
        walk.unions().forEach(SqlGuard::checkMinusTail);
        return walk.queryBlocks();
    }

    /**
     * 用方言的访问器完整遍历语法树，收集所有表名位置的名字、CTE 名字和查询块个数。
     *
     * @param stmt 语句
     * @return 遍历结果
     */
    private TableWalk walkTables(SQLStatement stmt) {
        List<SQLName> tables = new ArrayList<>();
        Set<String> cteNames = new HashSet<>();
        int[] blocks = {0};
        List<SQLObject> unprintable = new ArrayList<>();
        List<SQLUnionQuery> unions = new ArrayList<>();
        SQLASTVisitor[] walker = new SQLASTVisitor[1];
        try {
            walker[0] = dialect.nodeVisitor(x -> {
                // Druid 的 accept 不遍历、但会打印进 SQL 的子节点，自己补上
                for (SQLObject child : UnvisitedChildren.of(x)) {
                    child.accept(walker[0]);
                }
                // 方言打印时会丢掉的写法，执行的语句与原文含义不同
                if (dialect.isDroppedWhenPrinted(x)) {
                    unprintable.add(x);
                }
                // FROM、JOIN 里的表名
                if (x instanceof SQLExprTableSource source && source.getExpr() instanceof SQLName table) {
                    tables.add(table);
                }
                // CTE 名字
                if (x instanceof SQLWithSubqueryClause.Entry entry && entry.getAlias() != null) {
                    cteNames.add(asciiLower(SQLUtils.normalize(entry.getAlias())));
                }
                // 查询块，用来核对遍历是否走到了每一个 SELECT
                if (x instanceof SQLSelectQueryBlock) {
                    blocks[0]++;
                }
                // 每一层集合运算，遍历完再检查 MINUS 末尾的写法
                if (x instanceof SQLUnionQuery union) {
                    unions.add(union);
                }
            });
            stmt.accept(walker[0]);
        } catch (GuardRejectedException e) {
            throw e;
        } catch (RuntimeException e) {
            // 遍历不了的语句无法确认所有表引用，按越界处理
            throw new GuardRejectedException(SCHEMA_DENIED, "无法确认语句中所有表所在的" + dialect.schemaNoun());
        }
        return new TableWalk(tables, cteNames, blocks[0], !unprintable.isEmpty(), unions);
    }

    /**
     * 核对完整遍历走到的查询块个数与重新生成的 SQL 里的 SELECT 个数一致；遍历漏掉的查询块里可能有没检查的表引用。
     *
     * @param tokens      重新生成的 SQL 的词法单元
     * @param queryBlocks 完整遍历走到的查询块个数
     */
    private void checkAllBlocksWalked(List<Tok> tokens, int queryBlocks) {
        long selects = tokens.stream().filter(t -> t.token() == Token.SELECT).count();
        if (selects != queryBlocks) {
            throw new GuardRejectedException(SCHEMA_DENIED, "无法确认语句中所有表所在的" + dialect.schemaNoun());
        }
    }

    /**
     * 取 SHOW、DESCRIBE 语句查看的库（含未写库名、落在默认库的情况）。
     *
     * @param stmt 语句
     * @return 写明的库名；未写库名时为空串（按默认库计算）；语句不涉及具体的库时为空
     */
    private Optional<String> statementSchema(SQLStatement stmt) {
        return switch (stmt) {
            // SHOW TABLES FROM/IN db
            case SQLShowTablesStatement s -> named(s.getDatabase() != null ? nameOf(s.getDatabase()) : nameOf(s.getFrom()));
            // SHOW COLUMNS FROM t FROM db 或 FROM db.t
            case SQLShowColumnsStatement s -> named(s.getDatabase() != null ? nameOf(s.getDatabase())
                    : schemaOf(s.getTable()));
            // SHOW INDEX FROM t FROM db 或 FROM db.t
            case SQLShowIndexesStatement s -> named(s.getDatabase() != null ? nameOf(s.getDatabase())
                    : s.getTable() == null ? null : s.getTable().getSchema());
            // SHOW CREATE TABLE db.t
            case SQLShowCreateTableStatement s -> named(schemaOf(s.getName()));
            // 方言专有的 SHOW 语句，如 MySQL 的 SHOW TABLE STATUS FROM db
            case SQLShowStatement s -> dialect.showSchema(s);
            // DESCRIBE db.t：方言给出表名原文，按方言重新解析出库名
            default -> dialect.describedTable(stmt).flatMap(table -> named(schemaOf(parseName(table))));
        };
    }

    /**
     * 把可能为 null 的库名包装成要校验的库，null 换成表示默认库的空串。
     *
     * @param schema 库名，未写时为 null
     * @return 要校验的库
     */
    private static Optional<String> named(String schema) {
        return Optional.of(schema == null ? "" : schema);
    }

    /**
     * 按方言把表名原文解析成名字。
     *
     * @param table 表名原文，可带库名
     * @return 名字
     */
    private SQLName parseName(String table) {
        SQLExpr expr;
        try {
            expr = SQLUtils.toSQLExpr(table, dialect.dbType());
        } catch (RuntimeException e) {
            // 方言给出的表名应当总能解析，解析不了按越界处理
            throw new GuardRejectedException(SCHEMA_DENIED, "无法识别 " + table + " 所在的" + dialect.schemaNoun());
        }
        // 只认标识符和库名.表名这类名字
        if (expr instanceof SQLName name) {
            return name;
        }
        throw new GuardRejectedException(SCHEMA_DENIED, "无法识别 " + table + " 所在的" + dialect.schemaNoun());
    }

    /**
     * 取表名中的库名部分。
     *
     * @param table 表名
     * @return 库名，未写库名时为 null
     */
    private String schemaOf(SQLName table) {
        // 未写库名
        if (table == null || table instanceof SQLIdentifierExpr) {
            return null;
        }
        // 库名.表名
        if (table instanceof SQLPropertyExpr p && p.getOwner() instanceof SQLIdentifierExpr owner) {
            return owner.getName();
        }
        // 三段式等无法确定库名的写法，按越界处理
        throw new GuardRejectedException(SCHEMA_DENIED, "无法识别 " + table + " 所在的" + dialect.schemaNoun());
    }

    /**
     * 取库名标识符的名字。
     *
     * @param name 库名标识符
     * @return 名字，标识符为空时为 null
     */
    private static String nameOf(SQLName name) {
        return name == null ? null : name.getSimpleName();
    }

    /**
     * 拒绝方言列出的禁止访问的表，库名、表名都忽略大小写。
     *
     * @param rawSchema 语句里写的库名（可能带反引号），未写时为 null
     * @param rawTable  语句里写的表名（可能带反引号）
     * @param scope     库范围
     */
    private void checkDeniedTable(String rawSchema, String rawTable, SchemaScope scope) {
        // 未写库名时按默认库计算
        String schema = rawSchema != null ? rawSchema : scope.defaultSchema();
        if (rawTable == null) {
            return;
        }
        // 去掉引号、统一小写后交给方言判断；没有默认库时库名为 null，由方言决定是否只看表名
        String schemaName = schema == null ? null : SQLUtils.normalize(schema).toLowerCase(Locale.ROOT);
        String tableName = SQLUtils.normalize(rawTable).toLowerCase(Locale.ROOT);
        if (dialect.isDeniedTable(schemaName, tableName)) {
            String qualified = schemaName == null ? tableName : schemaName + "." + tableName;
            throw new GuardRejectedException(SCHEMA_DENIED, "不允许访问 " + qualified + "，它会暴露系统信息或其他会话正在执行的语句");
        }
    }

    /**
     * 校验单个库：系统库永远拒绝，information_schema 永远放行，其余按允许名单（为空表示不限）。
     *
     * @param rawSchema 语句里写的库名（可能带反引号），未写时为 null
     * @param scope     库范围
     */
    void checkSchema(String rawSchema, SchemaScope scope) {
        // 未写库名时按默认库计算
        String schema = rawSchema != null ? rawSchema : scope.defaultSchema();
        // 连默认库也没有时，数据库端会报未选择库，无需校验
        if (schema == null) {
            return;
        }
        // 去掉引号后忽略大小写比较
        String name = SQLUtils.normalize(schema).toLowerCase(Locale.ROOT);
        // 系统库永远拒绝
        if (dialect.systemSchemas().contains(name)) {
            throw new GuardRejectedException(SCHEMA_DENIED, "不允许访问系统" + dialect.schemaNoun() + " " + name);
        }
        // 放行判断只把 ASCII 字母当成大小写等价，ſ、ı、K（开尔文符号）等不会与 s、i、k 视为同一个名字
        String allowName = schemaKey(SQLUtils.normalize(schema));
        // 元数据库永远放行
        if (INFORMATION_SCHEMA.equals(allowName)) {
            return;
        }
        // 有允许名单时，库必须在名单内
        if (!scope.allowed().isEmpty() && scope.allowed().stream().noneMatch(a -> schemaKey(a).equals(allowName))) {
            throw new GuardRejectedException(SCHEMA_DENIED, "不允许访问" + dialect.schemaNoun() + " " + allowName);
        }
    }

    /**
     * 校验看结构的工具要读的库：先按数据源的库范围，再按调用方的可查的库，规则与读语句里的表一致。
     *
     * @param rawSchema  库名（可能带引号），为 null 时按默认库
     * @param scope      数据源的库范围
     * @param permission 调用方的有效权限
     * @throws GuardRejectedException 库不在允许范围内
     */
    void checkReadable(String rawSchema, SchemaScope scope, DataPermission permission) {
        checkReadSchema(rawSchema, new Reach(scope, permission, Set.of()));
    }

    /**
     * 校验读到的库：系统库要数据源开启「允许查询系统库」且调用方可查系统库，不看两份库名单；其余库先按数据源的库范围，
     * 再按调用方的可查的库（为空表示不额外限制）；information_schema 与数据源的库范围一样永远放行。
     *
     * @param rawSchema 语句里写的库名（可能带引号），未写时为 null
     * @param reach     库范围和调用方权限
     */
    private void checkReadSchema(String rawSchema, Reach reach) {
        if (readableSystemSchema(rawSchema, reach)) {
            return;
        }
        checkSchema(rawSchema, reach.scope());
        Set<String> readable = reach.permission().readSchemas();
        // 未写库名时按默认库计算
        String schema = rawSchema != null ? rawSchema : reach.scope().defaultSchema();
        // 可查的库不限，或连默认库也没有（数据库端会报未选择库）
        if (readable.isEmpty() || schema == null) {
            return;
        }
        String allowName = schemaKey(SQLUtils.normalize(schema));
        // 元数据库与数据源的库范围一致，永远放行
        if (INFORMATION_SCHEMA.equals(allowName)) {
            return;
        }
        if (readable.stream().noneMatch(r -> schemaKey(r).equals(allowName))) {
            throw new GuardRejectedException(SCHEMA_DENIED, "你的权限不允许访问" + dialect.schemaNoun() + " "
                    + allowName);
        }
    }

    private String schemaKey(String name) {
        return SchemaNames.key(name, dialect.schemaCaseSensitive());
    }

    /**
     * 判断要读的库是不是对这个调用方开放的系统库：数据源开启了「允许查询系统库」，并且调用方可查系统库。
     * 写语句里引用开放的系统库直接拒绝，防止把系统库的内容复制进业务表，让不可查系统库的人也能读到。
     *
     * @param rawSchema 语句里写的库名（可能带引号），未写时按默认库
     * @param reach     库范围和调用方权限
     * @return 是开放的系统库时为 true；不是系统库，或系统库没有开放（随后由库范围校验拒绝）时为 false
     * @throws GuardRejectedException 写语句里引用了开放的系统库
     */
    private boolean readableSystemSchema(String rawSchema, Reach reach) {
        String schema = rawSchema != null ? rawSchema : reach.scope().defaultSchema();
        if (schema == null || !reach.scope().systemSchemasReadable() || !reach.permission().readSystemSchemas()) {
            return false;
        }
        String name = SQLUtils.normalize(schema).toLowerCase(Locale.ROOT);
        if (!dialect.systemSchemas().contains(name)) {
            return false;
        }
        // 写语句都有目标表，读语句没有
        if (!reach.writeTargets().isEmpty()) {
            throw new GuardRejectedException(SCHEMA_DENIED, "写语句里不能引用系统" + dialect.schemaNoun() + " " + name
                    + "，系统" + dialect.schemaNoun() + "只能用读语句查询");
        }
        return true;
    }

    /**
     * 校验写入的目标表所在的库：按数据源的库范围，并且必须在调用方的可改的库里。
     *
     * @param table 目标表名
     * @param reach 库范围和调用方权限
     * @return 目标表所在的库，去掉引号；未写库名时为默认库
     */
    private String checkWriteTarget(SQLName table, Reach reach) {
        String rawSchema = schemaOf(table);
        // 系统库和数据源不允许访问的库，可改的库里写了也不行
        checkSchema(rawSchema, reach.scope());
        String schema = rawSchema != null ? rawSchema : reach.scope().defaultSchema();
        // 不知道写到哪个库，就无法按可改的库判断
        if (schema == null) {
            throw new GuardRejectedException(SCHEMA_DENIED, "无法确定写入的表所在的" + dialect.schemaNoun()
                    + "，请写成 " + dialect.schemaNoun() + "名.表名，或为数据源配置默认" + dialect.schemaNoun());
        }
        return checkWritable(schema, reach);
    }

    /**
     * 校验库在调用方的可改的库里，忽略 ASCII 大小写。
     *
     * @param schema 库名（可能带引号），不为 null
     * @param reach  库范围和调用方权限
     * @return 去掉引号的库名
     */
    private String checkWritable(String schema, Reach reach) {
        String normalized = SQLUtils.normalize(schema);
        // 系统库即使开放查询也始终不能改，可改的库里写了也不行
        if (dialect.systemSchemas().contains(normalized.toLowerCase(Locale.ROOT))) {
            throw new GuardRejectedException(SCHEMA_DENIED, "不允许修改系统" + dialect.schemaNoun() + " "
                    + normalized.toLowerCase(Locale.ROOT));
        }
        String allowName = schemaKey(normalized);
        // 可改的库只按名单放行，名单为空时不能改任何库
        if (reach.permission().writeSchemas().stream().noneMatch(w -> schemaKey(w).equals(allowName))) {
            throw new GuardRejectedException(SCHEMA_DENIED, "你的权限不允许修改" + dialect.schemaNoun() + " "
                    + normalized.toLowerCase(Locale.ROOT) + " 的数据");
        }
        return normalized;
    }

    /**
     * 计算最外层集合运算的行数限制，不改写 SQL：补上或改写 LIMIT 后再解析会变样（如达梦 MINUS 末尾的 LIMIT 被挂到右侧分支），
     * 行数上限由执行时的 {@link java.sql.Statement#setMaxRows} 按这里给出的行数保证。
     *
     * @param select 查询
     * @param union  最外层的集合运算
     * @param policy 护栏策略
     * @return 最终行数和改动类型（改动由 setMaxRows 实施）
     */
    private static Limit setOperationLimit(SQLSelect select, SQLUnionQuery union, GuardPolicy policy) {
        // 使用者写在整个集合运算上的 LIMIT，在集合运算上或括号外的查询上
        BigInteger unionRows = limitRows(union.getLimit());
        BigInteger selectRows = limitRows(select.getLimit());
        // 没写时按默认行数限制
        if (unionRows == null && selectRows == null) {
            return new Limit(policy.defaultRows(), LimitChange.ADDED, false);
        }
        // 两处都写了时，外层只能在内层结果里再取，实际行数是较小的那个
        BigInteger rows = unionRows == null ? selectRows : selectRows == null ? unionRows : unionRows.min(selectRows);
        // 不超过上限时按使用者写的行数
        if (rows.signum() >= 0 && rows.compareTo(BigInteger.valueOf(policy.maxRows())) <= 0) {
            return new Limit(rows.intValue(), LimitChange.NONE, false);
        }
        // 超过上限时 SQL 里保留原样，执行时按上限截断
        return new Limit(policy.maxRows(), LimitChange.CAPPED, false);
    }

    /**
     * 读出 LIMIT 的行数。
     *
     * @param limit LIMIT 子句，可为 null
     * @return 行数，未写 LIMIT 时为 null
     */
    private static BigInteger limitRows(SQLLimit limit) {
        if (limit == null) {
            return null;
        }
        // 行数是占位符等非常量时无法判断是否超限
        if (!(limit.getRowCount() instanceof SQLIntegerExpr rowCount)) {
            throw new GuardRejectedException(DANGEROUS_SYNTAX, "LIMIT 的行数只支持整数常量");
        }
        return new BigInteger(rowCount.getNumber().toString());
    }

    /**
     * 拒绝 MINUS（含 MINUS ALL、MINUS DISTINCT）右侧不带括号的分支上的 ORDER BY、LIMIT。它们是写在整个 MINUS 末尾的，
     * 打印时会变成只作用于右侧分支；排序变了，按行数上限截断时返回哪些行也会变，含义改变。
     * 语句里每一层集合运算（含括号、CTE、子查询里的）都要检查。UNION、INTERSECT、EXCEPT 没有这个问题。
     *
     * @param union 集合运算
     */
    private static void checkMinusTail(SQLUnionQuery union) {
        SQLUnionOperator op = union.getOperator();
        boolean minus = op == SQLUnionOperator.MINUS || op == SQLUnionOperator.MINUS_ALL
                || op == SQLUnionOperator.MINUS_DISTINCT;
        if (minus && union.getRight() instanceof SQLSelectQueryBlock right
                && !right.isParenthesized() && (right.getLimit() != null || right.getOrderBy() != null)) {
            throw new GuardRejectedException(DANGEROUS_SYNTAX, "MINUS 末尾的 ORDER BY、LIMIT 会被当成右侧子查询的，"
                    + "请把集合运算放进括号后再写，如 (… MINUS …) ORDER BY … LIMIT …");
        }
    }

    /**
     * 补上或压低最外层查询（或 UNION）的行数限制。
     *
     * @param select 查询
     * @param policy 护栏策略
     * @return 最终行数和改动类型
     */
    private Limit applyLimit(SQLSelect select, GuardPolicy policy) {
        SQLSelectQuery query = select.getQuery();
        // 达梦和 ClickHouse 的最外层集合运算不在 SQL 里补或改 LIMIT，行数上限由 setMaxRows 保证
        if (query instanceof SQLUnionQuery union && dialect.capsSetOperationByMaxRows()) {
            return setOperationLimit(select, union, policy);
        }
        // 只认普通查询块和 UNION，VALUES 等其他结构不是 SELECT
        SQLLimit limit = switch (query) {
            case SQLSelectQueryBlock block -> block.getLimit();
            case SQLUnionQuery union -> union.getLimit();
            default -> throw new GuardRejectedException(STATEMENT_TYPE, "只允许 SELECT、SHOW、DESCRIBE、EXPLAIN 语句");
        };
        // 没有 LIMIT 时补上默认行数
        if (limit == null) {
            SQLLimit added = new SQLLimit(policy.defaultRows());
            if (query instanceof SQLSelectQueryBlock block) {
                block.setLimit(added);
            } else {
                ((SQLUnionQuery) query).setLimit(added);
            }
            return new Limit(policy.defaultRows(), LimitChange.ADDED, true);
        }
        // 行数是占位符等非常量时无法判断是否超限
        if (!(limit.getRowCount() instanceof SQLIntegerExpr rowCount)) {
            throw new GuardRejectedException(DANGEROUS_SYNTAX, "LIMIT 的行数只支持整数常量");
        }
        // 按任意精度比较，避免超长数字溢出
        BigInteger rows = new BigInteger(rowCount.getNumber().toString());
        // 不超过上限时原样保留
        if (rows.signum() >= 0 && rows.compareTo(BigInteger.valueOf(policy.maxRows())) <= 0) {
            return new Limit(rows.intValue(), LimitChange.NONE, true);
        }
        // 超过上限时压到上限，偏移量保持不变
        limit.setRowCount(policy.maxRows());
        return new Limit(policy.maxRows(), LimitChange.CAPPED, true);
    }

    /**
     * 从语法树重新生成单行、关键字大写、不含任何注释的 SQL。
     *
     * @param stmt 语句
     * @return 重新生成的 SQL
     */
    private String regenerate(SQLStatement stmt) {
        // 结尾分号不带入执行
        stmt.setAfterSemi(false);
        return printer.apply(stmt);
    }

    /**
     * 默认的打印方式：单行、关键字大写、不含任何注释。
     *
     * @param stmt 语句
     * @return 生成的 SQL
     */
    private String print(SQLStatement stmt) {
        // 关键字大写、不换行
        SQLUtils.FormatOption option = new SQLUtils.FormatOption(true, false);
        // 不输出语法树上残留的注释
        option.config(VisitorFeature.OutputSkipMultilineComment, true);
        option.config(VisitorFeature.OutputSkipSingleLineComment, true);
        return SQLUtils.toSQLString(stmt, dialect.dbType(), option).trim();
    }

    /**
     * 判断两段 SQL 是否只有空白不同：词法单元的类型和原文逐个相同。
     *
     * @param a 一段 SQL
     * @param b 另一段 SQL
     * @return 只有空白不同时为 true
     */
    boolean sameTokens(String a, String b) {
        List<Tok> left = tokenize(a);
        List<Tok> right = tokenize(b);
        if (left.size() != right.size()) {
            return false;
        }
        for (int i = 0; i < left.size(); i++) {
            if (left.get(i).token() != right.get(i).token() || !left.get(i).source().equals(right.get(i).source())) {
                return false;
            }
        }
        return true;
    }

    /**
     * 把 SQL 切成词法单元。
     *
     * @param sql 重新生成的 SQL
     * @return 词法单元列表，不含结束标记
     */
    private List<Tok> tokenize(String sql) {
        Lexer lexer = SQLParserUtils.createLexer(sql, dialect.dbType());
        List<Tok> tokens = new ArrayList<>();
        // 上一个词法单元结束的位置，用来截取每个词法单元的原文
        int previousEnd = 0;
        // 逐个读取直到结束
        for (lexer.nextToken(); lexer.token() != Token.EOF; lexer.nextToken()) {
            // stringVal 对数字、占位符等词法单元不会更新，比较原文要按位置截取
            int end = Math.min(lexer.pos(), sql.length());
            tokens.add(new Tok(lexer.token(), lexer.stringVal(), sql.substring(Math.min(previousEnd, end), end).trim()));
            previousEnd = end;
        }
        return tokens;
    }

    /**
     * 带库名的函数调用（库名.函数名(...)）按库范围校验，防止调用系统库或名单外库里的函数。
     * 库名写成双引号（或引号字符串）时同样校验：数据库开启 ANSI_QUOTES 时双引号是标识符。
     *
     * 写语句里函数可能修改所在库的数据，库还必须在调用方的可改的库里。
     *
     * @param tokens     词法单元
     * @param reach      库范围和调用方权限
     * @param skipParen  不算函数调用的左括号位置（INSERT 目标表后面的列名括号），没有时为 -1
     * @param write      是否为写语句
     */
    private void checkFunctionSchemas(List<Tok> tokens, Reach reach, int skipParen, boolean write) {
        for (int i = 2; i < tokens.size() - 1; i++) {
            // 形如 库名 . 名字 ( 的是带库名的函数调用，库名可以是标识符或引号写法
            if (i + 1 != skipParen && tokens.get(i + 1).token() == Token.LPAREN && tokens.get(i - 1).token() == Token.DOT
                    && isNameLike(tokens.get(i - 2).token())) {
                // 前缀可能是包名（如 DBMS_LOCK.SLEEP），先整体按函数黑名单判断，再按库范围校验
                String qualified = SQLUtils.normalize(tokens.get(i - 2).text()) + "." + callName(tokens.get(i));
                if (dialect.isDeniedFunction(qualified.toLowerCase(Locale.ROOT))) {
                    throw new GuardRejectedException(DANGEROUS_FUNCTION, "不允许调用函数 " + qualified.toUpperCase(Locale.ROOT));
                }
                checkReadSchema(tokens.get(i - 2).text(), reach);
                if (write) {
                    checkWritable(tokens.get(i - 2).text(), reach);
                }
            }
        }
    }

    /**
     * 找出 INSERT 目标表名后面紧跟的左括号（列名列表），如 INSERT INTO app.t (a) 里的 (。
     *
     * @param tokens INSERT 语句的词法单元
     * @return 左括号的位置；目标表后面不是左括号时为 -1
     */
    private static int insertTargetParen(List<Tok> tokens) {
        for (int k = 0; k < tokens.size(); k++) {
            if (tokens.get(k).token() != Token.INTO) {
                continue;
            }
            // INTO 后面是表名，带库名时是 库名 . 表名
            int name = k + 1;
            if (name + 2 < tokens.size() && tokens.get(name + 1).token() == Token.DOT) {
                name += 2;
            }
            int paren = name + 1;
            return paren < tokens.size() && tokens.get(paren).token() == Token.LPAREN ? paren : -1;
        }
        return -1;
    }

    /**
     * 判断词法单元能否充当名字：标识符，或在 ANSI_QUOTES 下会被当成标识符的引号写法。
     *
     * @param token 词法单元类型
     * @return 可以充当名字时为 true
     */
    private static boolean isNameLike(Token token) {
        return token == Token.IDENTIFIER || token == Token.LITERAL_ALIAS || token == Token.LITERAL_CHARS;
    }

    /**
     * 拒绝危险写法：SQL 提示和提示位置的可执行注释、SELECT ... INTO、加锁读、VALUES 构造。
     * INSERT 语句自身的第一个 INTO 和第一个 VALUES 不算（INSERT 里没有子查询，已在之前确认）。
     *
     * @param tokens 词法单元
     * @param insert 是否为 INSERT 语句
     */
    private void checkDangerousSyntax(List<Tok> tokens, boolean insert) {
        // INSERT 自身的 INTO、VALUES 还没跳过
        boolean insertInto = insert;
        boolean insertValues = insert;
        for (int i = 0; i < tokens.size(); i++) {
            Token token = tokens.get(i).token();
            // INSERT INTO 表名
            if (insertInto && token == Token.INTO) {
                insertInto = false;
                continue;
            }
            // INSERT ... VALUES (...)
            if (insertValues && token == Token.VALUES) {
                insertValues = false;
                continue;
            }
            // 重新生成的 SQL 里普通注释已去掉，剩下的提示（含 /*! */ 可执行注释）会被数据库执行
            if (token == Token.HINT) {
                throw new GuardRejectedException(DANGEROUS_SYNTAX, "不允许使用 SQL 提示或可执行注释（/*+ */、/*! */）");
            }
            // INTO OUTFILE、INTO DUMPFILE、INTO 变量
            if (token == Token.INTO) {
                throw new GuardRejectedException(DANGEROUS_SYNTAX, "不允许 SELECT ... INTO");
            }
            if (token == Token.VARIANT && dialect.isDeniedVariable(tokens.get(i).source())) {
                throw new GuardRejectedException(DANGEROUS_SYNTAX, "不允许读写用户变量，请使用 ? 占位符和 params 传值");
            }
            // FOR UPDATE、FOR SHARE
            if (token == Token.FOR && i + 1 < tokens.size() && isLockMode(tokens.get(i + 1))) {
                throw new GuardRejectedException(DANGEROUS_SYNTAX, "不允许加锁读（FOR UPDATE、FOR SHARE）");
            }
            // LOCK IN SHARE MODE
            if (token == Token.LOCK) {
                throw new GuardRejectedException(DANGEROUS_SYNTAX, "不允许加锁读（LOCK IN SHARE MODE）");
            }
            // VALUES 构造里的子查询和函数调用 Druid 统计访问器遍历不到，整体拒绝
            if (token == Token.VALUES) {
                throw new GuardRejectedException(DANGEROUS_SYNTAX, "不支持 VALUES 表值构造");
            }
        }
    }

    /**
     * 拒绝带反斜杠转义引号的字符串或别名。Druid 打印字符串常量时引号写成两个引号，但打印别名时写成反斜杠加引号；
     * 数据库开启 NO_BACKSLASH_ESCAPES 时反斜杠不转义，字符串会提前结束，别名里的内容就成了语句的一部分。
     *
     * @param sql 重新生成的 SQL
     */
    private static void checkQuoteEscapes(String sql) {
        // 当前所在的引号，0 表示不在引号内
        char quote = 0;
        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            char next = i + 1 < sql.length() ? sql.charAt(i + 1) : 0;
            // 引号外：遇到单引号、双引号、反引号进入对应的引号
            if (quote == 0) {
                if (c == '\'' || c == '"' || c == '`') {
                    quote = c;
                }
                continue;
            }
            // 字符串里的反斜杠：转义当前引号时拒绝，否则连同被转义的字符一起跳过（反引号标识符里反斜杠没有转义作用）
            if (c == '\\' && quote != '`') {
                if (next == quote) {
                    // 原文可能是反斜杠转义，也可能是别名里连写的两个引号（打印时被改成反斜杠），提示两种都提到
                    throw new GuardRejectedException(DANGEROUS_SYNTAX,
                            "字符串或别名中不允许出现转义的引号（如 \\' 或连写的两个引号），请去掉其中的引号");
                }
                i++;
                continue;
            }
            // 遇到当前引号：连写两个是转义，否则引号结束
            if (c == quote) {
                if (next == quote) {
                    i++;
                } else {
                    quote = 0;
                }
            }
        }
    }

    /**
     * 判断 FOR 后面是否为加锁方式。
     *
     * @param next FOR 后面的词法单元
     * @return UPDATE 或 SHARE 时为 true
     */
    private static boolean isLockMode(Tok next) {
        return next.token() == Token.UPDATE || next.token() == Token.SHARE
                || next.token() == Token.IDENTIFIER && "share".equalsIgnoreCase(next.text());
    }

    /**
     * 拒绝调用黑名单函数，覆盖语句中任何位置的调用，带不带库名、反引号都算。
     *
     * @param tokens 词法单元
     */
    private void checkDeniedFunctions(List<Tok> tokens) {
        for (int i = 0; i < tokens.size() - 1; i++) {
            // 后面紧跟左括号的名字是函数调用
            if (tokens.get(i + 1).token() != Token.LPAREN) {
                continue;
            }
            String name = callName(tokens.get(i));
            // 函数名忽略大小写比较
            if (dialect.isDeniedFunction(name.toLowerCase(Locale.ROOT))) {
                throw new GuardRejectedException(DANGEROUS_FUNCTION, "不允许调用函数 " + name.toUpperCase(Locale.ROOT));
            }
        }
    }

    /**
     * 拒绝方言禁止的伪列引用（如推进序列的 seq.NEXTVAL），只看点号后面的名字，带不带引号、大小写都算。
     *
     * @param tokens 词法单元
     */
    private void checkPseudoColumns(List<Tok> tokens) {
        for (int i = 1; i < tokens.size(); i++) {
            // 伪列总是写在点号后面
            if (tokens.get(i - 1).token() != Token.DOT) {
                continue;
            }
            String name = callName(tokens.get(i));
            if (dialect.isDeniedPseudoColumn(name.toLowerCase(Locale.ROOT))) {
                throw new GuardRejectedException(DANGEROUS_SYNTAX, "不允许引用 " + name.toUpperCase(Locale.ROOT)
                        + "，它会改变数据库状态");
            }
        }
    }

    /**
     * 拒绝方言禁止的不带括号的名字引用，覆盖不写括号的无参函数调用。
     * <p>
     * 只有表达式里的名字可能是函数调用；表名、表别名、列别名、CTE 名字不是。位置要从语法树判断：先在重新生成的 SQL 的
     * 词法单元里找出方言禁止的名字，没有就直接通过（方言不禁止任何名字时不遍历语法树）；有则遍历语法树，表达式里出现
     * 禁止的名字就拒绝，其余每一处都必须能对上语法树里的一个表名或别名，对不上的（语法树遍历不到的位置）同样拒绝。
     *
     * @param stmt   语句
     * @param tokens 重新生成的 SQL 的词法单元
     */
    private void checkDeniedIdentifiers(SQLStatement stmt, List<Tok> tokens) {
        List<String> hits = new ArrayList<>();
        for (int i = 0; i < tokens.size(); i++) {
            Token next = i + 1 < tokens.size() ? tokens.get(i + 1).token() : Token.EOF;
            // 紧跟左括号的是函数调用，已按函数黑名单检查；紧跟点号的是前缀，和它后面的名字一起检查
            if (next == Token.LPAREN || next == Token.DOT) {
                continue;
            }
            Tok tok = tokens.get(i);
            // 形如 前缀 . 名字 的引用，名字可以是被词法器当成关键字的词
            boolean qualified = i >= 2 && tokens.get(i - 1).token() == Token.DOT && isNameLike(tokens.get(i - 2).token());
            // 不带前缀时只看标识符和双引号名字，字符串常量不算
            if (!qualified && tok.token() != Token.IDENTIFIER && tok.token() != Token.LITERAL_ALIAS) {
                continue;
            }
            String owner = qualified ? tokens.get(i - 2).text() : null;
            String name = tok.token() == Token.IDENTIFIER || tok.token() == Token.LITERAL_ALIAS ? tok.text()
                    : tok.token().name();
            if (isDeniedIdentifier(owner, name)) {
                hits.add(identifierKey(owner, name));
            }
        }
        // 没有禁止的名字
        if (hits.isEmpty()) {
            return;
        }
        IdentifierVisitor visitor = new IdentifierVisitor();
        try {
            stmt.accept(visitor);
        } catch (GuardRejectedException e) {
            throw e;
        } catch (RuntimeException e) {
            // 语法树遍历失败时无法判断名字所在的位置，按禁止处理
            throw new GuardRejectedException(DANGEROUS_FUNCTION, "不允许引用 " + shown(hits.get(0)));
        }
        // 每一处禁止的名字都要对上一个表名或别名，一个表名或别名只能对上一处
        for (String hit : hits) {
            if (!visitor.exempt.remove(hit)) {
                throw new GuardRejectedException(DANGEROUS_FUNCTION, "不允许引用 " + shown(hit)
                        + "，它可能是不带括号的系统函数调用");
            }
        }
    }

    /**
     * 按库范围校验方言从表达式里取出的模式名，例如不写括号的无参函数调用 OTHER.F 里的 OTHER。
     *
     * @param stmt  语句
     * @param reach 库范围和调用方权限
     */
    private void checkExpressionSchemas(SQLStatement stmt, Reach reach) {
        List<String> schemas;
        try {
            schemas = dialect.expressionSchemas(stmt);
        } catch (RuntimeException e) {
            // 取不出前缀时无法确认没有越界，按越界处理
            throw new GuardRejectedException(SCHEMA_DENIED, "无法识别语句中限定引用所在的" + dialect.schemaNoun());
        }
        for (String schema : schemas) {
            checkReadSchema(schema, reach);
        }
    }

    /**
     * 按方言判断名字引用是否禁止，前缀和名字都去掉引号、统一小写。
     *
     * @param owner 前缀原文，没有时为 null
     * @param name  名字原文
     * @return 禁止引用时为 true
     */
    private boolean isDeniedIdentifier(String owner, String name) {
        String o = owner == null ? null : SQLUtils.normalize(owner).toLowerCase(Locale.ROOT);
        return dialect.isDeniedIdentifier(o, SQLUtils.normalize(name).toLowerCase(Locale.ROOT));
    }

    /**
     * 名字引用的比较键：去掉引号、统一小写的“前缀.名字”，没有前缀时为“.名字”。
     *
     * @param owner 前缀原文，没有时为 null
     * @param name  名字原文
     * @return 比较键
     */
    private static String identifierKey(String owner, String name) {
        String o = owner == null ? "" : asciiLower(SQLUtils.normalize(owner));
        return o + "." + asciiLower(SQLUtils.normalize(name));
    }

    /**
     * 把比较键转成拒绝信息里展示的名字。
     *
     * @param key 比较键
     * @return 大写的名字，没有前缀时不带点号
     */
    private static String shown(String key) {
        return (key.startsWith(".") ? key.substring(1) : key).toUpperCase(Locale.ROOT);
    }

    /**
     * 遍历语法树：表达式里的名字按方言判断，禁止即拒绝；表名、表别名、列别名、CTE 名字记为不是函数调用的位置。
     */
    private final class IdentifierVisitor extends SQLASTVisitorAdapter {

        // 不是函数调用的位置上的名字（比较键），同一个名字出现几次就记几次
        private final List<String> exempt = new ArrayList<>();

        // 作为表名或函数前缀出现的名字节点，不按表达式检查
        private final Set<SQLObject> skipped = Collections.newSetFromMap(new IdentityHashMap<>());

        @Override
        public void preVisit(SQLObject x) {
            // Druid 的 accept 不遍历、但会打印进 SQL 的子节点
            for (SQLObject child : UnvisitedChildren.of(x)) {
                child.accept(this);
            }
            // FROM、JOIN 里的表名
            if (x instanceof SQLExprTableSource source && source.getExpr() instanceof SQLName table) {
                skipped.add(table);
                SQLExpr owner = table instanceof SQLPropertyExpr p ? p.getOwner() : null;
                exempt.add(identifierKey(owner instanceof SQLName name ? name.getSimpleName() : null, table.getSimpleName()));
            }
            // 表别名、子查询别名、CTE 名字
            if (x instanceof SQLTableSource source && source.getAlias() != null) {
                exempt.add(identifierKey(null, source.getAlias()));
            }
            // 列别名
            if (x instanceof SQLSelectItem item && item.getAlias() != null) {
                exempt.add(identifierKey(null, item.getAlias()));
            }
            // 函数调用的前缀（包名或模式名）随函数名一起由函数黑名单检查
            if (x instanceof SQLMethodInvokeExpr call && call.getOwner() instanceof SQLName owner) {
                skipped.add(owner);
            }
        }

        @Override
        public boolean visit(SQLIdentifierExpr x) {
            // 表名、函数前缀不检查
            if (!skipped.contains(x)) {
                checkExpression(null, x.getName());
            }
            return false;
        }

        @Override
        public boolean visit(SQLPropertyExpr x) {
            // 表名、函数前缀不检查，也不再进入前缀
            if (skipped.contains(x)) {
                return false;
            }
            SQLExpr owner = x.getOwner();
            // 前缀是名字时只取最后一段，与词法检查的“前缀.名字”一致；前缀是其他表达式时照常遍历
            String ownerName = owner instanceof SQLName name ? name.getSimpleName() : null;
            checkExpression(ownerName, x.getName());
            if (!(owner instanceof SQLName) && owner != null) {
                owner.accept(this);
            }
            return false;
        }

        /**
         * 表达式里的名字被方言禁止时拒绝。
         *
         * @param owner 前缀原文，没有时为 null
         * @param name  名字原文
         */
        private void checkExpression(String owner, String name) {
            if (isDeniedIdentifier(owner, name)) {
                throw new GuardRejectedException(DANGEROUS_FUNCTION, "不允许引用 " + shown(identifierKey(owner, name))
                        + "，它可能是不带括号的系统函数调用");
            }
        }
    }

    /**
     * 取函数调用里名字部分的文本：标识符和双引号名字去掉引号，被词法器当成关键字的名字用关键字本身。
     *
     * @param tok 词法单元
     * @return 名字
     */
    private static String callName(Tok tok) {
        return tok.token() == Token.IDENTIFIER || tok.token() == Token.LITERAL_ALIAS
                ? SQLUtils.normalize(tok.text()) : tok.token().name();
    }

    /**
     * 判断是否为看样例数据的查询：单表，没有 WHERE、GROUP BY、HAVING、ORDER BY、DISTINCT、聚合、连接、子查询、UNION，
     * 且跳过的行数加返回行数不超过全表扫描阈值。这类查询取够行数就停，不会扫完全表。
     *
     * @param select  查询
     * @param visitor 已遍历过语句的统计访问器
     * @param limit   最终行数限制
     * @param tokens  重新生成的 SQL 的词法单元
     * @param policy  护栏策略
     * @return 是样例查询时为 true
     */
    private static boolean isSampleScan(SQLSelect select, SchemaStatVisitor visitor, Limit limit, List<Tok> tokens,
                                        GuardPolicy policy) {
        // UNION 不算
        if (!(select.getQuery() instanceof SQLSelectQueryBlock block)) {
            return false;
        }
        // FROM 必须是单张普通表，连接、子查询、没有 FROM 都不算
        if (!(block.getFrom() instanceof SQLExprTableSource)) {
            return false;
        }
        // 整条语句只有一个 SELECT，即没有子查询和 CTE
        if (tokens.stream().filter(t -> t.token() == Token.SELECT).count() != 1) {
            return false;
        }
        // 没有过滤、分组（含 HAVING）、排序、去重
        if (block.getWhere() != null || block.getGroupBy() != null || block.getOrderBy() != null
                || select.getOrderBy() != null || block.getDistionOption() != 0) {
            return false;
        }
        // 没有聚合函数和窗口函数
        if (!visitor.getAggregateFunctions().isEmpty() || tokens.stream().anyMatch(t -> t.token() == Token.OVER)) {
            return false;
        }
        // SQL_CALC_FOUND_ROWS 会读完全部行来计数
        if (tokens.stream().anyMatch(t -> t.token() == Token.IDENTIFIER && "SQL_CALC_FOUND_ROWS".equalsIgnoreCase(t.text()))) {
            return false;
        }
        SQLExpr offset = block.getLimit().getOffset();
        // 没有偏移量时取够行数就停
        if (offset == null) {
            return true;
        }
        // 偏移量不是常量时无法估算读取行数
        if (!(offset instanceof SQLIntegerExpr skip)) {
            return false;
        }
        // 跳过的行也要读：偏移量加行数不超过全表扫描阈值才算
        BigInteger read = new BigInteger(skip.getNumber().toString()).add(BigInteger.valueOf(limit.rows()));
        return read.compareTo(BigInteger.valueOf(policy.fullScanThreshold())) <= 0;
    }

    /**
     * UPDATE、DELETE 必须带 WHERE，且 WHERE 不能恒成立；LIMIT 不算条件。
     *
     * @param stmt UPDATE 或 DELETE 语句
     */
    private void checkConditional(SQLStatement stmt) {
        SQLExpr where = switch (stmt) {
            case MySqlUpdateStatement s -> s.getWhere();
            case MySqlDeleteStatement s -> s.getWhere();
            default -> null;
        };
        // 不带 WHERE，或条件不依赖每一行的数据却可能成立（恒真或无法判断的常量），都等于改整张表
        Truth truth = where == null ? Truth.TRUE : truth(where);
        if (truth == Truth.TRUE || truth == Truth.CONSTANT) {
            throw new GuardRejectedException(UNCONDITIONAL_WRITE, "你的权限不允许不带 WHERE 的 UPDATE、DELETE"
                    + "（WHERE 恒成立也算），请加上按行过滤的条件");
        }
    }

    /**
     * 对 WHERE 表达式做常量折叠：字面量 TRUE、非零数字、两个数字常量的比较、NOT 加常量、全部由常量组成的 AND、OR 能算出真假；
     * 不引用任何列、不含子查询的其他表达式按无法判断的常量处理。
     *
     * @param expr 表达式
     * @return 折叠结果
     */
    private Truth truth(SQLExpr expr) {
        return switch (expr) {
            case SQLBooleanExpr b -> b.getBooleanValue() ? Truth.TRUE : Truth.FALSE;
            case SQLIntegerExpr i -> truthOfNumber(i.getNumber());
            case SQLNumberExpr n -> truthOfNumber(n.getNumber());
            case SQLNotExpr n -> truth(n.getExpr()).negate();
            // ! 的写法
            case SQLUnaryExpr u when u.getOperator() == SQLUnaryOperator.Not || u.getOperator() == SQLUnaryOperator.NOT ->
                    truth(u.getExpr()).negate();
            case SQLBinaryOpExpr b when b.getOperator() == SQLBinaryOperator.BooleanAnd -> {
                Truth left = truth(b.getLeft());
                Truth right = truth(b.getRight());
                // 有一边恒假则恒假；有一边依赖行数据则依赖行数据；两边都恒真才恒真
                if (left == Truth.FALSE || right == Truth.FALSE) {
                    yield Truth.FALSE;
                }
                if (left == Truth.VARIES || right == Truth.VARIES) {
                    yield Truth.VARIES;
                }
                yield left == Truth.TRUE && right == Truth.TRUE ? Truth.TRUE : Truth.CONSTANT;
            }
            case SQLBinaryOpExpr b when b.getOperator() == SQLBinaryOperator.BooleanOr -> {
                Truth left = truth(b.getLeft());
                Truth right = truth(b.getRight());
                // 有一边恒真则恒真；有一边是可能成立的常量也按恒真处理
                if (left == Truth.TRUE || right == Truth.TRUE) {
                    yield Truth.TRUE;
                }
                if (left == Truth.CONSTANT || right == Truth.CONSTANT) {
                    yield Truth.CONSTANT;
                }
                yield left == Truth.VARIES || right == Truth.VARIES ? Truth.VARIES : Truth.FALSE;
            }
            case SQLBinaryOpExpr b when compareNumbers(b) != null -> compareNumbers(b) ? Truth.TRUE : Truth.FALSE;
            default -> referencesRows(expr) ? Truth.VARIES : Truth.CONSTANT;
        };
    }

    /**
     * 数字按 MySQL 的规则当作条件：非零为真。
     *
     * @param number 数字
     * @return 恒真或恒假；无法读出数值时为无法判断的常量
     */
    private static Truth truthOfNumber(Number number) {
        BigDecimal value = decimal(number);
        if (value == null) {
            return Truth.CONSTANT;
        }
        return value.signum() != 0 ? Truth.TRUE : Truth.FALSE;
    }

    /**
     * 比较两个数字常量。
     *
     * @param b 二元表达式
     * @return 比较结果；不是两个数字常量之间的比较时为 null
     */
    private static Boolean compareNumbers(SQLBinaryOpExpr b) {
        BigDecimal left = literalNumber(b.getLeft());
        BigDecimal right = literalNumber(b.getRight());
        if (left == null || right == null) {
            return null;
        }
        int c = left.compareTo(right);
        return switch (b.getOperator()) {
            case Equality, LessThanOrEqualOrGreaterThan -> c == 0;
            case NotEqual, LessThanOrGreater -> c != 0;
            case GreaterThan -> c > 0;
            case GreaterThanOrEqual -> c >= 0;
            case LessThan -> c < 0;
            case LessThanOrEqual -> c <= 0;
            default -> null;
        };
    }

    /**
     * 读出数字字面量的值。
     *
     * @param expr 表达式
     * @return 数值；不是数字字面量时为 null
     */
    private static BigDecimal literalNumber(SQLExpr expr) {
        return switch (expr) {
            case SQLIntegerExpr i -> decimal(i.getNumber());
            case SQLNumberExpr n -> decimal(n.getNumber());
            default -> null;
        };
    }

    /**
     * 把数字转成任意精度的十进制数。
     *
     * @param number 数字
     * @return 十进制数；为空或无法转换时为 null
     */
    private static BigDecimal decimal(Number number) {
        if (number == null) {
            return null;
        }
        try {
            return new BigDecimal(number.toString());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * 判断表达式是否依赖每一行的数据：引用了列，或含子查询（可能与外层的行关联）。遍历漏掉的位置按不依赖处理，
     * 结果偏向判为常量，即偏向拒绝。
     *
     * @param expr 表达式
     * @return 依赖行数据时为 true
     */
    private boolean referencesRows(SQLExpr expr) {
        boolean[] found = {false};
        // 函数调用的前缀（库名、包名）不是列
        Set<SQLObject> owners = Collections.newSetFromMap(new IdentityHashMap<>());
        try {
            expr.accept(dialect.nodeVisitor(x -> {
                if (x instanceof SQLMethodInvokeExpr call && call.getOwner() != null) {
                    owners.add(call.getOwner());
                }
                // 前缀的各段也不是列
                if (x instanceof SQLPropertyExpr p && owners.contains(p) && p.getOwner() != null) {
                    owners.add(p.getOwner());
                }
                if (owners.contains(x)) {
                    return;
                }
                // 不带括号调用的函数（如 UTC_TIMESTAMP）被解析成标识符，不是列
                if (x instanceof SQLIdentifierExpr id && NILADIC_FUNCTIONS.contains(id.getName().toLowerCase(Locale.ROOT))) {
                    return;
                }
                if (x instanceof SQLIdentifierExpr || x instanceof SQLPropertyExpr || x instanceof SQLAllColumnExpr
                        || x instanceof SQLSelect) {
                    found[0] = true;
                }
            }));
        } catch (RuntimeException e) {
            // 遍历失败时无法确认，按常量处理
            return false;
        }
        return found[0];
    }

    /**
     * WHERE 表达式的折叠结果。
     */
    private enum Truth {
        // 恒真
        TRUE,
        // 恒假
        FALSE,
        // 不依赖行数据，但算不出真假
        CONSTANT,
        // 依赖每一行的数据
        VARIES;

        /**
         * 取 NOT 之后的结果。
         *
         * @return 真假互换，其余不变
         */
        Truth negate() {
            return switch (this) {
                case TRUE -> FALSE;
                case FALSE -> TRUE;
                default -> this;
            };
        }
    }

    /**
     * 一次检查的库范围和调用方权限。
     *
     * @param scope        数据源的库范围
     * @param permission   调用方的数据权限
     * @param writeTargets 写入的目标表名（按对象身份比较），读语句为空
     */
    private record Reach(SchemaScope scope, DataPermission permission, Set<SQLObject> writeTargets) {
    }

    /**
     * 完整遍历语法树的结果。
     *
     * @param tables      所有表名位置的名字
     * @param cteNames    去掉引号的小写 CTE 名字
     * @param queryBlocks 查询块个数
     * @param unprintable 是否含方言打印时会丢掉的写法
     * @param unions      所有层的集合运算
     */
    private record TableWalk(List<SQLName> tables, Set<String> cteNames, int queryBlocks, boolean unprintable,
                             List<SQLUnionQuery> unions) {
    }

    /**
     * 最终生效的行数限制。
     *
     * @param rows   行数
     * @param change 改动类型
     * @param inSql  是否写在 SQL 里；集合运算不改写 SQL 时为 false，由执行时的 setMaxRows 保证
     */
    private record Limit(int rows, LimitChange change, boolean inSql) {
    }

    /**
     * 词法单元。
     *
     * @param token 类型
     * @param text  文本，标识符带原始引号
     * @param source 原文（按位置截取，去掉两端空白）
     */
    private record Tok(Token token, String text, String source) {
    }
}
