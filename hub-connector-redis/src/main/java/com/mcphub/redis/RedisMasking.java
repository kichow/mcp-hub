package com.mcphub.redis;

import com.mcphub.core.GuardPolicy;
import com.mcphub.core.MaskStrategy;
import com.mcphub.core.Masker;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.exc.UnexpectedEndOfInputException;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.json.JsonReadFeature;

/**
 * Redis 值的脱敏，规则与 SQL 数据源的列名规则相同（hub.guard.mask-rules 加数据源追加的规则），按名字处理：
 * <ul>
 *   <li>hash 字段、stream 消息字段的值：按字段名；</li>
 *   <li>JSON 格式的值（去掉开头空白后以 {、[ 或 " 开头）：按属性名在原文上逐个替换，其余内容和格式不变。
 *       敏感属性（或敏感字段）下的对象、数组整体按它的规则处理，里面的值自己的名字命中别的规则时按自己的；
 *       字符串里又是一段 JSON 的（序列化了两次），解开后同样处理。</li>
 * </ul>
 * 没有名字可依据的普通字符串（如 GET 一个直接存手机号的 key）不处理。脱敏是防止无意泄露，不防蓄意绕过。
 */
final class RedisMasking {

    // 宽松解析：兼容单引号、不带引号的属性名、尾逗号、注释、字符串里的换行等常见的非标准写法，免得因格式问题丢内容
    private static final JsonFactory JSON = JsonFactory.builder()
            .enable(JsonReadFeature.ALLOW_SINGLE_QUOTES, JsonReadFeature.ALLOW_UNQUOTED_PROPERTY_NAMES,
                    JsonReadFeature.ALLOW_TRAILING_COMMA, JsonReadFeature.ALLOW_JAVA_COMMENTS,
                    JsonReadFeature.ALLOW_NON_NUMERIC_NUMBERS, JsonReadFeature.ALLOW_LEADING_ZEROS_FOR_NUMBERS,
                    JsonReadFeature.ALLOW_UNESCAPED_CONTROL_CHARS,
                    JsonReadFeature.ALLOW_BACKSLASH_ESCAPING_ANY_CHARACTER)
            .build();

    // JSON 被截断（只读了开头一段）时，从不完整的那一项起丢掉，末尾加这个标记
    static final String CUT_MARK = "…";

    // JSON 中途格式有误时，从出错的那一项起丢掉，末尾加这个说明
    private static final String BROKEN_MARK = "…(JSON 格式有误，后面的内容已省略)";

    // 字符串里嵌套 JSON 最多解开几层
    private static final int MAX_NESTED = 3;

    // 慢日志里命令参数从第几个起遮住（前两个是命令名和 key）
    private static final int SLOWLOG_KEPT_ARGS = 2;

    private static final String FULL_MASK = "******";

    // 回复里是值（而不是 key、字段名、统计数字）的命令：值是 JSON 时按属性名脱敏
    private static final Set<String> VALUE_COMMANDS = Set.of("MGET", "GETRANGE", "LINDEX", "LRANGE", "SMEMBERS",
            "SRANDMEMBER", "SSCAN", "ZRANGE", "ZREVRANGE", "ZRANGEBYSCORE", "ZREVRANGEBYSCORE", "ZRANGEBYLEX",
            "ZREVRANGEBYLEX", "ZRANDMEMBER", "ZSCAN");

    private final boolean enabled;
    private final Masker masker;

    /**
     * @param policy 数据源的护栏策略，取是否脱敏和生效的脱敏规则
     */
    RedisMasking(GuardPolicy policy) {
        this.enabled = policy.masking();
        this.masker = new Masker(policy.maskRules());
    }

    /**
     * 是否开启脱敏。
     *
     * @return 开启时为 true
     */
    boolean enabled() {
        return enabled;
    }

