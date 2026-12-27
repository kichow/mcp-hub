package com.mcphub.nacos;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.json.JsonMapper;

/**
 * Nacos 配置内容脱敏：键名命中密钥规则的值替换为 {@code ******}，URL 内嵌凭据不论类型都替换。
 * 宁可多替换，不可漏替换；不命中的内容保持原样；内部出错时整段替换，不返回原文。
 */
public final class SecretRedactor {

    // 替换后的固定值
    public static final String MASK = "******";

    // 默认密钥键名规则，整段匹配；允许复数 s 和末尾编号（password1、db_password_2）
    private static final String DEFAULT_KEYS = "(?:password|passwd|pwd|secret|token|access[-_]?key|secret[-_]?key"
            + "|private[-_]?key|credential|api[-_]?key)s?(?:[-_]?\\d+)?";

    // 键名匹配忽略大小写（含 Unicode 大小写）
    private static final int KEY_FLAGS = Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;

    // 按词边界取键名后缀时的长度上限，也是交给额外规则的整段键名长度上限（更长的直接当密钥）
    private static final int MAX_SUFFIX = 256;

    // Hadoop 写法里 <name> 内容（含空白和 CDATA 包装）的长度上限
    private static final int MAX_NAME_SPAN = 512;

    // 跨行找配对括号时最多扫多少字符
    private static final int MAX_BRACKET_SPAN = 64 * 1024;

    // 键名末尾 [..] 最多剥几层
    private static final int MAX_BRACKETS = 8;

    // 文本里的键名记号：可带引号、可带 -D 前缀；前面不能紧挨着键名字符
    private static final Pattern KEY_TOKEN =
            Pattern.compile("(?<![\\w.\\[\\]])(?:-D)?([\"']?)([A-Za-z_][\\w.\\-\\[\\]]*+)\\1");

    // 行内值里出现「空白 + 下一个键 + 分隔符」时，值在空白处结束
    private static final Pattern NEXT_KEY = Pattern.compile("(?<![ \\t])[ \\t]++-*+[\"']?[A-Za-z_][\\w.\\-\\[\\]]*+[\"']?"
            + "[ \\t]*+(?:=(?!=)|:(?=[ \\t\"']|$)|[\\uFF1A\\uFF1D])");

    // 键名之前只有缩进、注释符、列表符或 export/set 时，视为整行的键值对
    private static final Pattern LINE_START = Pattern.compile("[\\s#!/;*\\-]*+(?:(?:export|set)\\s+)?");

    // 行内未加引号的值遇到这些字符即结束（查询串、流式集合、引号、标签）
    private static final String DELIMS = "&;,}]\"'<";

    // XML/HTML 属性，值可带双引号、单引号或不带引号（HTML）；属性名前不能紧挨着名字字符
    private static final Pattern ATTR = Pattern.compile("(?<![\\w.:\\-])([A-Za-z_][\\w.\\-:]*+)\\s*+=\\s*+"
            + "(?:\"([^\"]*+)\"|'([^']*+)'|([^\\s\"'=<>`]++))");

    // XML/HTML 结束标签
    private static final Pattern CLOSE_TAG = Pattern.compile("</([A-Za-z_][\\w.\\-:]*+)\\s*+>");

    // Oracle thin 写法 jdbc:oracle:thin:user/pass@host
    private static final Pattern ORACLE_THIN =
            Pattern.compile(":thin:([^/@\\s:\"'<>]++)/([^@\\s\"'<>/]++)@", Pattern.CASE_INSENSITIVE);

    // 不带 scheme 的 user:pass@host[:port]，只认整个值或列表项；密码取到最后一个 @
    private static final Pattern BARE_CREDENTIAL = Pattern.compile(
            "[A-Za-z][A-Za-z0-9._~%!$*+\\-]*+:(.+)@(?:[A-Za-z0-9.\\-]++|\\[[0-9A-Fa-f:.]++\\])(?::\\d++)?");

    // URL 冒号后是端口再接查询串（host:8080/api?e=a@b.com），@ 在查询串里，不是密码
    private static final Pattern PORT_QUERY = Pattern.compile("\\d++(?:/[^?#]*+)?\\?.*+", Pattern.DOTALL);

    // YAML 锚点引用 *name
    private static final Pattern YAML_ALIAS = Pattern.compile("\\*([^\\s,\\[\\]{}]++)\\s*+(?:#.*+)?");

    // YAML 锚点定义 &name
    private static final Pattern YAML_ANCHOR = Pattern.compile("&([^\\s,\\[\\]{}]++)");

    // JSON 按词法单元读取（允许重复键，只用于定位），字符串值改写后用它重新转义
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    // 默认规则
    private final Pattern defaultKeys = Pattern.compile(DEFAULT_KEYS, KEY_FLAGS);

    // 数据源配置的额外规则
    private final List<Pattern> extraKeys;

    // 测试用钩子：在脱敏开始前调用，用来模拟内部异常
    private final Runnable beforeRedact;

    public SecretRedactor(List<String> extraKeyPatterns) {
        this(extraKeyPatterns, () -> { });
    }

    SecretRedactor(List<String> extraKeyPatterns, Runnable beforeRedact) {
        this.beforeRedact = beforeRedact;
        List<Pattern> patterns = new ArrayList<>();
        if (extraKeyPatterns != null) {
            for (String p : extraKeyPatterns) {
                // 逗号拆分留下的空项忽略
                if (p == null || p.isBlank()) {
                    continue;
                }
                try {
                    patterns.add(Pattern.compile(p.strip(), KEY_FLAGS));
                } catch (PatternSyntaxException e) {
                    throw new IllegalArgumentException("额外密钥键名规则不是合法的正则表达式：" + p, e);
                }
            }
        }
        this.extraKeys = List.copyOf(patterns);
    }

