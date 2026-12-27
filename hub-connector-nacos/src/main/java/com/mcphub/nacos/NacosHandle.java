package com.mcphub.nacos;

import com.mcphub.core.ConnectorHandle;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.GuardRejectedException;
import com.mcphub.core.ToolResult;
import com.mcphub.core.ToolUserException;
import com.mcphub.core.ValueShaper;
import com.mcphub.nacos.NacosApi.ConfigContent;
import com.mcphub.nacos.NacosApi.ConfigItem;
import com.mcphub.nacos.NacosApi.InstanceItem;
import com.mcphub.nacos.NacosApi.PageResult;
import com.mcphub.nacos.NacosApi.ServiceItem;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import tools.jackson.databind.json.JsonMapper;

/**
 * Nacos 连接句柄：校验分组范围和分页参数，配置内容和实例元数据先脱敏再按返回上限截断。
 */
public final class NacosHandle implements ConnectorHandle {

    // Nacos 的默认分组
    static final String DEFAULT_GROUP = "DEFAULT_GROUP";

    // 列表默认每页条数和上限
    static final int DEFAULT_SIZE = 50;
    static final int MAX_SIZE = 100;

    // Nacos 用它连接分组和服务名（group@@service），2.x 会从服务名里按它取分组
    static final String GROUP_SEPARATOR = "@@";

    // Nacos 3.x 的内部分组，里面是服务端自用的配置；数据源没有明确写进允许访问的分组时一律不能访问
    static final String INTERNAL_GROUP = "nacos_internal";

    // 护栏规则：配置的 dataId 不在调用方能查的前缀里
    static final String CONFIG_DENIED = "CONFIG_DENIED";

    // 计算返回大小时给外层结构预留的字节数
    private static final int ENVELOPE_BYTES = 256;

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final NacosApi api;
    // 关闭时释放 HTTP 客户端
    private final Runnable closer;
    private final GuardPolicy policy;
    // 允许访问的分组，空表示不限；区分大小写
    private final List<String> allowedGroups;
    private final SecretRedactor redactor;
    private final AtomicBoolean closed = new AtomicBoolean();

    /**
     * 创建句柄。
     *
     * @param api           对应服务端版本的查询接口
     * @param closer        关闭时调用
     * @param policy        护栏策略，取超时和返回上限
     * @param allowedGroups 允许访问的分组，空表示不限
     * @param redactor      数据源的脱敏器
     */
    NacosHandle(NacosApi api, Runnable closer, GuardPolicy policy, List<String> allowedGroups,
                SecretRedactor redactor) {
        this.api = api;
        this.closer = closer;
        this.policy = policy;
        this.allowedGroups = allowedGroups == null ? List.of() : List.copyOf(allowedGroups);
        this.redactor = redactor;
    }

    @Override
    public void ping() {
        try {
            // 实际查一页配置，地址、账号和权限都在这里验证
            api.listConfigs(null, null, 1, 1);
        } catch (ToolUserException e) {
            // 探活失败不当作用户错误
            throw new IllegalStateException("Nacos 探活失败：" + e.getMessage(), e);
        }
    }

    /**
     * 分页列出配置，不含配置内容。
     *
     * @param dataId dataId 模糊条件，可为 null
     * @param group  分组，可为 null
     * @param page   页码，null 为 1
     * @param size   每页条数，null 为 50，超过 100 按 100
     * @return {items: [{dataId, group, type, updateTime?}], total, page, size}
     */
    public ToolResult listConfigs(String dataId, String group, Integer page, Integer size) {
        return listConfigs(dataId, group, page, size, List.of());
    }

