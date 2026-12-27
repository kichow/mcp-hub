package com.mcphub.redis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.core.Env;
import com.mcphub.core.GuardDefaults;
import com.mcphub.core.GuardOverrides;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.MaskRule;
import com.mcphub.core.MaskStrategy;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

class RedisMaskingTest {

    // 与平台默认的 hub.guard.mask-rules 相同
    static final List<MaskRule> RULES = List.of(
            new MaskRule(".*(phone|mobile).*|(.*_)?tel(_?[0-9]+)?(_?(no|num|number))?(_?[0-9]+)?", MaskStrategy.PHONE),
            new MaskRule(".*(id_?card|id_?no|identity|passport).*", MaskStrategy.ID_CARD),
            new MaskRule(".*e_?mail.*", MaskStrategy.EMAIL),
            new MaskRule(".*(password|passwd|pwd|secret|token).*", MaskStrategy.FULL));

    static GuardPolicy policy(Boolean masking) {
        return GuardPolicy.resolve(new GuardDefaults(200, 1000, 10, 5, 100000L, 1000, 2000, 256 * 1024, RULES,
                8L * 1024 * 1024, null), new GuardOverrides(null, null, null, null, null, masking, null), Env.TEST, "redis");
    }

    private final RedisMasking masking = new RedisMasking(policy(null));

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    // 脱敏只看命令名
    private static CommandSpec spec(String name) {
        return new CommandSpec(name, ReplyShape.ARRAY, SizeCheck.NONE, -1, -1, -1, java.util.Set.of(), false, 0,
                Integer.MAX_VALUE, ReadSize.WHOLE, false);
    }

    @Test
    void jsonMaskedByPropertyNameKeepingFormat() {
        assertEquals("{\"name\": \"张三\", \"mobile\": \"139****1111\", \"email\":\"***@b.com\", \"age\": 3}",
                masking.json("{\"name\": \"张三\", \"mobile\": \"13900001111\", \"email\":\"a@b.com\", \"age\": 3}"));
        // 嵌套对象、数组里的值按数组所在的属性名；数字值换成字符串；空值不动
        assertEquals("{\"u\":{\"phones\":[\"138****5678\",\"******\"],\"token\":\"******\",\"tel\":null}}",
                masking.json("{\"u\":{\"phones\":[\"13812345678\",123],\"token\":true,\"tel\":null}}"));
        assertEquals("[{\"idCard\":\"1****************4\"},{\"x\":1}]",
                masking.json("[{\"idCard\":\"110101199001011234\"},{\"x\":1}]"));
        // 宽松写法：单引号、不带引号的属性名、尾逗号
        assertEquals("{'phone':\"138****5678\", pwd: \"******\",}", masking.json("{'phone':'13812345678', pwd: 'x',}"));
        // 没有命中的属性原样返回（同一个对象）
        String plain = "{\"a\":\"13812345678\"}";
        assertSame(plain, masking.json(plain));
    }

    @Test
    void truncatedOrBrokenJsonDropsTheIncompletePart() {
        // 只读到开头一段：半截的手机号整项丢掉
        assertEquals("{\"name\":\"a\",\"phone\":…", masking.json("{\"name\":\"a\",\"phone\":\"1381"));
        // 截在不敏感的普通字符串里：保留已读到的部分
        assertEquals("{\"phone\":\"138****5678\",\"note\":\"abc…",
                masking.json("{\"phone\":\"13812345678\",\"note\":\"abc"));
        // 截在字符串里、字符串里又是 JSON：解开后脱敏，半截的敏感值丢掉
        String nested = masking.json("{\"data\":\"{\\\"email\\\":\\\"a@b.com\\\",\\\"phone\\\":\\\"1381");
        assertTrue(nested.contains("***@b.com") && !nested.contains("1381") && !nested.contains("a@b"), nested);
        // 写坏了的 JSON：读到过属性名，从出错处丢掉
        assertTrue(masking.json("{\"phone\":\"13812345678\" \"x\" ]").startsWith("{\"phone\":\"138****5678\""));
        // 第一个属性的值就写坏了（Python 的 True）：也算 JSON，从出错处丢掉，后面的手机号不会原样露出
        String py = masking.json("{'is_vip': True, 'phone': '13812345678'}");
        assertFalse(py.contains("13812345678"), py);
        // 从头就不是 JSON：原样返回
        assertEquals("{not json", masking.json("{not json"));
        assertEquals("{name}您好", masking.json("{name}您好"));
        assertEquals("13812345678", masking.json("13812345678"));
    }