    /**
     * 按配置类型脱敏。
     *
     * @param content 配置内容
     * @param type    Nacos 配置类型（properties、yaml、json、text、xml、html），忽略大小写；null 或未知按文本处理
     */
    public Redacted redact(String content, String type) {
        if (content == null || content.isEmpty()) {
            return new Redacted(content, 0);
        }
        try {
            beforeRedact.run();
            // BOM 原样保留在开头，不参与解析
            String bom = content.charAt(0) == '\uFEFF' ? "\uFEFF" : "";
            String body = content.substring(bom.length());
            Counter counter = new Counter(2L * body.length() + MAX_BRACKET_SPAN);
            String kind = type == null ? "" : type.strip().toLowerCase(Locale.ROOT);
            String out = switch (kind) {
                case "properties" -> finalPass(properties(body, counter), counter);
                case "yaml", "yml" -> text(body, counter);
                case "json" -> {
                    String json = json(body, counter);
                    // 解析失败按文本规则处理
                    yield json != null ? json : text(body, counter);
                }
                // 文本及未知类型里常见 yaml 写法，按 yaml 规则处理（yaml 规则已包含逐行键值规则）
                default -> text(body, counter);
            };
            return new Redacted(bom + out, counter.count);
        } catch (RuntimeException | StackOverflowError e) {
            // 脱敏出错时宁可整段替换，也不返回原文
            return new Redacted(MASK, 1);
        }
    }

    // ---------- 键名判定 ----------

    // 键名最后一段（再按 _、-、空白、驼峰切出的后缀）整段命中任一规则即为密钥
    private boolean isSecretKey(String rawKey) {
        String key = stripQuotes(rawKey.strip());
        // 末尾的 [..]：数字是下标直接去掉，非数字（如 map[password]）也当键名判定
        for (int n = 0; n < MAX_BRACKETS && key.endsWith("]"); n++) {
            int open = key.lastIndexOf('[');
            if (open < 0) {
                break;
            }
            String inner = stripQuotes(key.substring(open + 1, key.length() - 1).strip());
            if (!inner.isEmpty() && inner.length() <= MAX_SUFFIX && !inner.chars().allMatch(Character::isDigit)
                    && isSecretKey(inner)) {
                return true;
            }
            key = key.substring(0, open);
        }
        // 最后一段：. 分隔属性路径，: 分隔 XML 命名空间，/ 分隔路径式键名
        int cut = Math.max(key.lastIndexOf('.'), Math.max(key.lastIndexOf(':'), key.lastIndexOf('/')));
        String segment = key.substring(cut + 1);
        int len = segment.length();
        for (int start = 0; start < len; start++) {
            if (start > 0 && (!isWordStart(segment, start) || len - start > MAX_SUFFIX)) {
                continue;
            }
            String candidate = segment.substring(start);
            if (defaultKeys.matcher(candidate).matches()) {
                return true;
            }
            for (Pattern p : extraKeys) {
                // 额外规则由管理员填写，超长键名不交给它匹配，直接当密钥
                if (candidate.length() > MAX_SUFFIX || p.matcher(candidate).matches()) {
                    return true;
                }
            }
        }
        return false;
    }

    // 词边界：前一个字符是 _、- 或空白，或驼峰的大写起点（含 APIKey 这种缩写后接单词）
    private static boolean isWordStart(String s, int i) {
        char prev = s.charAt(i - 1);
        if (prev == '_' || prev == '-' || Character.isWhitespace(prev)) {
            return true;
        }
        char ch = s.charAt(i);
        if (!Character.isUpperCase(ch)) {
            return false;
        }
        if (Character.isLowerCase(prev) || Character.isDigit(prev)) {
            return true;
        }
        return Character.isUpperCase(prev) && i + 1 < s.length() && Character.isLowerCase(s.charAt(i + 1));
    }

    private static String stripQuotes(String s) {
        if (s.length() >= 2) {
            char first = s.charAt(0);
            char last = s.charAt(s.length() - 1);
            if ((first == '"' || first == '\'') && last == first) {
                return s.substring(1, s.length() - 1);
            }
        }
        return s;
    }

    // ---------- 文本规则 ----------

    // yaml、文本、XML、HTML 及未知类型：yaml 规则（含逐行键值规则），再跑 XML 和 URL 规则
    private String text(String content, Counter counter) {
        return finalPass(yaml(content, counter), counter);
    }

    // 所有类型最后都跑：XML 元素和属性、URL 内嵌凭据、不带 scheme 的凭据
    private String finalPass(String content, Counter counter) {
        return bareCredentials(urls(xml(content, counter), counter), counter);
    }

    // 在一行（或一段值）里找 key=value、key: value，键名命中则替换值；lineMode 为 true 时行首键名的值取到行尾
    private String scan(String s, boolean lineMode, Counter counter) {
        int len = s.length();
        Matcher m = KEY_TOKEN.matcher(s);
        Matcher nextKey = NEXT_KEY.matcher(s).useAnchoringBounds(false).useTransparentBounds(true);
        // 行首前缀（缩进、注释符、列表符、export）结束的位置，只算一次
        Matcher prefix = LINE_START.matcher(s);
        int prefixEnd = prefix.lookingAt() ? prefix.end() : 0;
        StringBuilder out = null;
        int copied = 0;
        int pos = 0;
        counter.open = null;
        while (pos < len && m.find(pos)) {
            pos = m.end();
            boolean quoted = !m.group(1).isEmpty();
            int p = skipBlank(s, m.end());
            if (p >= len) {
                break;
            }
            boolean atLineStart = lineMode && m.start() <= prefixEnd;
            // 占位符默认值 ${DB_PASSWORD:xxx}
            boolean placeholder = m.start() >= 2 && s.startsWith("${", m.start() - 2);
            char sep = s.charAt(p);
            boolean hasNext = p + 1 < len;
            if (sep == '=') {
                // == 是比较不是赋值
                if (hasNext && s.charAt(p + 1) == '=') {
                    continue;
                }
            } else if (sep == ':') {
                if (hasNext && s.charAt(p + 1) == ':') {
                    continue;
                }
                // 行内的冒号要求后面有空白或引号、或键名带引号，避免把 URL 的 scheme:、host:port 当键值
                char after = hasNext ? s.charAt(p + 1) : ' ';
                boolean separated = isBlank(after) || after == '"' || after == '\'';
                if (!separated && !quoted && !atLineStart && !placeholder) {
                    continue;
                }
            } else if (sep != '\uFF1A' && sep != '\uFF1D') {
                // 全角冒号、全角等号也当分隔符
                continue;
            }
            if (!isSecretKey(m.group(2))) {
                continue;
            }
            int vs = skipBlank(s, p + 1);
            if (vs >= len) {
                pos = len;
                continue;
            }
            int from;
            int to;
            char first = s.charAt(vs);
            if (first == '"' || first == '\'') {
                // 带引号的值只替换引号里面；本行没有收尾引号就替换到行尾，记下引号由调用方往后找
                int close = closingQuote(s, vs);
                from = vs + 1;
                to = close < 0 ? len : close;
                pos = close < 0 ? len : close + 1;
                if (close < 0) {
                    counter.open = new Open(first, null, atLineStart);
                }
            } else if (first == '[' || first == '{') {
                // 数组、对象整体替换到配对的括号；本行没有配对就替换到行尾，记下深度由调用方接着往后找
                Bracket bracket = new Bracket(0);
                int close = bracket.close(s, vs);
                from = vs;
                to = close < 0 ? len : close + 1;
                pos = to;
                if (close < 0) {
                    counter.open = new Open((char) 0, bracket, atLineStart);
                } else if (atLineStart && !cleanTail(s, close + 1)) {
                    // 行首键名的值：括号后面紧跟的内容（如 [Kd]9x#）也是值的一部分，替换到行尾
                    to = trimEnd(s, vs, len);
                    pos = len;
                } else {
                    // 行内的值：括号后面紧跟的字符（如 [x]y）也是值，到空白或分隔符为止
                    to = valueTailEnd(s, close + 1);
                    pos = to;
                }
            } else if (atLineStart) {
                from = vs;
                to = trimEnd(s, vs, len);
                pos = len;
            } else {
                // 值遇到分隔符结束；不以空白结束（密码可含空格），但空白后跟下一个键值时在空白处结束
                int end = vs;
                while (end < len && DELIMS.indexOf(s.charAt(end)) < 0) {
                    if (isBlank(s.charAt(end)) && !isBlank(s.charAt(end - 1))
                            && nextKey.region(end, len).lookingAt()) {
                        break;
                    }
                    end++;
                }
                from = vs;
                to = trimEnd(s, vs, end);
                pos = end;
            }
            String value = s.substring(from, to);
            if (value.isEmpty() || value.equals(MASK)) {
                continue;
            }
            if (out == null) {
                out = new StringBuilder(len);
            }
            out.append(s, copied, from).append(MASK);
            copied = to;
            counter.count++;
        }
        if (out == null) {
            return s;
        }
        return out.append(s, copied, len).toString();
    }

