package com.mcphub.mysql;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 解析 {@code SHOW GRANTS} 的输出，找出账号拥有的写权限。
 */
final class MySqlGrants {

    // 需要告警的权限名，也是警告里列出的顺序，按完整权限名匹配：ALL PRIVILEGES 列在最前；
    // 写数据和改表结构的权限；能改库对象（视图、触发器、事件、存储过程）、账号、全局状态或读写服务器文件的权限；
    // 能转授权限的 GRANT OPTION 列在最后
    private static final List<String> WRITE_PRIVILEGES = List.of("ALL PRIVILEGES", "INSERT", "UPDATE", "DELETE",
            "CREATE", "DROP", "ALTER", "INDEX", "CREATE VIEW", "TRIGGER", "EVENT", "CREATE ROUTINE", "ALTER ROUTINE",
            "CREATE USER", "SUPER", "FILE", "GRANT OPTION");

    // 只改监控配置、不涉及业务数据的库：只对这些库生效的授权不算写权限
    private static final Set<String> IGNORED_SCHEMAS = Set.of("information_schema", "performance_schema");

    // 授权行开头的关键字
    private static final String GRANT = "GRANT";

    // 权限列表与授权对象之间的关键字
    private static final String ON = "ON";

    // 行尾的 WITH GRANT OPTION 表示能把这些权限转授他人
    private static final Pattern WITH_GRANT_OPTION = Pattern.compile("\\bWITH\\s+GRANT\\s+OPTION\\s*$",
            Pattern.CASE_INSENSITIVE);

    // 对象前面可能出现的对象类型
    private static final Pattern OBJECT_TYPE = Pattern.compile("^(TABLE|FUNCTION|PROCEDURE)\\s+",
            Pattern.CASE_INSENSITIVE);

    private static final String WARNING_PREFIX = "账号有写权限（";
    private static final String WARNING_SUFFIX = "），建议改用只读账号";

    private MySqlGrants() {
    }

    /**
     * 找出授权行里的写权限，按固定顺序返回、去重。认不出的行跳过。
     *
     * @param grantLines {@code SHOW GRANTS} 返回的每一行
     * @return 命中的权限名，没有时为空列表
     */
    static List<String> writePrivileges(List<String> grantLines) {
        Set<String> found = new LinkedHashSet<>();
        for (String line : grantLines) {
            if (line == null) {
                continue;
            }
            Grant grant = parse(line.trim());
            if (grant == null || ignoredSchema(grant.object())) {
                continue;
            }
            for (String raw : grant.privileges()) {
                String p = raw.trim().replaceAll("\\s+", " ").toUpperCase(Locale.ROOT);
                // ALL 与 ALL PRIVILEGES 同义
                found.add(p.equals("ALL") ? "ALL PRIVILEGES" : p);
            }
            if (WITH_GRANT_OPTION.matcher(line.trim()).find()) {
                found.add("GRANT OPTION");
            }
        }
        List<String> hits = new ArrayList<>();
        for (String p : WRITE_PRIVILEGES) {
            if (found.contains(p)) {
                hits.add(p);
            }
        }
        return hits;
    }

    /** 一行授权：权限名（已去掉列名列表）和 ON 后面的全部文本（对象及其后的 TO 部分）。 */
    private record Grant(List<String> privileges, String object) {
    }

    /**
     * 解析「GRANT 权限列表 ON 对象 TO 账号」。只在权限列表部分去掉列名括号，引号（反引号、双引号）里的括号、逗号和
     * ON 都不算分隔；角色授予（GRANT `r`@`%` TO ...）在引号外没有 ON，返回 null。
     */
    private static Grant parse(String line) {
        if (line.length() <= GRANT.length() || !line.regionMatches(true, 0, GRANT, 0, GRANT.length())
                || !Character.isWhitespace(line.charAt(GRANT.length()))) {
            return null;
        }
        List<String> privileges = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        // 当前所在引号，0 表示不在引号里
        char quote = 0;
        // 列名列表的括号层数
        int depth = 0;
        for (int i = GRANT.length(); i < line.length(); i++) {
            char c = line.charAt(i);
            if (quote != 0) {
                if (c == quote) {
                    // 连写两个引号表示引号本身，仍在引号里
                    if (i + 1 < line.length() && line.charAt(i + 1) == quote) {
                        i++;
                    } else {
                        quote = 0;
                    }
                }
                continue;
            }
            if (c == '`' || c == '"') {
                quote = c;
            } else if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth = Math.max(0, depth - 1);
            } else if (depth > 0) {
                continue;
            } else if (c == ',') {
                privileges.add(current.toString());
                current.setLength(0);
            } else if (Character.isWhitespace(c) && keywordAt(line, i, ON)) {
                privileges.add(current.toString());
                int j = i;
                while (Character.isWhitespace(line.charAt(j))) {
                    j++;
                }
                // keywordAt 已保证 ON 后面还有字符
                return new Grant(privileges, line.substring(j + ON.length()).trim());
            } else {
                current.append(c);
            }
        }
        return null;
    }

    /**
     * 从空白位置 i 起跳过空白后，是否是独立的关键字（后面跟空白）。
     */
    private static boolean keywordAt(String line, int i, String keyword) {
        int j = i;
        while (j < line.length() && Character.isWhitespace(line.charAt(j))) {
            j++;
        }
        int end = j + keyword.length();
        return end < line.length() && line.regionMatches(true, j, keyword, 0, keyword.length())
                && Character.isWhitespace(line.charAt(end));
    }

    /**
     * 生成给管理员看的警告文案。
     *
     * @param hits 命中的权限名
     * @return 警告文案
     */
    static String warning(List<String> hits) {
        return WARNING_PREFIX + String.join("、", hits) + WARNING_SUFFIX;
    }

    /**
     * 授权对象是否只限于 information_schema、performance_schema 中的某个库（或库里的表）。
     * 全局授权（*.*）、带通配符的库名、mysql 和 sys 库都不排除。
     */
    private static boolean ignoredSchema(String object) {
        String obj = OBJECT_TYPE.matcher(object).replaceFirst("");
        String schema;
        int end;
        if (!obj.isEmpty() && (obj.charAt(0) == '`' || obj.charAt(0) == '\'' || obj.charAt(0) == '"')) {
            char quote = obj.charAt(0);
            StringBuilder sb = new StringBuilder();
            int i = 1;
            while (i < obj.length()) {
                char c = obj.charAt(i);
                if (c == quote) {
                    // 连写两个引号表示引号本身
                    if (i + 1 < obj.length() && obj.charAt(i + 1) == quote) {
                        sb.append(c);
                        i += 2;
                        continue;
                    }
                    break;
                }
                sb.append(c);
                i++;
            }
            schema = sb.toString();
            end = i + 1;
        } else {
            end = obj.indexOf('.');
            if (end < 0) {
                return false;
            }
            schema = obj.substring(0, end);
        }
        // 后面紧跟“.”才是“库名.对象”的写法；*.* 的库名是 *，不在排除名单里
        if (end >= obj.length() || obj.charAt(end) != '.') {
            return false;
        }
        // 库级授权里未转义的 % 是通配符，可能匹配业务库
        if (schema.replace("\\\\", "").replace("\\%", "").contains("%")) {
            return false;
        }
        String literal = schema.replace("\\_", "_").replace("\\%", "%").toLowerCase(Locale.ROOT);
        return IGNORED_SCHEMAS.contains(literal);
    }
}