    /**
     * 分页列出配置，不含配置内容；只返回 dataId 以调用方可查的前缀开头的配置。
     *
     * @param dataId         dataId 模糊条件，可为 null
     * @param group          分组，可为 null
     * @param page           页码，null 为 1
     * @param size           每页条数，null 为 50，超过 100 按 100
     * @param readPrefixes   调用方可查的 dataId 前缀，区分大小写；为空表示不限
     * @return {items: [{dataId, group, type, updateTime?}], total, page, size}
     */
    public ToolResult listConfigs(String dataId, String group, Integer page, Integer size,
                                  Collection<String> readPrefixes) {
        String g = group(group, true);
        int p = page(page);
        List<String> warnings = new ArrayList<>();
        int s = size(size, warnings);
        String like = dataId == null || dataId.isBlank() ? null : dataId.strip();
        boolean scoped = readPrefixes != null && !readPrefixes.isEmpty();
        if (scoped) {
            like = scopedPattern(like, readPrefixes);
            // 2.x 的 LIKE 把 _ 当通配符，会带出范围外的行，靠总数和每页条数就能逐字推出它们的名字，只能拒绝
            if (like.indexOf('_') >= 0 && !api.likeUnderscoreLiteral()) {
                throw new GuardRejectedException(CONFIG_DENIED, "Nacos 2.x 模糊查询时 _ 会匹配任意字符，dataId 条件含 _ 时"
                        + "无法只列出你能查的配置；请用 nacos_get_config 按完整 dataId 读取，或者条件里不要带 _");
            }
        }
        PageResult<ConfigItem> r = api.listConfigs(like, g, p, s);
        List<Map<String, Object>> items = new ArrayList<>();
        int dropped = 0;
        for (ConfigItem c : r.items()) {
            if (!visible(c.group(), g) || !inPrefixes(c.dataId(), readPrefixes)) {
                dropped++;
                continue;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("dataId", shape(c.dataId()));
            m.put("group", shape(c.group()));
            m.put("type", shape(c.type()));
            // 服务端不返回修改时间时不输出该字段
            if (c.updateTime() != null) {
                m.put("updateTime", c.updateTime());
            }
            items.add(m);
        }
        // 有前缀限制时，Nacos 只按前缀开头的条件查，返回的都在范围内；前缀里的 _、% 在 Nacos 的 LIKE 里是通配符，
        // 偶尔会带出范围外的行，这时不返回总数和过滤条数，免得从数字里推出范围外的配置
        if (scoped && dropped > 0) {
            warnings.add("你能查的配置有限制，已过滤不属于所查分组或不在可查前缀里的结果，本页不返回 total");
            return page(items, null, p, s, warnings);
        }
        return pageWithDrops(items, r.total(), dropped, p, s, warnings);
    }

    /**
     * 有 dataId 前缀限制时发给 Nacos 的模糊条件：必须以某个可查前缀开头（不能以 * 开头），没写 * 时在末尾补 *，
     * 按前缀匹配而不是包含匹配，Nacos 返回的行就都在范围内，不能靠每页的条数推出范围外的配置。
     * 没给条件时：只有一个前缀就用它，有多个前缀要调用方指定。
     *
     * @param like     调用方给的条件，可为 null
     * @param prefixes 可查的 dataId 前缀
     * @return 发给 Nacos 的条件
     */
    private static String scopedPattern(String like, Collection<String> prefixes) {
        if (like == null) {
            if (prefixes.size() > 1) {
                throw new ToolUserException("你能查的配置有限制，请用 dataId 参数指定以可查前缀开头的条件，可查前缀："
                        + String.join("、", prefixes.stream().sorted().toList()));
            }
            like = prefixes.iterator().next();
        }
        String start = like;
        if (prefixes.stream().noneMatch(start::startsWith)) {
            throw new GuardRejectedException(CONFIG_DENIED, "你能查的配置有限制，dataId 条件要以可查前缀开头（区分大小写，"
                    + "不能以 * 开头），可查前缀见 list_datasources 返回的 permission.readDataIdPrefixes");
        }
        return like.contains("*") ? like : like + "*";
    }

    /**
     * 读取一个配置，内容先脱敏，再按返回上限截断。
     *
     * @param dataId dataId
     * @param group  分组，null 为 DEFAULT_GROUP
     * @return {dataId, group, type, content, redactedCount, truncated}
     */
    public ToolResult getConfig(String dataId, String group) {
        return getConfig(dataId, group, List.of());
    }

    /**
     * 读取一个配置；dataId 要以调用方可查的某个前缀开头，在查询 Nacos 之前检查，范围外的配置连存不存在也看不出来。
     *
     * @param dataId       dataId
     * @param group        分组，null 为 DEFAULT_GROUP
     * @param readPrefixes 调用方可查的 dataId 前缀，区分大小写；为空表示不限
     * @return {dataId, group, type, content, redactedCount, truncated}
     */
    public ToolResult getConfig(String dataId, String group, Collection<String> readPrefixes) {
        String id = require(dataId, "dataId");
        if (!inPrefixes(id, readPrefixes)) {
            String shown = id.length() > 64 ? id.substring(0, 64) + "…" : id;
            throw new GuardRejectedException(CONFIG_DENIED, "配置 " + shown + " 不在你能查的 dataId 前缀里；"
                    + "能查哪些前缀见 list_datasources 返回的 permission.readDataIdPrefixes");
        }
        String g = group(group, false);
        ConfigContent raw = api.getConfig(id, g)
                .orElseThrow(() -> new ToolUserException("配置 " + id + "（分组 " + g + "）不存在"));
        List<String> warnings = new ArrayList<>();
        boolean truncated = raw.truncated();
        if (truncated) {
            warnings.add("配置内容超过 " + NacosHttp.CONFIG_LIMIT / 1024 / 1024 + " MB，只读取了前 "
                    + NacosHttp.CONFIG_LIMIT / 1024 / 1024 + " MB");
        }
        String text = raw.content() == null ? "" : raw.content();
        if (truncated && !text.isEmpty() && !text.endsWith("\n")) {
            // 截断处的最后一行不完整（如 URL 凭据缺了 @ 之后的部分），脱敏规则认不出来，整行丢掉；
            // 截断点正好在换行处时最后一行是完整的，不丢也不提示
            int lastNewline = text.lastIndexOf('\n');
            text = text.substring(0, lastNewline + 1);
            warnings.add("截断处不完整的最后一行已丢弃");
        }
        // 先脱敏（只处理已读到的完整行），再按返回上限截断
        Redacted red = redactor.redact(text, raw.type());
        String content = red.content() == null ? "" : red.content();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("dataId", id);
        out.put("group", g);
        out.put("type", raw.type());
        out.put("content", "");
        out.put("redactedCount", red.count());
        out.put("truncated", true);
        long budget = policy.maxResultBytes() - (long) JSON.writeValueAsBytes(out).length;
        int keep = prefixWithin(content, budget);
        if (keep < content.length()) {
            content = content.substring(0, keep);
            truncated = true;
            warnings.add("配置内容超过返回上限 " + policy.maxResultBytes() / 1024 + " KB，已截断");
        }
        out.put("content", content);
        out.put("truncated", truncated);
        return new ToolResult(out, null, warnings);
    }

    /**
     * 分页列出一个分组下的服务。
     *
     * @param group 分组，null 为 DEFAULT_GROUP
     * @param page  页码
     * @param size  每页条数
     * @return {items: [{name, group}], total, page, size}
     */
    public ToolResult listServices(String group, Integer page, Integer size) {
        String g = group(group, false);
        int p = page(page);
        List<String> warnings = new ArrayList<>();
        int s = size(size, warnings);
        PageResult<ServiceItem> r = api.listServices(g, p, s);
        List<Map<String, Object>> items = new ArrayList<>();
        int dropped = 0;
        for (ServiceItem svc : r.items()) {
            if (!visible(svc.group(), g)) {
                dropped++;
                continue;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", shape(svc.name()));
            m.put("group", shape(svc.group()));
            items.add(m);
        }
        return pageWithDrops(items, r.total(), dropped, p, s, warnings);
    }

    /**
     * 列出服务的全部实例，元数据按键名脱敏。
     *
     * @param service 服务名
     * @param group   分组，null 为 DEFAULT_GROUP
     * @return {items: [{ip, port, weight, healthy, enabled, ephemeral, cluster, metadata}]}
     */
    public ToolResult listInstances(String service, String group) {
        String svc = require(service, "service");
        rejectSeparator(svc, "service");
        String g = group(group, false);
        List<Map<String, Object>> items = new ArrayList<>();
        for (InstanceItem i : api.listInstances(svc, g)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ip", shape(i.ip()));
            m.put("port", i.port());
            m.put("weight", i.weight());
            m.put("healthy", i.healthy());
            m.put("enabled", i.enabled());
            m.put("ephemeral", i.ephemeral());
            m.put("cluster", shape(i.cluster()));
            m.put("metadata", metadata(i.metadata()));
            items.add(m);
        }
        List<String> warnings = new ArrayList<>();
        List<Map<String, Object>> fitted = fit(items, warnings);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", fitted);
        return new ToolResult(out, fitted.size(), warnings);
    }

    @Override
    public void close() {
        // 可重复调用，只关一次
        if (closed.compareAndSet(false, true)) {
            closer.run();
        }
    }

    // ---------- 分组与参数 ----------

    /**
     * 解析并校验分组：去掉首尾空白后按区分大小写比较；未传分组时按 DEFAULT_GROUP 处理。
     *
     * @param raw      调用方传入的分组
     * @param allowAll 未传分组且数据源不限分组时是否表示全部分组
     * @return 分组；null 表示全部分组
     * @throws GuardRejectedException 分组不在允许范围内，规则为 GROUP_DENIED
     */
    private String group(String raw, boolean allowAll) {
        String g = raw == null ? "" : raw.strip();
        rejectSeparator(g, "group");
        if (g.isEmpty()) {
            if (allowAll && allowedGroups.isEmpty()) {
                return null;
            }
            g = DEFAULT_GROUP;
        }
        // 内部分组要数据源明确写进允许访问的分组才能访问
        if (allowedGroups.isEmpty() && INTERNAL_GROUP.equals(g)) {
            throw new GuardRejectedException("GROUP_DENIED", "分组 " + INTERNAL_GROUP
                    + " 是 Nacos 的内部分组，数据源没有把它写进允许访问的分组，不能访问");
        }
        if (!allowedGroups.isEmpty() && !allowedGroups.contains(g)) {
            String shown = g.length() > 64 ? g.substring(0, 64) + "…" : g;
            throw new GuardRejectedException("GROUP_DENIED", "分组 " + shown + " 不在该数据源允许访问的分组内（"
                    + String.join("、", allowedGroups) + "），请用 group 参数指定允许的分组");
        }
        return g;
    }

    /**
     * 服务名和分组不能含 @@：Nacos 2.x 会按「分组@@服务名」解析，借此能查到别的分组。
     * 这是参数本身不合法（Nacos 也不允许服务名、分组含 @@），与数据源是否限定分组无关，所以按参数错误处理。
     *
     * @param value 参数值
     * @param name  参数名
     * @throws ToolUserException 参数含 @@
     */
    private static void rejectSeparator(String value, String name) {
        if (value.contains(GROUP_SEPARATOR)) {
            throw new ToolUserException("参数 " + name + " 不能包含 @@（Nacos 用它分隔分组和服务名），分组请用 group 参数指定");
        }
    }

    // 服务端返回的条目是否可以给调用方：分组必须等于所查分组，且在允许范围内；不限分组时也不含内部分组
    private boolean visible(String itemGroup, String requested) {
        if (requested != null && !requested.equals(itemGroup)) {
            return false;
        }
        return allowedGroups.isEmpty() ? !INTERNAL_GROUP.equals(itemGroup) : allowedGroups.contains(itemGroup);
    }

    // dataId 是否以可查的某个前缀开头；没有前缀限制时都可以
    private static boolean inPrefixes(String dataId, Collection<String> prefixes) {
        if (prefixes == null || prefixes.isEmpty()) {
            return true;
        }
        return dataId != null && prefixes.stream().anyMatch(dataId::startsWith);
    }

    // 服务端的模糊匹配可能带出相近分组，过滤掉时提示总数可能不准
    // 数据源限定了分组时，过滤掉的行可能属于范围外的分组（2.x 的模糊查询把分组也按 LIKE 匹配，如 DEFAULT_GROUP 带出
    // DEFAULT-GROUP）：这时不返回服务端总数和过滤条数，免得从数字里看出范围外分组有没有配置、有几条
    private ToolResult pageWithDrops(List<Map<String, Object>> items, long total, int dropped, int page, int size,
                                     List<String> warnings) {
        if (dropped > 0 && !allowedGroups.isEmpty()) {
            warnings.add("已过滤不属于所查分组或不在允许范围内的结果，本页不返回 total");
            return page(items, null, page, size, warnings);
        }
        dropNotice(dropped, warnings);
        return page(items, total, page, size, warnings);
    }

    private static void dropNotice(int dropped, List<String> warnings) {
        if (dropped > 0) {
            warnings.add("已过滤 " + dropped + " 条不属于所查分组或不在允许范围内的结果，total 可能偏大");
        }
    }

    private static int page(Integer page) {
        if (page == null) {
            return 1;
        }
        if (page < 1) {
            throw new ToolUserException("page 必须大于等于 1");
        }
        return page;
    }

    private static int size(Integer size, List<String> warnings) {
        if (size == null) {
            return DEFAULT_SIZE;
        }
        if (size < 1) {
            throw new ToolUserException("size 必须大于等于 1");
        }
        if (size > MAX_SIZE) {
            warnings.add("size 最大 " + MAX_SIZE + "，已按 " + MAX_SIZE + " 查询");
            return MAX_SIZE;
        }
        return size;
    }

    private static String require(String v, String name) {
        if (v == null || v.isBlank()) {
            throw new ToolUserException("缺少参数 " + name);
        }
        return v.strip();
    }

    // ---------- 返回整理 ----------

    // 元数据逐项按键名脱敏；值里有任何需要替换的内容时整项替换
    private Map<String, String> metadata(Map<String, String> md) {
        Map<String, String> out = new LinkedHashMap<>();
        if (md == null) {
            return out;
        }
        for (Map.Entry<String, String> e : md.entrySet()) {
            String v = e.getValue();
            if (v == null) {
                out.put(e.getKey(), null);
                continue;
            }
            // 拼成一行 properties 交给脱敏器，键名按 properties 规则转义
            Redacted r = redactor.redact(escapeKey(e.getKey()) + "=" + v, "properties");
            out.put(e.getKey(), r.count() > 0 ? SecretRedactor.MASK : shape(v));
        }
        return out;
    }

    // properties 键名里的分隔符、注释符和换行要转义，否则键名会被拆开
    private static String escapeKey(String key) {
        StringBuilder sb = new StringBuilder(key.length() + 8);
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            switch (c) {
                case '\\', '=', ':', ' ', '\t', '\f', '#', '!' -> sb.append('\\').append(c);
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                default -> sb.append(c);
            }
        }
        return sb.toString();
    }

    private String shape(String s) {
        return (String) ValueShaper.shape(s, policy.maxValueChars());
    }

    // 一页结果，条目按返回上限截断
    // total 为 null 时按 null 输出（有前缀限制时不返回）
    private ToolResult page(List<Map<String, Object>> items, Long total, int page, int size, List<String> warnings) {
        List<Map<String, Object>> fitted = fit(items, warnings);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", fitted);
        out.put("total", total);
        out.put("page", page);
        out.put("size", size);
        return new ToolResult(out, fitted.size(), warnings);
    }

    // 按序累计每项的 JSON 字节数，超过返回上限时丢弃后面的条目
    private List<Map<String, Object>> fit(List<Map<String, Object>> items, List<String> warnings) {
        long budget = (long) policy.maxResultBytes() - ENVELOPE_BYTES;
        long used = 0;
        List<Map<String, Object>> out = new ArrayList<>(items.size());
        for (Map<String, Object> item : items) {
            used += JSON.writeValueAsBytes(item).length + 1;
            if (used > budget) {
                warnings.add("结果超过返回上限 " + policy.maxResultBytes() / 1024 + " KB，只返回了前 " + out.size()
                        + " 项，请减小 size 或缩小查询范围");
                break;
            }
            out.add(item);
        }
        return out;
    }

    /**
     * 字符串写成 JSON 后不超过 budget 字节的最长前缀长度，不拆开代理对。
     *
     * @param s      字符串
     * @param budget 字节预算
     * @return 前缀的 char 数
     */
    static int prefixWithin(String s, long budget) {
        long used = 0;
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            int width;
            int step = 1;
            if (c == '"' || c == '\\') {
                width = 2;
            } else if (c < 0x20) {
                // \n、\t 等两字节转义，其余控制字符写成 \\uXXXX
                width = c == '\n' || c == '\r' || c == '\t' || c == '\b' || c == '\f' ? 2 : 6;
            } else if (c < 0x80) {
                width = 1;
            } else if (c < 0x800) {
                width = 2;
            } else if (Character.isHighSurrogate(c) && i + 1 < s.length() && Character.isLowSurrogate(s.charAt(i + 1))) {
                width = 4;
                step = 2;
            } else {
                // 孤立代理按转义写法估算
                width = Character.isSurrogate(c) ? 6 : 3;
            }
            if (used + width > budget) {
                break;
            }
            used += width;
            i += step;
        }
        return i;
    }
}