    // 从 from 起跳过紧跟在括号值后面的字符，到空白或行内分隔符为止
    private static int valueTailEnd(String s, int from) {
        int i = from;
        while (i < s.length() && !Character.isWhitespace(s.charAt(i)) && DELIMS.indexOf(s.charAt(i)) < 0) {
            i++;
        }
        return i;
    }

    // 括号后面是空白、空白加注释、或下一个键值时，括号值到此为止
    private static boolean cleanTail(String s, int from) {
        String rest = s.substring(from);
        if (rest.isBlank()) {
            return true;
        }
        if (isBlank(rest.charAt(0)) && rest.strip().startsWith("#")) {
            return true;
        }
        return NEXT_KEY.matcher(rest).lookingAt();
    }

    // 括号配对：跨行时带着深度接着找，跳过引号里的内容；双引号没在本行收尾就当到行尾为止，
    // 单引号没在本行收尾就当普通字符（如 [it's, x]）
    private static final class Bracket {

        // 尚未配对的开括号数
        int depth;

        Bracket(int depth) {
            this.depth = depth;
        }

        // 从 from 起扫描，深度回到 0 的位置，本行没有返回 -1
        int close(String s, int from) {
            // 本行出现过没收尾的单引号后，后面的单引号都当普通字符，避免反复扫到行尾
            boolean literalApostrophe = false;
            for (int i = from; i < s.length(); i++) {
                char ch = s.charAt(i);
                if (ch == '"' || (ch == '\'' && !literalApostrophe)) {
                    int end = findQuote(s, i + 1, ch);
                    if (end >= 0) {
                        i = end;
                    } else if (ch == '"') {
                        return -1;
                    } else {
                        literalApostrophe = true;
                    }
                } else if (ch == '[' || ch == '{') {
                    depth++;
                } else if ((ch == ']' || ch == '}') && --depth == 0) {
                    return i;
                }
            }
            return -1;
        }
    }

    // 跨行未收尾的值：引号（quote 非 0）或括号
    private record Open(char quote, Bracket bracket, boolean lineStart) {

        // 在一行里找收尾位置，没有返回 -1
        int close(String t) {
            return quote != 0 ? findQuote(t, 0, quote) : bracket.close(t, 0);
        }
    }

    // 从 fromLine 的下一行起找收尾，最多扫 MAX_BRACKET_SPAN 个字符且受全局预算限制；返回 {行号, 列}，找不到返回 null。
    // 因为预算用完而没找完时置 counter.exhausted
    private static int[] findCloseBelow(List<Line> lines, int fromLine, Open open, Counter counter) {
        long budget = counter.bracketBudget;
        long limit = Math.min(MAX_BRACKET_SPAN, budget);
        long scanned = 0;
        boolean cut = false;
        int[] found = null;
        for (int j = fromLine + 1; j < lines.size(); j++) {
            String t = lines.get(j).body;
            scanned += t.length() + 1;
            if (scanned > limit) {
                cut = true;
                break;
            }
            int close = open.close(t);
            if (close >= 0) {
                found = new int[] {j, close};
                break;
            }
        }
        counter.bracketBudget -= Math.min(scanned, limit);
        counter.exhausted = found == null && cut && budget < MAX_BRACKET_SPAN;
        return found;
    }

    // 从开引号位置找收尾引号，找不到返回 -1
    private static int closingQuote(String s, int open) {
        return findQuote(s, open + 1, s.charAt(open));
    }

    // 从 from 起找收尾引号：双引号内跳过反斜杠转义，单引号内 '' 是转义的单引号
    private static int findQuote(String s, int from, char quote) {
        for (int i = from; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (quote == '"' && ch == '\\') {
                i++;
            } else if (ch == quote) {
                if (quote == '\'' && i + 1 < s.length() && s.charAt(i + 1) == '\'') {
                    i++;
                    continue;
                }
                return i;
            }
        }
        return -1;
    }

    // ---------- XML / HTML ----------

