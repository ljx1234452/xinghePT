package com.commerceai.upstream;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.time.Duration;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Component
public class AiviphaoClient {
    private static final String COMMODITY = "/shared/commodity/";
    private static final String TRADE_PATH = COMMODITY + "trade";
    private static final int MAX_ERROR_LENGTH = 400;
    private static final Set<String> REJECTIONS = Set.of("余额不足", "库存不足", "商品已下架", "账户余额不足");
    private static final Set<String> EMPTY_INVENTORY = Set.of("库存不足", "商品已下架");
    private final UpstreamProperties config;
    private final JsonMapper json;
    private final HttpClient http;

    public AiviphaoClient(UpstreamProperties config, JsonMapper json) {
        this.config = config;
        this.json = json;
        this.http = HttpClient.newBuilder().connectTimeout(config.timeout).build();
    }

    public boolean availableFor(String shop) {
        return config.enabled && !config.appId.isBlank() && !config.appKey.isBlank() && !config.shopId.isBlank()
                && config.shopId.equals(shop);
    }

    public String shopId() { return config.shopId; }
    public String account() { return config.appId; }
    public long timeoutSeconds() { return config.timeout.toSeconds(); }

    public Balance connect() {
        var data = post("/shared/authentication/connect", Map.of());
        Long balance = cents(data, "balance");
        if (balance == null) throw new Failure("上游余额响应不完整", false);
        return new Balance(data.path("shopName").asString(""), balance);
    }

    public JsonNode listItems() { return post(COMMODITY + "items", Map.of()); }
    public JsonNode getItem(String code) { return post(COMMODITY + "item", Map.of("code", code)); }

    public JsonNode inventory(String code, String race, Map<String, String> sku) {
        return post(COMMODITY + "inventory", selection("sharedCode", code, race, sku));
    }

    public JsonNode inventoryForOrder(String code, String race, Map<String, String> sku, Duration timeout) {
        return post(COMMODITY + "inventory", selection("sharedCode", code, race, sku), timeout);
    }

    public JsonNode valuation(String code, int quantity, String race, Map<String, String> sku) {
        var fields = selection("code", code, race, sku);
        fields.put("num", quantity);
        return post(COMMODITY + "valuation", fields);
    }

    private static Map<String, Object> selection(String codeField, String code, String race, Map<String, String> sku) {
        var fields = new LinkedHashMap<String, Object>();
        fields.put(codeField, java.util.Objects.requireNonNull(code, "Upstream product code is required"));
        fields.put("race", race);
        fields.put("sku", sku);
        return fields;
    }

    public Trade trade(TradeRequest order) {
        if (!order.requestNo().matches("[0-9]{18}")) throw new IllegalArgumentException("Invalid upstream request number");
        var fields = new LinkedHashMap<String, Object>();
        fields.putAll(order.buyerInputs());
        fields.put("shared_code", order.code());
        fields.put("num", order.quantity());
        fields.put("device", 0);
        fields.put("contact", order.contact());
        fields.put("request_no", order.requestNo());
        fields.put("race", order.race());
        fields.put("sku", order.sku());
        var data = post(TRADE_PATH, fields);
        String tradeNo = text(data, "tradeNo");
        if (tradeNo == null || tradeNo.length() > 64) throw new Failure("上游下单响应缺少有效订单号", false);
        return new Trade(tradeNo, cents(data, "amount"), text(data, "secret"), text(data, "leave_message"));
    }

    public Lookup queryByRequest(String requestNo) {
        var data = post(COMMODITY + "queryByRequest", Map.of("request_no", requestNo));
        if (!data.path("found").isBoolean()) throw new Failure("上游核对响应缺少查询结果", false);
        return lookup(data, data.path("found").asBoolean(), "trade_no");
    }

    public Lookup queryByTradeNo(String tradeNo) {
        return lookup(post(COMMODITY + "query", Map.of("tradeNo", tradeNo)), true, "tradeNo");
    }

    private Lookup lookup(JsonNode data, boolean found, String tradeKey) {
        return new Lookup(found, text(data, tradeKey), data.path("status").asInt(-1),
                data.path("delivery_status").asInt(-1), text(data, "secret"), text(data, "leave_message"), cents(data, "amount"));
    }

    private JsonNode post(String path, Map<String, ?> fields) {
        return post(path, fields, config.timeout);
    }

    private JsonNode post(String path, Map<String, ?> fields, Duration timeout) {
        if (!availableFor(config.shopId)) throw new Failure("上游账号尚未配置", true);
        String form = AiviphaoSigner.form(fields, config.appId, config.appKey);
        var request = HttpRequest.newBuilder(config.baseUrl.resolve(path)).timeout(timeout)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Accept", "application/json").POST(HttpRequest.BodyPublishers.ofString(form)).build();
        try {
            var response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) throw new Failure("上游连接返回 HTTP " + response.statusCode(), false);
            var envelope = json.readTree(response.body());
            if (envelope.path("code").asInt(-1) != 200) {
                String message = envelope.path("msg").asString("").strip();
                if (TRADE_PATH.equals(path)) {
                    boolean rejected = REJECTIONS.contains(message);
                    throw new Failure(rejected ? message : "上游未确认请求成功，请核对该订单", rejected);
                }
                boolean emptyInventory = path.endsWith("/inventory") && EMPTY_INVENTORY.contains(message);
                throw new Failure(diagnostic(message), emptyInventory, emptyInventory);
            }
            return envelope.path("data");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new Failure("上游连接中断", false);
        } catch (IOException | JacksonException error) {
            throw new Failure("上游连接超时或响应无效", false);
        }
    }

    private String diagnostic(String message) {
        String cleaned = message.replace(config.appKey, "[已隐去]").replaceAll("\\p{Cntrl}", " ").strip();
        if (cleaned.isEmpty()) return "上游接口返回错误";
        int length = Math.min(MAX_ERROR_LENGTH, cleaned.codePointCount(0, cleaned.length()));
        return cleaned.substring(0, cleaned.offsetByCodePoints(0, length));
    }

    private static String text(JsonNode data, String key) {
        var value = data.path(key);
        if (value.isMissingNode() || value.isNull() || !value.isValueNode()) return null;
        String text = value.asString();
        return text.isBlank() ? null : text;
    }

    private static Long cents(JsonNode data, String key) {
        String value = text(data, key);
        if (value == null) return null;
        try {
            return new BigDecimal(value).movePointRight(2).setScale(0, RoundingMode.HALF_UP).longValueExact();
        } catch (ArithmeticException | NumberFormatException error) {
            throw new Failure("上游金额响应无效", false);
        }
    }

    public record Balance(String shopName, long balanceCents) {}
    public record TradeRequest(String requestNo, String code, int quantity, String contact, String race,
                               Map<String, String> sku, Map<String, String> buyerInputs) {}
    public record Trade(String tradeNo, Long costCents, String secret, String note) {}
    public record Lookup(boolean found, String tradeNo, int status, int deliveryStatus, String secret, String note, Long costCents) {
        public boolean refunded() { return status >= 2 && status <= 4 || deliveryStatus == 4; }
        public boolean delivered() { return status == 1 && deliveryStatus == 1; }
    }

    public static final class Failure extends RuntimeException {
        private final boolean rejected;
        private final boolean emptyInventory;

        Failure(String message, boolean rejected) {
            this(message, rejected, false);
        }

        Failure(String message, boolean rejected, boolean emptyInventory) {
            super(message);
            this.rejected = rejected;
            this.emptyInventory = emptyInventory;
        }

        public boolean rejected() { return rejected; }
        public boolean emptyInventory() { return emptyInventory; }
    }
}