    /**
     * 对一条命令的原始回复脱敏。字节值是合法 UTF-8 时才处理，处理过的换成文本，没变化的保持原样。
     *
     * @param spec  命令描述
     * @param args  参数，带子命令的命令第一个是子命令
     * @param reply 原始回复
     * @return 脱敏后的回复
     */
    Object apply(CommandSpec spec, List<String> args, Object reply) {
        if (!enabled || reply == null) {
            return reply;
        }
        return switch (spec.name()) {
            // HGET key field
            case "HGET" -> args.size() > 1 ? named(args.get(1), reply) : reply;
            // HMGET key field...：回复与字段一一对应
            case "HMGET" -> {
                if (!(reply instanceof List<?> values)) {
                    yield reply;
                }
                List<Object> out = new ArrayList<>(values.size());
                for (int i = 0; i < values.size(); i++) {
                    out.add(i + 1 < args.size() ? named(args.get(i + 1), values.get(i)) : values.get(i));
                }
                yield out;
            }
            case "HGETALL" -> pairs(reply);
            // 带 WITHVALUES 时是字段、值交替，否则只有字段名；选项只认它该在的位置
            case "HRANDFIELD" -> RedisGuard.options(spec, args).containsKey("WITHVALUES") ? pairs(reply) : reply;
            // [游标, [字段, 值, ...]]；NOVALUES 时只有字段名
            case "HSCAN" -> RedisGuard.options(spec, args).containsKey("NOVALUES") ? reply : scanPage(reply);
            // [[消息 ID, [字段, 值, ...]], ...]
            case "XRANGE", "XREVRANGE" -> entries(reply);
            case "XINFO STREAM" -> streamInfo(reply);
            case "SLOWLOG GET" -> slowlog(reply);
            default -> VALUE_COMMANDS.contains(spec.name()) ? jsonDeep(reply) : reply;
        };
    }

    /**
     * 对一段文本按 JSON 属性名脱敏；不是 JSON 时原样返回。文本可以只是开头一段（被截断）。
     *
     * @param text 文本
     * @return 脱敏后的文本
     */
    String json(String text) {
        return enabled ? json(text, null, 0) : text;
    }

    /**
     * 去掉开头的空白（含 BOM、不换行空格）后以 {、[ 或 " 开头，可能是 JSON。
     *
     * @param text 文本
     * @return 可能是 JSON 时为 true
     */
    static boolean looksLikeJson(String text) {
        int i = firstContent(text);
        if (i < 0) {
            return false;
        }
        char c = text.charAt(i);
        return c == '{' || c == '[' || c == '"';
    }

    /**
     * 按属性名脱敏，base 是外层（字段名或外层属性名）带下来的规则。
     * 截断时：不完整的是敏感值就从它丢掉；是不敏感的普通字符串就保留已读到的部分；字符串里还是 JSON 的，解开后同样处理。
     */
    private String json(String text, MaskStrategy base, int depth) {
        if (text == null || !looksLikeJson(text)) {
            return text;
        }
        int start = firstContent(text);
        // 开头的 BOM、不换行空格解析器不认，换成普通空格，长度不变，位置照旧对得上
        String parse = start == 0 ? text : " ".repeat(start) + text.substring(start);
        StringBuilder out = new StringBuilder(text.length());
        int copied = 0;
        // 当前正在读的这一项的起点；出错时从这里起丢掉
        int tokenStart = 0;
        boolean sawName = false;
        // 第一个读到的项：是对象或数组才可能是写坏了的 JSON，是字符串等单个值（如 CSV 行 "a","b"）就是普通文本
        JsonToken first = null;
        // 正在读的字符串值不敏感时为 true，读到一半截断了可以保留
        boolean plainString = false;
        // 每层容器带下来的规则：敏感属性下的对象、数组整体按它处理
        List<MaskStrategy> inherited = new ArrayList<>();
        inherited.add(base);
        try (JsonParser p = JSON.createParser(ObjectReadContext.empty(), parse)) {
            JsonToken t;
            while ((t = p.nextToken()) != null) {
                tokenStart = (int) p.currentTokenLocation().getCharOffset();
                plainString = false;
                if (first == null) {
                    first = t;
                }
                switch (t) {
                    case START_ARRAY, START_OBJECT -> inherited.add(strategyOf(p.currentName(), inherited));
                    case END_ARRAY, END_OBJECT -> {
                        if (inherited.size() > 1) {
                            inherited.removeLast();
                        }
                    }
                    case PROPERTY_NAME -> sawName = true;
                    case VALUE_NULL -> {
                        // 空值不处理
                    }
                    default -> {
                        MaskStrategy strategy = strategyOf(p.currentName(), inherited);
                        if (strategy != null) {
                            // 读完这个值才知道它在原文里的结束位置
                            String raw = p.getString();
                            int end = (int) p.currentLocation().getCharOffset();
                            out.append(text, copied, tokenStart).append(quote(String.valueOf(Masker.apply(strategy, raw))));
                            copied = end;
                        } else if (t == JsonToken.VALUE_STRING && depth < MAX_NESTED) {
                            plainString = true;
                            String raw = p.getString();
                            plainString = false;
                            // 字符串里又是一段 JSON（序列化了两次）：解开后同样处理
                            String inner = json(raw, null, depth + 1);
                            if (!inner.equals(raw)) {
                                int end = (int) p.currentLocation().getCharOffset();
                                out.append(text, copied, tokenStart).append(quote(inner));
                                copied = end;
                            }
                        }
                    }
                }
            }
        } catch (UnexpectedEndOfInputException e) {
            return truncated(text, out, copied, tokenStart, plainString, depth);
        } catch (JacksonException e) {
            // 从头就不是 JSON（没读到属性名，出错处也不在第一个冒号之后，如「{name}您好」这种模板）时原样返回；
            // 否则是写坏了的 JSON（第一个属性的值就写坏了时也算，如 Python 的 True），从出错处丢掉
            long at = e.getLocation() == null ? -1 : e.getLocation().getCharOffset();
            int colon = text.indexOf(':', start);
            boolean container = first == JsonToken.START_OBJECT || first == JsonToken.START_ARRAY;
            if (!sawName && (!container || colon < 0 || at <= colon)) {
                return text;
            }
            return out.append(text, copied, Math.max(copied, tokenStart)).append(BROKEN_MARK).toString();
        }
        // 没有替换任何值时返回原文
        return copied == 0 ? text : out.append(text, copied, text.length()).toString();
    }