    // <key>value</key>、key="value"；name/key 属性命中时同标签的 value 属性和元素内容；
    // <name>密钥键名</name> 后面紧跟的 <value> 元素（Hadoop 写法）
    private String xml(String content, Counter counter) {
        if (content.indexOf('<') < 0) {
            return content;
        }
        int len = content.length();
        Map<String, List<int[]>> closes = closeTags(content);
        StringBuilder out = new StringBuilder(len);
        int copied = 0;
        int i = 0;
        boolean pendingValue = false;
        while (i < len) {
            int lt = content.indexOf('<', i);
            if (lt < 0) {
                break;
            }
            // 标签名
            int ne = lt + 1;
            if (ne >= len || !(Character.isLetter(content.charAt(ne)) || content.charAt(ne) == '_')
                    || content.charAt(ne) > 0x7f) {
                i = lt + 1;
                continue;
            }
            while (ne < len && isNameChar(content.charAt(ne))) {
                ne++;
            }
            // 标签体：引号里的 > 不算结束；遇到 < 说明不是标签
            int k = ne;
            char quote = 0;
            while (k < len) {
                char ch = content.charAt(k);
                if (ch == '<') {
                    break;
                }
                if (quote != 0) {
                    if (ch == quote) {
                        quote = 0;
                    }
                } else if (ch == '"' || ch == '\'') {
                    quote = ch;
                } else if (ch == '>') {
                    break;
                }
                k++;
            }
            if (k >= len || content.charAt(k) != '>') {
                i = k;
                continue;
            }
            String name = content.substring(lt + 1, ne);
            String body = content.substring(ne, k);
            boolean selfClosing = body.stripTrailing().endsWith("/");
            // 先看 name/key 属性是否点名了密钥，如 <property name="password" value="x"/>
            boolean named = false;
            Matcher a = ATTR.matcher(body);
            while (a.find()) {
                String attrName = a.group(1);
                if ((attrName.equalsIgnoreCase("name") || attrName.equalsIgnoreCase("key"))
                        && isSecretKey(attrValue(a))) {
                    named = true;
                }
            }
            String newBody = redactAttributes(body, a, named, counter);
            out.append(content, copied, ne).append(newBody).append('>');
            copied = k + 1;
            i = k + 1;
            if (selfClosing) {
                continue;
            }
            boolean ownName = isSecretKey(name);
            boolean hadoopValue = pendingValue && name.equalsIgnoreCase("value");
            int[] close = nextClose(closes, name, i);
            if (ownName || hadoopValue || (named && close != null)) {
                pendingValue = false;
                int innerEnd;
                if (close != null) {
                    innerEnd = close[0];
                } else {
                    // 没有结束标签：替换到行尾
                    innerEnd = i;
                    while (innerEnd < len && content.charAt(innerEnd) != '\n' && content.charAt(innerEnd) != '\r') {
                        innerEnd++;
                    }
                }
                String inner = content.substring(i, innerEnd);
                if (!inner.isBlank() && !inner.strip().equals(MASK)) {
                    out.append(MASK);
                    counter.count++;
                } else {
                    out.append(inner);
                }
                copied = innerEnd;
                i = innerEnd;
            } else if (name.equalsIgnoreCase("name") || name.equalsIgnoreCase("key")) {
                // <name>db.password</name> 只是键名，记下来，下一个 <value> 整体替换；只看短的键名，避免反复拷贝长内容
                pendingValue = close != null && close[0] - i <= MAX_NAME_SPAN
                        && isSecretKey(unwrapCdata(content.substring(i, close[0]).strip()));
            }
        }
        return out.append(content, copied, len).toString();
    }

    // <![CDATA[db.password]]> 取出里面的文本
    private static String unwrapCdata(String s) {
        if (s.startsWith("<![CDATA[") && s.endsWith("]]>")) {
            return s.substring(9, s.length() - 3).strip();
        }
        return s;
    }

    private static boolean isNameChar(char ch) {
        return ch < 0x80 && (Character.isLetterOrDigit(ch) || ch == '_' || ch == '.' || ch == '-' || ch == ':');
    }

    // 属性名命中，或标签已被 name/key 点名时的 value 属性，值替换为 MASK
    private String redactAttributes(String body, Matcher a, boolean named, Counter counter) {
        a.reset();
        StringBuilder out = null;
        int copied = 0;
        while (a.find()) {
            String attrName = a.group(1);
            if (!isSecretKey(attrName) && !(named && attrName.equalsIgnoreCase("value"))) {
                continue;
            }
            int group = a.group(2) != null ? 2 : a.group(3) != null ? 3 : 4;
            int vStart = a.start(group);
            int vEnd = a.end(group);
            // 不带引号的值紧挨着自闭合的 />，斜杠不算值
            if (group == 4 && vEnd == body.length() && body.charAt(vEnd - 1) == '/') {
                vEnd--;
            }
            String value = body.substring(vStart, vEnd);
            if (value.isEmpty() || value.equals(MASK)) {
                continue;
            }
            if (out == null) {
                out = new StringBuilder(body.length());
            }
            out.append(body, copied, vStart).append(MASK);
            copied = vEnd;
            counter.count++;
        }
        if (out == null) {
            return body;
        }
        return out.append(body, copied, body.length()).toString();
    }

    private static String attrValue(Matcher a) {
        if (a.group(2) != null) {
            return a.group(2);
        }
        return a.group(3) != null ? a.group(3) : a.group(4);
    }

    // 一次扫出所有结束标签，按小写标签名分组，位置递增
    private static Map<String, List<int[]>> closeTags(String content) {
        Map<String, List<int[]>> closes = new HashMap<>();
        Matcher m = CLOSE_TAG.matcher(content);
        while (m.find()) {
            closes.computeIfAbsent(m.group(1).toLowerCase(Locale.ROOT), k -> new ArrayList<>())
                    .add(new int[] {m.start(), m.end()});
        }
        return closes;
    }

    // 位置 from 之后第一个同名结束标签，二分查找
    private static int[] nextClose(Map<String, List<int[]>> closes, String name, int from) {
        List<int[]> list = closes.get(name.toLowerCase(Locale.ROOT));
        if (list == null) {
            return null;
        }
        int lo = 0;
        int hi = list.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (list.get(mid)[0] < from) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return lo < list.size() ? list.get(lo) : null;
    }

    // ---------- URL 内嵌凭据 ----------

    private String urls(String content, Counter counter) {
        String out = schemeCredentials(content, counter);
        Matcher m = ORACLE_THIN.matcher(out);
        StringBuilder sb = null;
        int copied = 0;
        while (m.find()) {
            String pass = m.group(2);
            if (pass.equals(MASK)) {
                continue;
            }
            if (sb == null) {
                sb = new StringBuilder(out.length());
            }
            sb.append(out, copied, m.start(2)).append(MASK);
            copied = m.end(2);
            counter.count++;
        }
        return sb == null ? out : sb.append(out, copied, out.length()).toString();
    }

