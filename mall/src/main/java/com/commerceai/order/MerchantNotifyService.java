package com.commerceai.order;

import java.io.IOException;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

@Service
class MerchantNotifyService {
    private final DigitalShopSettings settings;
    private final JsonMapper json;
    private final String baseUrl;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    MerchantNotifyService(DigitalShopSettings settings, JsonMapper json, @Value("${xinghe.public-base-url:}") String baseUrl) {
        this.settings = settings;
        this.json = json;
        this.baseUrl = baseUrl.replaceAll("/+$", "");
    }

    boolean send(String shop, String title, String text) {
        return deliver(shop, title, text, null, "blue") == Result.SENT;
    }

    Result deliver(String shop, String title, String text, String route, String color) {
        return deliver(shop, title, text, route, color, false);
    }

    Result deliver(String shop, String title, String text, String route, String color, boolean backup) {
        try {
            String webhook = backup ? settings.backupNotifyWebhook(shop) : settings.notifyWebhook(shop);
            if (webhook == null || webhook.isBlank()) return Result.UNCONFIGURED;
            var uri = DigitalShopSettings.webhookUri(webhook);
            String host = uri.getHost().toLowerCase(java.util.Locale.ROOT);
            boolean serverChan = "sctapi.ftqq.com".equals(host);
            String link = route == null || baseUrl.isBlank() ? null : baseUrl + "/live.html#" + route;
            String button = route != null && route.startsWith("digital/orders/")
                    ? ("blue".equals(color) ? "打开后台核款" : "打开订单") : "打开商家后台";
            String details = link == null ? text : text + "\n" + button + "：" + link;
            String content = title + "\n" + details;
            String body = serverChan ? "title=" + encode(title) + "&desp=" + encode(details)
                    : json.writeValueAsString("open.feishu.cn".equals(host)
                        ? feishuCard(title, text, link, button, color)
                        : Map.of("msgtype", "text", "text", Map.of("content", content)));
            var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(8))
                    .header("Content-Type", serverChan ? "application/x-www-form-urlencoded" : "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) return Result.FAILED;
            var result = json.readTree(response.body());
            boolean delivered = serverChan ? result.path("code").asInt(-1) == 0
                    : "open.feishu.cn".equals(host)
                        ? result.path("code").asInt(result.path("StatusCode").asInt(-1)) == 0
                        : result.path("errcode").asInt(-1) == 0;
            return delivered ? Result.SENT : Result.FAILED;
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException ignored) {
            // Do not log the URL, which may contain the webhook token.
        }
        return Result.FAILED;
    }

    static Map<String, Object> feishuCard(String title, String text, String link, String button, boolean alert) {
        return feishuCard(title, text, link, button, alert ? "red" : "blue");
    }

    private static Map<String, Object> feishuCard(String title, String text, String link, String button, String color) {
        List<Map<String, Object>> elements = new ArrayList<>();
        elements.add(Map.of("tag", "div", "text", plainText(text)));
        if (link != null && (link.startsWith("https://") || link.startsWith("http://"))) {
            elements.add(Map.of("tag", "button", "type", "primary", "text", plainText(button),
                    "behaviors", List.of(Map.of("type", "open_url", "default_url", link))));
        }
        return Map.of("msg_type", "interactive", "card", Map.of("schema", "2.0",
                "header", Map.of("title", plainText(title), "template", color),
                "body", Map.of("elements", elements)));
    }

    private static Map<String, String> plainText(String text) {
        return Map.of("tag", "plain_text", "content", text);
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    record OrderAlert(String shop, String number, String title, String text) {}
    record PaymentMarked(String shop, String number, String description) {}
    enum Result { SENT, UNCONFIGURED, FAILED }
}