    // 只读到开头一段时的处理：不完整的是不敏感的普通字符串就保留已读到的部分（里面像 JSON 时解开后脱敏），否则从它丢掉
    private String truncated(String text, StringBuilder out, int copied, int tokenStart, boolean plainString,
                             int depth) {
        if (!plainString) {
            return out.append(text, copied, Math.max(copied, tokenStart)).append(CUT_MARK).toString();
        }
        out.append(text, copied, tokenStart);
        String partial = unescapePartial(text, tokenStart + 1);
        if (looksLikeJson(partial) && depth < MAX_NESTED) {
            // 读了一半的字符串里是 JSON：解开、脱敏后重新转义，不带结尾的引号
            String inner = json(partial, null, depth + 1);
            // 里层截断时已经带了标记，外层只加一个
            if (inner.endsWith(CUT_MARK)) {
                inner = inner.substring(0, inner.length() - CUT_MARK.length());
            }
            String quoted = quote(inner);
            return out.append(quoted, 0, quoted.length() - 1).append(CUT_MARK).toString();
        }
        return out.append(text, tokenStart, text.length()).append(CUT_MARK).toString();
    }

    // 名字自己命中规则时按自己的，否则按外层带下来的
    private MaskStrategy strategyOf(String name, List<MaskStrategy> inherited) {
        MaskStrategy own = masker.strategyFor(name);
        return own != null ? own : inherited.getLast();
    }