    // scheme://user:pass@host：授权段取到空白、引号、尖括号或下一个 ://，密码取到最后一个 @ 之前，
    // 用户名可含 @，密码可含未编码的 # 和 /；冒号后是「端口 + 路径」时不算密码
    private static String schemeCredentials(String content, Counter counter) {
        StringBuilder out = null;
        int copied = 0;
        int from = 0;
        while (true) {
            int sep = content.indexOf("://", from);
            if (sep < 0) {
                break;
            }
            int start = sep + 3;
            int next = content.indexOf("://", start);
            int limit = next < 0 ? content.length() : next;
            // 授权段到空白或尖括号为止；先在第一个引号前找 @（引号多半是字段边界），找不到再把引号算进密码
            int end = start;
            int quote = -1;
            while (end < limit) {
                char ch = content.charAt(end);
                if (Character.isWhitespace(ch) || ch == '<' || ch == '>') {
                    break;
                }
                if (quote < 0 && (ch == '"' || ch == '\'')) {
                    quote = end;
                }
                end++;
            }
            int at = lastAt(content, start, quote < 0 ? end : quote);
            if (quote >= 0 && at >= start) {
                end = quote;
            } else if (quote >= 0) {
                at = lastAt(content, start, end);
            }
            from = Math.max(end, start);
            int colon = start;
            while (colon < at && content.charAt(colon) != ':') {
                colon++;
            }
            if (at < start || colon >= at) {
                continue;
            }
            String user = content.substring(start, colon);
            String pass = content.substring(colon + 1, at);
            if (user.indexOf('/') >= 0 || user.indexOf('?') >= 0 || user.indexOf('#') >= 0
                    || pass.isEmpty() || pass.equals(MASK) || PORT_QUERY.matcher(pass).matches()) {
                continue;
            }
            if (out == null) {
                out = new StringBuilder(content.length());
            }
            out.append(content, copied, colon + 1).append(MASK);
            copied = at;
            counter.count++;
        }
        return out == null ? content : out.append(content, copied, content.length()).toString();
    }

    // [start, end) 里最后一个 @，没有返回 start - 1；只在授权段内找，避免每个 :// 都扫到全文开头或结尾
    private static int lastAt(String content, int start, int end) {
        int at = end - 1;
        while (at >= start && content.charAt(at) != '@') {
            at--;
        }
        return at;
    }

    // user:pass@host[:port]：只看每行的整个值（行首、- 列表项后、第一个 = 或「: 」后）及其中逗号分隔的各项
    private static String bareCredentials(String content, Counter counter) {
        if (content.indexOf('@') < 0) {
            return content;
        }
        StringBuilder out = new StringBuilder(content.length());
        for (Line line : Line.split(content)) {
            out.append(bareCredentialsInLine(line.body, counter)).append(line.eol);
        }
        return out.toString();
    }

    private static String bareCredentialsInLine(String s, Counter counter) {
        if (s.indexOf('@') < 0) {
            return s;
        }
        int len = s.length();
        int head = skipBlank(s, 0);
        while (head < len && isListItem(s, head)) {
            head = skipBlank(s, head + 1);
        }
        // 第一个 = 或「: 」之后是值
        int valueStart = -1;
        for (int i = 0; i < len; i++) {
            char ch = s.charAt(i);
            if (ch == '=' || (ch == ':' && (i + 1 == len || isBlank(s.charAt(i + 1))))) {
                valueStart = skipBlank(s, i + 1);
                break;
            }
        }
        // 两个起点各自按逗号拆项，命中的密码位置按起点去重排序后统一替换
        TreeMap<Integer, Integer> masks = new TreeMap<>();
        for (int start : new int[] {head, valueStart}) {
            int item = start;
            while (item >= 0 && item < len) {
                int end = item;
                while (end < len && !Character.isWhitespace(s.charAt(end)) && s.charAt(end) != ',') {
                    end++;
                }
                int after = skipBlank(s, end);
                if (after < len && s.charAt(after) != ',') {
                    break;
                }
                // 带 scheme 的 URL 已由前一步处理
                if (end > item && !s.substring(item, end).contains("://")) {
                    Matcher m = BARE_CREDENTIAL.matcher(s).region(item, end);
                    if (m.matches() && !m.group(1).equals(MASK)) {
                        masks.put(m.start(1), m.end(1));
                    }
                }
                item = skipBlank(s, after + 1);
            }
        }
        if (masks.isEmpty()) {
            return s;
        }
        StringBuilder out = new StringBuilder(len);
        int copied = 0;
        for (Map.Entry<Integer, Integer> mask : masks.entrySet()) {
            if (mask.getKey() < copied) {
                continue;
            }
            out.append(s, copied, mask.getKey()).append(MASK);
            copied = mask.getValue();
            counter.count++;
        }
        return out.append(s, copied, len).toString();
    }

    // ---------- properties ----------

    private String properties(String content, Counter counter) {
        List<Line> lines = Line.split(content);
        StringBuilder out = new StringBuilder(content.length());
        for (int i = 0; i < lines.size(); i++) {
            Line line = lines.get(i);
            String s = line.body;
            int k = skipPropertyBlank(s, 0);
            if (k >= s.length()) {
                out.append(s).append(line.eol);
                continue;
            }
            // 注释不是键值，但注释掉的旧密码同样按文本规则替换
            char first = s.charAt(k);
            if (first == '#' || first == '!') {
                out.append(scan(s, true, counter)).append(line.eol);
                continue;
            }
            // 行尾奇数个反斜杠表示值续到下一行，整段算一个逻辑行
            int last = i;
            while (last + 1 < lines.size() && continues(lines.get(last).body)) {
                last++;
            }
            // 键名、分隔符可能被续行拆开（spring.datasource.pass\ 换行 word=x），按拼好的逻辑行解析
            String logical = s;
            int firstLen = s.length();
            if (last > i) {
                firstLen = s.length() - 1;
                StringBuilder joined = new StringBuilder(s.substring(0, firstLen));
                for (int j = i + 1; j <= last; j++) {
                    String t = lines.get(j).body;
                    int tEnd = j < last ? t.length() - 1 : t.length();
                    joined.append(t, skipPropertyBlank(t, 0), Math.max(skipPropertyBlank(t, 0), tEnd));
                }
                logical = joined.toString();
            }
            // 键名到第一个未转义的 =、: 或空白为止
            int ke = k;
            while (ke < logical.length()) {
                char ch = logical.charAt(ke);
                if (ch == '\\') {
                    ke += 2;
                    continue;
                }
                if (ch == '=' || ch == ':' || ch == ' ' || ch == '\t' || ch == '\f') {
                    break;
                }
                ke++;
            }
            ke = Math.min(ke, logical.length());
            int vs = skipPropertyBlank(logical, ke);
            if (vs < logical.length() && (logical.charAt(vs) == '=' || logical.charAt(vs) == ':')) {
                vs = skipPropertyBlank(logical, vs + 1);
            }
            String value = logical.substring(vs).strip();
            if (isSecretKey(unescape(logical.substring(k, ke)))) {
                if (value.isEmpty() || value.equals(MASK)) {
                    // 空值或已替换过，原样保留
                    for (int j = i; j <= last; j++) {
                        out.append(lines.get(j).body).append(lines.get(j).eol);
                    }
                } else if (vs <= firstLen) {
                    // 整个逻辑值（含续行）替换为一个 MASK
                    out.append(s, 0, vs).append(MASK).append(lines.get(last).eol);
                    counter.count++;
                } else {
                    // 键名或分隔符跨行：合成一行输出
                    out.append(logical, 0, vs).append(MASK).append(lines.get(last).eol);
                    counter.count++;
                }
            } else {
                // 非密钥的值里可能嵌着 key=value（如 JDBC URL 参数），逐个物理行查
                int firstVs = Math.min(vs, s.length());
                out.append(s, 0, firstVs).append(scan(s.substring(firstVs), false, counter)).append(line.eol);
                for (int j = i + 1; j <= last; j++) {
                    out.append(scan(lines.get(j).body, false, counter)).append(lines.get(j).eol);
                }
            }
            i = last;
        }
        return out.toString();
    }

