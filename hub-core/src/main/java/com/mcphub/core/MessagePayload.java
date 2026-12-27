package com.mcphub.core;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 不加载外部反序列化器。先处理完整内容中的敏感字段，再做长度限制。 */
public final class MessagePayload {
    public static final int MAX_DECODE = 256 * 1024;
    private static final int MAX_ENCODED_LAYERS = 2;
    private static final Pattern LOG_LEVEL = Pattern.compile("\\[(TRACE|DEBUG|INFO|WARN|WARNING|ERROR|FATAL)](?=\\s|$)",
            Pattern.CASE_INSENSITIVE);
    private static final JsonMapper JSON = JsonMapper.builder(JsonFactory.builder().streamReadConstraints(
            StreamReadConstraints.builder().maxNestingDepth(20).maxTokenCount(20000).maxNameLength(256)
                    .maxNumberLength(128).build()).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                    DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build();

    private final GuardPolicy policy;
    private final ResultPage page;
    private final SensitiveText redactor;
    // 判断内嵌 JSON 是否真的有字段被修改，未命中规则时保留原文和数字格式。
    private int redactions;

    public MessagePayload(GuardPolicy policy, ResultPage page) {
        this.policy = policy;
        this.page = page;
        redactor = new SensitiveText(policy);
    }

    public Object decode(byte[] data) {
        if (data == null) {
            return null;
        }
        if (data.length > MAX_DECODE) {
            page.warn("超过 256 KiB 的键或消息仅返回长度");
            return ValueShaper.binary(data.length);
        }
        String raw;
        try {
            raw = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data)).toString();
        } catch (CharacterCodingException e) {
            return ValueShaper.binary(data.length);
        }
        if (raw.chars().anyMatch(c -> Character.isISOControl(c) && c != '\n' && c != '\r' && c != '\t')) {
            return ValueShaper.binary(data.length);
        }
        int start = firstContent(raw);
        // 仅已知日志级别走普通文本脱敏。不能在 JSON 解析失败后回显原文。
        if (raw.startsWith("[", start) && LOG_LEVEL.matcher(raw).region(start, raw.length()).lookingAt()) {
            return field(null, raw);
        }
        if (raw.startsWith("{", start) || raw.startsWith("[", start)) {
            try {
                Object safe = clean(null, JSON.readTree(raw.substring(start)), 0);
                String rendered = JSON.writeValueAsString(safe);
                return ValueShaper.exceeds(rendered, policy.maxValueChars()) ? truncate(rendered) : safe;
            } catch (JacksonException e) {
                return hideJson();
            }
        }
        return field(null, raw);
    }

    /** 让消息的标签和标识等附带文本与正文共用脱敏规则、字符上限和提示。 */
    public String field(String name, String value) {
        return value == null ? null : truncate(text(name, value, 0));
    }

    // 带 BOM 或不换行空格的 JSON 同样按字段脱敏。检测和解析使用同一段文本。
    private static int firstContent(String raw) {
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c != '\uFEFF' && !Character.isWhitespace(c) && !Character.isSpaceChar(c)) {
                return i;
            }
        }
        return raw.length();
    }

    private Object clean(String name, JsonNode node, int layer) {
        if (node.isNull()) {
            return null;
        }
        if (node.isContainer() && redactor.hideContainer(name)) {
            redactions++;
            page.warn("消息中的敏感内容已脱敏");
            return SensitiveText.HIDDEN;
        }
        if (node.isObject()) {
            var fields = new LinkedHashMap<String, Object>();
            node.properties().forEach(e -> fields.put(e.getKey(), clean(e.getKey(), e.getValue(), layer)));
            return fields;
        }
        if (node.isArray()) {
            var items = new ArrayList<>();
            node.forEach(v -> items.add(clean(name, v, layer)));
            return items;
        }
        String raw = node.asString();
        String safe = text(name, raw, layer);
        if (node.isString() || node.isFloatingPointNumber() || !raw.equals(safe)) {
            return safe;
        }
        return node.isIntegralNumber() ? ValueShaper.shape(node.bigIntegerValue(), policy.maxValueChars()) : node;
    }

    private String text(String name, String value, int layer) {
        String safe = redactor.clean(name, value);
        if (!safe.equals(value)) {
            redactions++;
            page.warn("消息中的敏感内容已脱敏");
            return safe;
        }
        // 有些生产者会把业务对象再次序列化成字符串。只处理可能包含属性的 JSON。
        int start = firstContent(value);
        if (!mayContainObject(value, start)) {
            return value;
        }
        if (layer >= MAX_ENCODED_LAYERS) {
            return hideJson();
        }
        try {
            int before = redactions;
            Object nested = clean(null, JSON.readTree(value.substring(start)), layer + 1);
            return redactions == before ? value : JSON.writeValueAsString(nested);
        } catch (JacksonException e) {
            return hideJson();
        }
    }

    private static boolean mayContainObject(String value, int start) {
        if (start == value.length() || "{[\"".indexOf(value.charAt(start)) < 0) {
            return false;
        }
        // [INFO] 等开头的普通文本也可能带引号和冒号。JSON 属性还需要对象起始符，或其 Unicode 转义。
        return value.contains("\\u") || (value.contains("{") && value.contains("\"") && value.contains(":"));
    }

    private String hideJson() {
        redactions++;
        page.warn("无法安全解析的 JSON 消息已隐藏");
        return SensitiveText.HIDDEN;
    }

    private String truncate(String text) {
        if (ValueShaper.exceeds(text, policy.maxValueChars())) {
            page.truncate();
        }
        return ValueShaper.truncate(text, policy.maxValueChars());
    }
}