    @Test
    void lenientInputsAndNestedEncodings() {
        // 字符串里的换行、开头的 BOM 和不换行空格
        assertEquals("{\"remark\":\"a\nb\",\"phone\":\"138****5678\"}",
                masking.json("{\"remark\":\"a\nb\",\"phone\":\"13812345678\"}"));
        assertEquals("\uFEFF\u00A0{\"phone\":\"138****5678\"}", masking.json("\uFEFF\u00A0{\"phone\":\"13812345678\"}"));
        // 序列化了两次的 JSON（整个值是一个 JSON 字符串），以及属性值里嵌的 JSON 字符串
        assertEquals("\"{\\\"phone\\\":\\\"138****5678\\\"}\"",
                masking.json("\"{\\\"phone\\\":\\\"13812345678\\\"}\""));
        assertEquals("{\"data\":\"{\\\"email\\\":\\\"***@b.com\\\"}\"}",
                masking.json("{\"data\":\"{\\\"email\\\":\\\"a@b.com\\\"}\"}"));
        // 敏感属性下的对象整体按它的规则遮，里面的值自己命中别的规则时按自己的
        assertEquals("{\"token\":{\"value\":\"******\",\"expire\":\"******\"},\"profile\":{\"email\":\"***@b.com\"}}",
                masking.json("{\"token\":{\"value\":\"abc\",\"expire\":3600},\"profile\":{\"email\":\"a@b.com\"}}"));
    }

    @Test
    void hashFieldHoldingJsonMaskedByPropertyNames() {
        // 字段名命中邮箱规则、值却是 JSON：按属性名处理，字段名的规则作为外层规则，不会只遮到第一个 @
        Object r = masking.apply(spec("HGET"), List.of("k", "email_info"),
                b("{\"email\":\"a@b.com\",\"phone\":\"13900001111\"}"));
        assertEquals("{\"email\":\"***@b.com\",\"phone\":\"139****1111\"}", r);
        Object list = masking.apply(spec("HGET"), List.of("k", "emails"), b("[\"alice@x.com\",\"bob@y.com\"]"));
        assertEquals("[\"***@x.com\",\"***@y.com\"]", list);
    }

    @Test
    void sensitiveFieldFallsBackWhenValueOnlyLooksLikeJson() {
        // 以引号、方括号、花括号开头却不是 JSON：按字段名整体处理，不能原样返回
        assertEquals("***@example.com>", masking.apply(spec("HGET"), List.of("k", "email"),
                b("\"Zhang San\" <zs@example.com>")));
        assertEquals("138****5678", masking.apply(spec("HGET"), List.of("k", "phone"), b("[138-1234-5678] home")));
        assertEquals("******", masking.apply(spec("HGET"), List.of("k", "user_token"), b("{abc123secretvalue}")));
        // 不敏感的字段、以引号开头的普通文本（CSV 行）原样返回
        Object csv = b("\"2026-01-01 10:00\",\"13812345678\",\"张三\"");
        assertSame(csv, masking.apply(spec("HGET"), List.of("k", "row"), csv));
        assertEquals("\"Note: call back\" later", masking.json("\"Note: call back\" later"));
    }

    @Test
    void optionsReadFromTheirPositionsOnly() {
        RedisGuard guard = new RedisGuard();
        // MATCH 的取值恰好是 NOVALUES：不是 NOVALUES 选项，值照常脱敏
        List<String> args = List.of("k", "0", "MATCH", "NOVALUES");
        Object page = masking.apply(guard.resolve("HSCAN", args), args,
                List.of(b("0"), List.of(b("NOVALUES"), b("{\"phone\":\"13812345678\"}"))));
        assertEquals("{\"phone\":\"138****5678\"}", ((List<?>) ((List<?>) page).get(1)).get(1));
        // key 恰好叫 withvalues：不带 WITHVALUES 选项时回复只有字段名，不当成字段、值交替
        List<String> rf = List.of("withvalues", "3");
        Object fields = List.of(b("phone"), b("13812345678"), b("name"));
        assertSame(fields, masking.apply(guard.resolve("HRANDFIELD", rf), rf, fields));
    }