    private static boolean continues(String s) {
        int n = 0;
        for (int i = s.length() - 1; i >= 0 && s.charAt(i) == '\\'; i--) {
            n++;
        }
        return n % 2 == 1;
    }

    private static int skipPropertyBlank(String s, int i) {
        while (i < s.length() && (s.charAt(i) == ' ' || s.charAt(i) == '\t' || s.charAt(i) == '\f')) {
            i++;
        }
        return i;
    }

    // 还原键名转义（\\uXXXX、\\xXX、\\=、\\: 等），p\\u0061ssword 与 password 等价
    private static String unescape(String key) {
        if (key.indexOf('\\') < 0) {
            return key;
        }
        StringBuilder sb = new StringBuilder(key.length());
        for (int i = 0; i < key.length(); i++) {
            char ch = key.charAt(i);
            if (ch != '\\' || i + 1 >= key.length()) {
                sb.append(ch);
                continue;
            }
            char next = key.charAt(i + 1);
            if (next == 'u' && isHex(key, i + 2, 4)) {
                sb.append((char) Integer.parseInt(key.substring(i + 2, i + 6), 16));
                i += 5;
            } else if (next == 'x' && isHex(key, i + 2, 2)) {
                sb.append((char) Integer.parseInt(key.substring(i + 2, i + 4), 16));
                i += 3;
            } else {
                sb.append(next);
                i++;
            }
        }
        return sb.toString();
    }

    private static boolean isHex(String s, int from, int digits) {
        if (from + digits > s.length()) {
            return false;
        }
        for (int i = from; i < from + digits; i++) {
            if (Character.digit(s.charAt(i), 16) < 0) {
                return false;
            }
        }
        return true;
    }

    // ---------- yaml ----------

    private String yaml(String content, Counter counter) {
        List<Line> lines = Line.split(content);
        Set<String> secretAnchors = secretAnchors(lines);
        StringBuilder out = new StringBuilder(content.length());
        // 显式键 "? key" 换行 ": value" 的键名和缩进
        String explicitKey = null;
        int explicitIndent = -1;
        for (int i = 0; i < lines.size(); i++) {
            Line line = lines.get(i);
            String s = line.body;
            int indent = indent(s);
            if (indent >= s.length()) {
                out.append(s).append(line.eol);
                continue;
            }
            char first = s.charAt(indent);
            boolean indicator = indent + 1 == s.length() || isBlank(s.charAt(indent + 1));
            YamlKey key;
            if (first == '?' && indicator) {
                String name = s.substring(indent + 1);
                int comment = name.indexOf(" #");
                explicitKey = (comment < 0 ? name : name.substring(0, comment)).strip();
                explicitIndent = indent;
                key = null;
            } else if (first == ':' && indicator && indent == explicitIndent && explicitKey != null) {
                key = new YamlKey(explicitKey, indent, indent);
                explicitKey = null;
            } else {
                key = first == '#' ? null : YamlKey.parse(s, indent);
            }
            // 注释、纯值行、流式集合行按文本规则处理
            if (key == null) {
                out.append(scan(s, true, counter));
                i = finishLine(lines, i, out, counter);
                continue;
            }
            boolean secret = isSecretKey(key.name);
            // 普通键名含 =、空白、双引号时（如 a=1 password=x token: t），键名部分本身也可能有键值
            char keyFirst = s.charAt(key.start);
            String name = key.name;
            if (keyFirst != '"' && keyFirst != '\'' && keyFirst != ':'
                    && (name.indexOf('=') >= 0 || name.indexOf('"') >= 0 || name.chars().anyMatch(Character::isWhitespace))) {
                if (!secret) {
                    // 不是密钥：整行按文本规则处理
                    out.append(scan(s, true, counter));
                    i = finishLine(lines, i, out, counter);
                    continue;
                }
                // 是密钥（如 my password）：键名部分连同冒号先按文本规则查，再按 yaml 规则替换值和下面的块
                String keyPart = scan(s.substring(0, key.colon + 1), true, counter);
                s = keyPart + s.substring(key.colon + 1);
                key = new YamlKey(name, key.start, keyPart.length() - 1);
            }
            int vs = skipBlank(s, key.colon + 1);
            Matcher anchor = YAML_ANCHOR.matcher(s).region(vs, s.length());
            boolean anchored = anchor.lookingAt();
            boolean anchoredSecret = anchored && secretAnchors.contains(anchor.group(1));
            if (!secret && !anchoredSecret) {
                out.append(s, 0, vs).append(scan(s.substring(vs), false, counter));
                i = finishLine(lines, i, out, counter);
                continue;
            }
            // 锚点 &name 保留，只替换它后面的值
            if (anchored) {
                vs = skipBlank(s, anchor.end());
            }
            if (vs < s.length() && (s.charAt(vs) == '"' || s.charAt(vs) == '\'')) {
                i = quotedSecret(lines, i, s, vs, out, counter);
                continue;
            }
            String inline = s.substring(vs);
            // 密钥的值可能跨行：块标量、多行普通标量、子映射、列表，都取比键名更深的行
            boolean inlineEmpty = inline.isBlank() || inline.startsWith("#");
            int last = i;
            boolean sameIndentList = false;
            for (int j = i + 1; j < lines.size(); j++) {
                String t = lines.get(j).body;
                if (t.isBlank()) {
                    continue;
                }
                int ti = indent(t);
                if (ti > key.start) {
                    last = j;
                } else if (inlineEmpty && ti == key.start && isListItem(t, ti) && (last == i || sameIndentList)) {
                    // YAML 允许列表与父键同缩进
                    sameIndentList = true;
                    last = j;
                } else {
                    break;
                }
            }
            // 流式集合跨行且后续行没有更深缩进时，按括号配对找到结束行
            if (!inline.isEmpty() && (inline.charAt(0) == '[' || inline.charAt(0) == '{')) {
                Bracket bracket = new Bracket(0);
                if (bracket.close(s, vs) < 0) {
                    int[] close = findCloseBelow(lines, i, new Open((char) 0, bracket, false), counter);
                    if (close != null) {
                        last = Math.max(last, close[0]);
                    } else if (counter.exhausted) {
                        // 预算用完：宁可替换到结尾
                        last = lines.size() - 1;
                    }
                }
            }
            if (last == i && (inlineEmpty || inline.strip().equals(MASK))) {
                // 空值（null）或已替换过，原样保留
                out.append(s).append(line.eol);
                continue;
            }
            if (inlineEmpty) {
                out.append(s.substring(0, vs).stripTrailing()).append(' ');
            } else {
                out.append(s, 0, vs);
            }
            out.append(MASK).append(lines.get(last).eol);
            counter.count++;
            // 末尾空行不属于被替换的块，跳过的只到最后一个内容行
            i = last;
        }
        return out.toString();
    }

