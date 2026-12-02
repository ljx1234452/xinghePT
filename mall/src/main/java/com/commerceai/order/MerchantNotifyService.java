package com.commerceai.order;

import java.io.IOException;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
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
        sendAsync(event.shop(), "星河商城待核款", event.description() + "\n订单：" + event.number()
                + "\n商家后台：" + baseUrl + "/live.html#digital/orders/" + event.number());
    }

    void sendAsync(String shop, String title, String text) {
        try {
            executor.execute(() -> {
                if (!send(shop, title, text)) LOG.warn("Digital order notification failed for shop {}", shop);
            });
        } catch (RuntimeException error) {
            LOG.warn("Could not queue digital order notification for shop {}", shop);
        }
    }

    boolean send(String shop, String title, String text) {
        try {
            String webhook = settings.get(shop).notifyWebhookUrl();
            if (webhook == null || webhook.isBlank()) return true;
            var uri = DigitalShopSettings.webhookUri(webhook);
            String host = uri.getHost().toLowerCase(java.util.Locale.ROOT);
            boolean serverChan = "sctapi.ftqq.com".equals(host);
            String content = title + "\n" + text;
            String body = serverChan ? "title=" + encode(title) + "&desp=" + encode(text)
                    : json.writeValueAsString("open.feishu.cn".equals(host)
                        ? Map.of("msg_type", "text", "content", Map.of("text", content))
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

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    record PaymentMarked(String shop, String number, String description) {}
}
