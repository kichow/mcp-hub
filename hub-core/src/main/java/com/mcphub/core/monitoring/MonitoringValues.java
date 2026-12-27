package com.mcphub.core.monitoring;

import com.mcphub.core.ResultPage;
import com.mcphub.core.SensitiveText;
import com.mcphub.core.ValueShaper;
import java.util.LinkedHashMap;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/** 日志、指标及其标签共用同一套文本处理。先完整脱敏，再按字符截断并记录本页提示。 */
public record MonitoringValues(ResultPage page, int maxValueChars, SensitiveText redactor) {
    public Map<String, String> labels(JsonNode node) {
        if (!node.isObject()) {
            throw new IllegalStateException("监控服务返回的标签格式异常");
        }
        var labels = new LinkedHashMap<String, String>();
        node.properties().forEach(entry -> labels.put(entry.getKey(), text(entry.getKey(), entry.getValue())));
        return labels;
    }

    public String text(String name, JsonNode node) {
        if (!node.isString()) {
            throw new IllegalStateException("监控服务返回的文本格式异常");
        }
        String raw = node.asString();
        String safe = redactor.clean(name, raw);
        if (!safe.equals(raw)) {
            page.warn("敏感标签或文本已脱敏");
        }
        if (ValueShaper.exceeds(safe, maxValueChars)) {
            page.truncate();
        }
        return ValueShaper.truncate(safe, maxValueChars);
    }
}