    // 密钥的值带引号：只替换引号里面，收尾引号可在后面任意一行（不看缩进），之后的内容接着按文本规则查；
    // 一直没有收尾引号就替换到结尾。返回处理到的最后一行
    private int quotedSecret(List<Line> lines, int i, String s, int vs, StringBuilder out, Counter counter) {
        char quote = s.charAt(vs);
        int lineNo = i;
        int close = closingQuote(s, vs);
        while (close < 0 && lineNo + 1 < lines.size()) {
            lineNo++;
            close = findQuote(lines.get(lineNo).body, 0, quote);
        }
        Line closing = lines.get(lineNo);
        String inner = lineNo == i
                ? s.substring(vs + 1, close < 0 ? s.length() : close)
                : "x";
        out.append(s, 0, vs + 1);
        if (inner.isEmpty() || inner.equals(MASK)) {
            out.append(inner);
        } else {
            out.append(MASK);
            counter.count++;
        }
        if (close < 0) {
            out.append(closing.eol);
            return lineNo;
        }
        // 收尾引号之后的内容当作新的一行，按完整的行规则接着处理
        out.append(quote);
        lines.set(lineNo, new Line(closing.body.substring(close + 1), closing.eol));
        return lineNo - 1;
    }

    // 一行输出完后收尾：最后一个值是没收尾的引号或括号时，往后找收尾处，中间的行一并替换，
    // 收尾之后的内容当作新的一行（接在同一输出行后面）按完整的行规则处理；
    // 64 KB 内找不到就替换到本行缩进块结束，预算用完则替换到结尾。返回下一轮循环前的行号
    private int finishLine(List<Line> lines, int i, StringBuilder out, Counter counter) {
        Open open = counter.open;
        counter.open = null;
        if (open == null) {
            out.append(lines.get(i).eol);
            return i;
        }
        int[] close = findCloseBelow(lines, i, open, counter);
        if (close == null) {
            if (counter.exhausted) {
                out.append(lines.get(i).eol);
                if (i + 1 < lines.size()) {
                    out.append(MASK);
                    counter.count++;
                }
                return lines.size() - 1;
            }
            int base = indent(lines.get(i).body);
            int last = i;
            for (int k = i + 1; k < lines.size(); k++) {
                String t = lines.get(k).body;
                if (t.isBlank()) {
                    continue;
                }
                if (indent(t) <= base) {
                    break;
                }
                last = k;
            }
            out.append(lines.get(last).eol);
            return last;
        }
        Line closing = lines.get(close[0]);
        String rest;
        if (open.quote() != 0) {
            out.append(open.quote());
            rest = closing.body.substring(close[1] + 1);
        } else if (open.lineStart() && !cleanTail(closing.body, close[1] + 1)) {
            // 行首键名的括号值，配对之后紧跟的内容也属于值
            out.append(closing.eol);
            return close[0];
        } else {
            // 行内的括号值：配对之后紧跟的字符也是值
            rest = closing.body.substring(valueTailEnd(closing.body, close[1] + 1));
        }
        lines.set(close[0], new Line(rest, closing.eol));
        return close[0] - 1;
    }

    // 密钥键名的值是 *alias 时，记下锚点名，锚点定义处的值同样替换
    private Set<String> secretAnchors(List<Line> lines) {
        Set<String> anchors = new HashSet<>();
        for (Line line : lines) {
            String s = line.body;
            int indent = indent(s);
            if (indent >= s.length() || s.charAt(indent) == '#') {
                continue;
            }
            YamlKey key = YamlKey.parse(s, indent);
            if (key == null || !isSecretKey(key.name)) {
                continue;
            }
            Matcher alias = YAML_ALIAS.matcher(s).region(skipBlank(s, key.colon + 1), s.length());
            if (alias.matches()) {
                anchors.add(alias.group(1));
            }
        }
        return anchors;
    }

    private static boolean isListItem(String s, int indent) {
        return s.charAt(indent) == '-' && (indent + 1 == s.length() || isBlank(s.charAt(indent + 1)));
    }

    // 缩进宽度，制表符按一列算（YAML 不允许制表符缩进，这里从宽处理）
    private static int indent(String s) {
        return skipBlank(s, 0);
    }

    // YAML 键：可在列表符 "- " 之后，可带引号；普通键到第一个后跟空白的冒号为止；
    // 行首 { 后紧跟带引号的键（非法 JSON 的首行）也当键
    private record YamlKey(String name, int start, int colon) {