    @Test
    void slowlogArgumentsMasked() {
        Object entry = List.of(1L, 2L, 3L, List.of(b("HSET"), b("u"), b("phone"), b("13812345678")), b("1.2.3.4:5"), b(""));
        List<?> out = (List<?>) masking.apply(spec("SLOWLOG GET"), List.of("GET", "10"), List.of(entry));
        List<?> argv = (List<?>) ((List<?>) out.getFirst()).get(3);
        assertEquals(List.of("HSET", "u", "******", "******"),
                argv.stream().map(o -> o instanceof byte[] x ? new String(x, StandardCharsets.UTF_8) : o).toList());
    }

    @Test
    void hashFieldsMaskedByFieldName() {
        Object r = masking.apply(spec("HGETALL"), List.of("k"),
                List.of(b("phone"), b("13812345678"), b("name"), b("n"), b("profile"), b("{\"email\":\"a@b.com\"}")));
        assertEquals(List.of(b("phone").length, "138****5678", b("name").length, b("n").length, b("profile").length,
                "{\"email\":\"***@b.com\"}"), ((List<?>) r).stream()
                .map(o -> o instanceof byte[] x ? (Object) x.length : o).toList());
        assertEquals("******", masking.apply(spec("HGET"), List.of("k", "user_token"), b("abc")));
        List<?> m = (List<?>) masking.apply(spec("HMGET"), List.of("k", "email", "x"), java.util.Arrays.asList(b("a@b.com"),
                null));
        assertEquals("***@b.com", m.get(0));
        // HSCAN 的 NOVALUES 时只有字段名，不处理
        RedisGuard guard = new RedisGuard();
        Object names = List.of(b("0"), List.of(b("phone"), b("email")));
        List<String> novalues = List.of("k", "0", "NOVALUES");
        assertSame(names, masking.apply(guard.resolve("HSCAN", novalues), novalues, names));
        List<String> scan = List.of("k", "0");
        Object page = masking.apply(guard.resolve("HSCAN", scan), scan, List.of(b("0"), List.of(b("phone"), b("13812345678"))));
        assertEquals("138****5678", ((List<?>) ((List<?>) page).get(1)).get(1));
    }

    @Test
    void streamEntriesMaskedByFieldName() {
        Object r = masking.apply(spec("XRANGE"), List.of("k", "-", "+"),
                List.of(List.of(b("1-0"), List.of(b("mobile"), b("13900001111")))));
        assertEquals("139****1111", ((List<?>) ((List<?>) ((List<?>) r).get(0)).get(1)).get(1));
    }

    @Test
    void valueCommandsMaskJsonMembersOnly() {
        Object r = masking.apply(spec("LRANGE"), List.of("k", "0", "-1"),
                List.of(b("{\"phone\":\"13812345678\"}"), b("13812345678")));
        assertEquals("{\"phone\":\"138****5678\"}", ((List<?>) r).get(0));
        // 没有名字的普通字符串不处理
        assertTrue(((List<?>) r).get(1) instanceof byte[]);
        // key、字段名这类回复不处理
        Object keys = List.of(b("0"), List.of(b("{\"phone\":\"13812345678\"}")));
        assertSame(keys, masking.apply(spec("SCAN"), List.of("0"), keys));
    }

    @Test
    void disabledMaskingLeavesEverythingAsIs() {
        RedisMasking off = new RedisMasking(policy(false));
        assertFalse(off.enabled());
        String json = "{\"phone\":\"13812345678\"}";
        assertSame(json, off.json(json));
        Object reply = List.of(b("phone"), b("13812345678"));
        assertSame(reply, off.apply(spec("HGETALL"), List.of("k"), reply));
    }
}