    // 第一个不是空白（含 BOM、不换行空格）的字符的位置，没有时为 -1
    private static int firstContent(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (!Character.isWhitespace(c) && !Character.isSpaceChar(c) && c != '﻿') {
                return i;
            }
        }
        return -1;
    }

    // 从 from 起按 JSON 字符串的转义规则还原，读到结尾的引号或文本末尾为止；末尾不完整的转义丢掉
    private static String unescapePartial(String text, int from) {
        StringBuilder b = new StringBuilder();
        char quoteChar = from > 0 ? text.charAt(from - 1) : '"';
        for (int i = from; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == quoteChar) {
                break;
            }
            if (c != '\\') {
                b.append(c);
                continue;
            }
            if (i + 1 >= text.length()) {
                break;
            }
            char n = text.charAt(++i);
            switch (n) {
                case 'b' -> b.append('\b');
                case 'f' -> b.append('\f');
                case 'n' -> b.append('\n');
                case 'r' -> b.append('\r');
                case 't' -> b.append('\t');
                case 'u' -> {
                    if (i + 4 >= text.length()) {
                        return b.toString();
                    }
                    try {
                        b.append((char) Integer.parseInt(text.substring(i + 1, i + 5), 16));
                    } catch (NumberFormatException ex) {
                        return b.toString();
                    }
                    i += 4;
                }
                default -> b.append(n);
            }
        }
        return b.toString();
    }

    // 字段、值交替的列表：值按前一个字段名处理
    private Object pairs(Object reply) {
        if (!(reply instanceof List<?> list)) {
            return reply;
        }
        List<Object> out = new ArrayList<>(list);
        for (int i = 0; i + 1 < out.size(); i += 2) {
            String field = text(out.get(i));
            if (field != null) {
                out.set(i + 1, named(field, out.get(i + 1)));
            }
        }
        return out;
    }

    // 按字段名对一个值脱敏。字段名参数按普通文本发送（不按 key 的 \xNN 规则解码），这里直接用。
    // 值是 JSON 时按属性名处理，字段名命中的规则作为外层规则带下去（JSON 里的值都至少按它遮）；
    // 不是 JSON 时字段名命中规则就整体按它处理
    private Object named(String field, Object value) {
        String text = text(value);
        if (text == null) {
            return value;
        }
        MaskStrategy strategy = masker.strategyFor(field);
        if (looksLikeJson(text)) {
            String masked = json(text, strategy, 0);
            // 看着像 JSON 却没解析出可替换的值（如 "张三" <a@b.com>、{abc123}）：字段名命中规则时整体按它处理
            if (strategy != null && masked.equals(text)) {
                return Masker.apply(strategy, text);
            }
            return changedOr(value, text, masked);
        }
        return strategy != null ? Masker.apply(strategy, text) : value;
    }

    // SCAN 类的一页 [游标, [字段, 值, ...]]
    private Object scanPage(Object reply) {
        if (reply instanceof List<?> page && page.size() == 2) {
            return List.of(page.get(0), pairs(page.get(1)));
        }
        return reply;
    }

    // stream 消息列表 [[ID, [字段, 值, ...]], ...]
    private Object entries(Object reply) {
        if (!(reply instanceof List<?> list)) {
            return reply;
        }
        List<Object> out = new ArrayList<>(list.size());
        for (Object e : list) {
            out.add(entry(e));
        }
        return out;
    }

    // 一条 stream 消息 [ID, [字段, 值, ...]]
    private Object entry(Object e) {
        if (e instanceof List<?> m && m.size() == 2) {
            return List.of(m.get(0), pairs(m.get(1)));
        }
        return e;
    }

    // XINFO STREAM 是名字、值交替的列表，first-entry、last-entry 两项是完整的消息
    private Object streamInfo(Object reply) {
        if (!(reply instanceof List<?> list)) {
            return reply;
        }
        List<Object> out = new ArrayList<>(list);
        for (int i = 0; i + 1 < out.size(); i += 2) {
            String name = text(out.get(i));
            if ("first-entry".equals(name) || "last-entry".equals(name)) {
                out.set(i + 1, entry(out.get(i + 1)));
            }
        }
        return out;
    }

    // 慢日志 [[ID, 时间, 耗时, [命令, key, 参数...], 客户端地址, 客户端名], ...]：
    // 其他客户端命令里的值看不出名字，命令名和第一个参数（通常是 key）之后的参数一律遮住
    private static Object slowlog(Object reply) {
        if (!(reply instanceof List<?> list)) {
            return reply;
        }
        List<Object> out = new ArrayList<>(list.size());
        for (Object e : list) {
            if (e instanceof List<?> entry && entry.size() > 3 && entry.get(3) instanceof List<?> argv) {
                List<Object> masked = new ArrayList<>(argv.size());
                for (int i = 0; i < argv.size(); i++) {
                    masked.add(i < SLOWLOG_KEPT_ARGS ? argv.get(i) : FULL_MASK);
                }
                List<Object> copy = new ArrayList<>(entry);
                copy.set(3, masked);
                out.add(copy);
            } else {
                out.add(e);
            }
        }
        return out;
    }

    // 嵌套列表里的每个值都按 JSON 处理
    private Object jsonDeep(Object reply) {
        if (reply instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object o : list) {
                out.add(jsonDeep(o));
            }
            return out;
        }
        String text = text(reply);
        return text == null ? reply : changedOr(reply, text, json(text));
    }

    // 文本有变化时返回新文本，否则保持原来的对象（字节值仍按原来的方式整理）
    private static Object changedOr(Object original, String before, String after) {
        return after.equals(before) ? original : after;
    }

    // 字节值按 UTF-8 解码，不是合法 UTF-8 或不是字节、文本时为 null
    private static String text(Object value) {
        if (value instanceof byte[] b) {
            return RedisBytes.text(b, false);
        }
        return value instanceof String s ? s : null;
    }

    // 写成 JSON 字符串
    private static String quote(String s) {
        StringBuilder b = new StringBuilder(s.length() + 2).append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') {
                b.append('\\').append(c);
            } else if (c == '\n') {
                b.append("\\n");
            } else if (c == '\r') {
                b.append("\\r");
            } else if (c == '\t') {
                b.append("\\t");
            } else if (c < 0x20) {
                b.append(String.format("\\u%04x", (int) c));
            } else {
                b.append(c);
            }
        }
        return b.append('"').toString();
    }
}