        static YamlKey parse(String s, int indent) {
            int i = indent;
            while (i < s.length() && isListItem(s, i)) {
                i = skipBlank(s, i + 1);
            }
            if (i >= s.length()) {
                return null;
            }
            if (s.charAt(i) == '{') {
                int q = skipBlank(s, i + 1);
                if (q < s.length() && (s.charAt(q) == '"' || s.charAt(q) == '\'')) {
                    i = q;
                }
            }
            char first = s.charAt(i);
            if (first == '"' || first == '\'') {
                int close = closingQuote(s, i);
                if (close < 0) {
                    return null;
                }
                int p = skipBlank(s, close + 1);
                if (p < s.length() && s.charAt(p) == ':' && (p + 1 == s.length() || isBlank(s.charAt(p + 1)))) {
                    // 双引号键名可含转义，"p\\u0061ssword" 即 password
                    String name = s.substring(i + 1, close);
                    return new YamlKey(first == '"' ? unescape(name) : name, i, p);
                }
                return null;
            }
            if (first == '#' || first == '{' || first == '[') {
                return null;
            }
            for (int p = i; p < s.length(); p++) {
                char ch = s.charAt(p);
                if (ch == '#' && p > i && isBlank(s.charAt(p - 1))) {
                    return null;
                }
                if (ch == ':' && (p + 1 == s.length() || isBlank(s.charAt(p + 1)))) {
                    return new YamlKey(s.substring(i, p).strip(), i, p);
                }
            }
            return null;
        }
    }

    // ---------- json ----------

    // 按词法单元改写原文：命中键名的值（任意类型）换成 "******"，其他字符串值按文本规则再查，键名里的 URL 凭据也替换；
    // 原格式、重复键都保留。解析失败、不是对象/数组、有多个根值或尾部多余内容时返回 null
    private String json(String content, Counter total) {
        // 用单独的计数，解析到一半失败时不把已计的次数带出去
        Counter counter = new Counter(total.bracketBudget);
        StringBuilder out = new StringBuilder(content.length());
        int copied = 0;
        try (JsonParser p = MAPPER.createParser(content)) {
            JsonToken t = p.nextToken();
            if (t != JsonToken.START_OBJECT && t != JsonToken.START_ARRAY) {
                return null;
            }
            int depth = 0;
            while (t != null) {
                int start = (int) p.currentTokenLocation().getCharOffset();
                if (t == JsonToken.PROPERTY_NAME) {
                    String name = p.currentName();
                    String renamed = urls(name, counter);
                    if (!renamed.equals(name)) {
                        out.append(content, copied, start).append(MAPPER.writeValueAsString(renamed));
                        copied = closingQuote(content, start) + 1;
                    }
                    t = p.nextToken();
                    if (isSecretKey(name)) {
                        int vStart = (int) p.currentTokenLocation().getCharOffset();
                        int vEnd;
                        boolean keep = false;
                        if (t.isStructStart()) {
                            p.skipChildren();
                            vEnd = (int) p.currentTokenLocation().getCharOffset() + 1;
                        } else if (t == JsonToken.VALUE_STRING) {
                            String v = p.getString();
                            keep = v.isEmpty() || v.equals(MASK);
                            vEnd = closingQuote(content, vStart) + 1;
                        } else {
                            keep = t == JsonToken.VALUE_NULL;
                            vEnd = literalEnd(content, vStart);
                        }
                        if (!keep) {
                            out.append(content, copied, vStart).append('"').append(MASK).append('"');
                            copied = vEnd;
                            counter.count++;
                        }
                        t = p.nextToken();
                    }
                    continue;
                }
                if (t.isStructStart()) {
                    depth++;
                } else if (t.isStructEnd()) {
                    depth--;
                } else if (t == JsonToken.VALUE_STRING) {
                    String v = p.getString();
                    String redacted = text(v, counter);
                    if (!redacted.equals(v)) {
                        out.append(content, copied, start).append(MAPPER.writeValueAsString(redacted));
                        copied = closingQuote(content, start) + 1;
                    }
                }
                t = p.nextToken();
                // 根值结束后还有内容：不是单个 JSON 文档
                if (depth == 0 && t != null) {
                    return null;
                }
            }
        } catch (JacksonException e) {
            return null;
        } finally {
            total.bracketBudget = counter.bracketBudget;
        }
        if (counter.count == 0) {
            return content;
        }
        total.count += counter.count;
        return out.append(content, copied, content.length()).toString();
    }

    // 数字、true/false/null 字面量的结束位置
    private static int literalEnd(String s, int start) {
        int i = start;
        while (i < s.length() && (Character.isLetterOrDigit(s.charAt(i)) || "+-.".indexOf(s.charAt(i)) >= 0)) {
            i++;
        }
        return i;
    }

    // ---------- 公共小工具 ----------

    private static boolean isBlank(char ch) {
        return ch == ' ' || ch == '\t';
    }

    private static int skipBlank(String s, int i) {
        while (i < s.length() && isBlank(s.charAt(i))) {
            i++;
        }
        return i;
    }

    private static int trimEnd(String s, int from, int to) {
        while (to > from && Character.isWhitespace(s.charAt(to - 1))) {
            to--;
        }
        return to;
    }

    private static final class Counter {

        // 替换了几处
        int count;

        // scan 处理的最后一个值在行尾还没收尾（引号或括号）时记在这里
        Open open;

        // 最近一次跨行查找因为预算用完而没找完
        boolean exhausted;

        // 跨行找收尾的总字符预算，保证整体线性
        long bracketBudget;

        Counter(long bracketBudget) {
            this.bracketBudget = bracketBudget;
        }
    }

    // 一行内容和它原来的换行符（\n、\r\n、\r，以及 YAML 1.1 认作换行的 NEL、LS、PS），拼回去与原文一致
    private record Line(String body, String eol) {

        static List<Line> split(String s) {
            List<Line> lines = new ArrayList<>();
            int start = 0;
            int i = 0;
            while (i < s.length()) {
                char ch = s.charAt(i);
                if (ch == '\n' || ch == '\u0085' || ch == '\u2028' || ch == '\u2029') {
                    lines.add(new Line(s.substring(start, i), s.substring(i, i + 1)));
                    start = ++i;
                } else if (ch == '\r') {
                    int end = i + 1 < s.length() && s.charAt(i + 1) == '\n' ? i + 2 : i + 1;
                    lines.add(new Line(s.substring(start, i), s.substring(i, end)));
                    start = i = end;
                } else {
                    i++;
                }
            }
            if (start < s.length()) {
                lines.add(new Line(s.substring(start), ""));
            }
            return lines;
        }
    }
}
