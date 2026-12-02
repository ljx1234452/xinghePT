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
import java.util.concurrent.Executor;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionalEventListener;
import tools.jackson.databind.json.JsonMapper;

@Service
class MerchantNotifyService {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(MerchantNotifyService.class);
    private final DigitalShopSettings settings;
    private final JsonMapper json;
    private final Executor executor;
    private final String baseUrl;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    MerchantNotifyService(DigitalShopSettings settings, JsonMapper json,
                          @Qualifier("applicationTaskExecutor") Executor executor,
                          @Value("${xinghe.public-base-url:}") String baseUrl) {
        this.settings = settings;
        this.json = json;
        this.executor = executor;
        this.baseUrl = baseUrl.replaceAll("/+$", "");
    }

    @TransactionalEventListener
    void paymentMarked(PaymentMarked event) {
        queue(event.shop(), "星河商城待核款", event.description() + "\n订单：" + event.number(),
                orderLink(event.number()), "打开后台核款", false);
    }

    @TransactionalEventListener
    void orderAlert(OrderAlert event) {
        queue(event.shop(), event.title(), event.text() + "\n订单：" + event.number(),
                orderLink(event.number()), "打开订单", true);
    }

    void paymentCodeAlert(String shop, String text) {
        queue(shop, "星河商城收款码检查失败", text, baseUrl + "/live.html#digital/settings", "打开收款设置", true);
    }

    private String orderLink(String number) {
        return baseUrl + "/live.html#digital/orders/" + number;
    }

    void sendAsync(String shop, String title, String text) {
        queue(shop, title, text, null, null, true);
    }

    private void queue(String shop, String title, String text, String link, String button, boolean alert) {
        try {
            executor.execute(() -> {
                if (!send(shop, title, text, link, button, alert)) LOG.warn("Digital order notification failed for shop {}", shop);
            });
        } catch (RuntimeException error) {
            LOG.warn("Could not queue digital order notification for shop {}", shop);
        }
    }

    boolean send(String shop, String title, String text) {
        return send(shop, title, text, null, null, false);
    }

    private boolean send(String shop, String title, String text, String link, String button, boolean alert) {
        try {
            String webhook = settings.get(shop).notifyWebhookUrl();
            if (webhook == null || webhook.isBlank()) return true;
            var uri = DigitalShopSettings.webhookUri(webhook);
            String host = uri.getHost().toLowerCase(java.util.Locale.ROOT);
            boolean serverChan = "sctapi.ftqq.com".equals(host);
            String details = link == null ? text : text + "\n" + button + "：" + link;
            String content = title + "\n" + details;
            String body = serverChan ? "title=" + encode(title) + "&desp=" + encode(details)
                    : json.writeValueAsString("open.feishu.cn".equals(host)
                        ? feishuCard(title, text, link, button, alert)
                        : Map.of("msgtype", "text", "text", Map.of("content", content)));
            var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(8))
                    .header("Content-Type", serverChan ? "application/x-www-form-urlencoded" : "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) return false;
            var result = json.readTree(response.body());
            return serverChan ? result.path("code").asInt(-1) == 0
                    : "open.feishu.cn".equals(host)
                        ? result.path("code").asInt(result.path("StatusCode").asInt(-1)) == 0
                        : result.path("errcode").asInt(-1) == 0;
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException ignored) {
            // Do not log the URL, which may contain the webhook token.
        }
        return false;
    }

    static Map<String, Object> feishuCard(String title, String text, String link, String button, boolean alert) {
        List<Map<String, Object>> elements = new ArrayList<>();
        elements.add(Map.of("tag", "div", "text", plainText(text)));
        if (link != null && (link.startsWith("https://") || link.startsWith("http://"))) {
            elements.add(Map.of("tag", "button", "type", "primary", "text", plainText(button),
                    "behaviors", List.of(Map.of("type", "open_url", "default_url", link))));
        }
        return Map.of("msg_type", "interactive", "card", Map.of("schema", "2.0",
                "header", Map.of("title", plainText(title), "template", alert ? "red" : "blue"),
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
}
