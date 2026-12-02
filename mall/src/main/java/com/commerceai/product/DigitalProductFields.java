package com.commerceai.product;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

public final class DigitalProductFields {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Set<String> RESERVED = Set.of("app_id", "app_key", "sign", "shared_code", "sharedcode",
            "code", "contact", "num", "device", "request_no", "race", "sku", "card_id", "password", "coupon",
            "reservation_confirm", "from", "pay_id");

    private DigitalProductFields() {}

    public static Map<String, String> sku(String raw) {
        if (raw == null || raw.isBlank()) return Map.of();
        var root = JSON.readTree(raw);
        if (!root.isObject() || root.size() > 12) throw invalid("上游规格须为 JSON 对象");
        var result = new LinkedHashMap<String, String>();
        root.properties().forEach(entry -> {
            var name = entry.getKey();
            if (name.isBlank() || name.length() > 80 || name.contains("[") || name.contains("]")
                    || !entry.getValue().isString() || entry.getValue().asString().isBlank()
                    || entry.getValue().asString().length() > 120) throw invalid("上游规格名或选项无效");
            result.put(name, entry.getValue().asString());
        });
        return result;
    }

    public static List<BuyerField> fields(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        var root = JSON.readTree(raw);
        if (!root.isArray() || root.size() > 12) throw invalid("买家表单须为最多 12 项的 JSON 数组");
        var fields = new ArrayList<BuyerField>();
        var names = new HashSet<String>();
        for (var item : root) {
            if (!item.isObject()) throw invalid("买家表单字段无效");
            String name = item.path("name").asString("");
            String label = item.path("label").asString("");
            String placeholder = item.path("placeholder").asString("");
            boolean required = item.path("required").asBoolean(false);
            if (!name.matches("[A-Za-z][A-Za-z0-9_]{0,39}") || RESERVED.contains(name.toLowerCase(java.util.Locale.ROOT))
                    || !names.add(name) || label.isBlank() || label.length() > 60 || placeholder.length() > 100) {
                throw invalid("买家表单字段名称或标签无效");
            }
            fields.add(new BuyerField(name, label, required, placeholder));
        }
        return List.copyOf(fields);
    }

    public static String normalizedSku(String input) {
        try {
            var data = sku(input);
            return data.isEmpty() ? null : JSON.writeValueAsString(data);
        } catch (tools.jackson.core.JacksonException error) {
            throw invalid("上游规格 JSON 格式无效");
        }
    }

    public static String normalizedFields(String input) {
        try {
            var data = fields(input);
            return data.isEmpty() ? null : JSON.writeValueAsString(data);
        } catch (tools.jackson.core.JacksonException error) {
            throw invalid("买家表单 JSON 格式无效");
        }
    }

    private static ResponseStatusException invalid(String reason) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, reason);
    }

    public record BuyerField(String name, String label, boolean required, String placeholder) {}
}
