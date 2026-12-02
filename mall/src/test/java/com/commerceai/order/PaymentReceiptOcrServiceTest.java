package com.commerceai.order;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.assertThat;

class PaymentReceiptOcrServiceTest {
    private final JsonMapper json = JsonMapper.builder().build();
    private HttpServer server;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void readsMultipleEntriesAndLeavesMissingSecondsAndUnmaskedPayerEmpty() {
        respond(200, json.writeValueAsString(Map.of("choices", new Object[] { Map.of("message", Map.of("content", """
                ```json
                {"entries":[
                  {"channel":"支付宝","date":"2026-12-02","time":"18:56:07","amountYuan":"+90.00","payerLabel":"**权 18:56:07"},
                  {"channel":"wechat_qr","receivedAt":"2026-12-02T18:33","amountYuan":"90.00","payerLabel":"完整姓名"}
                ]}
                ```
                """)) })));
        var result = service("synthetic-token").parse(new ReceiptProof("data:image/png;base64,c2FtcGxl", "hash"));
        assertThat(result.entries()).hasSize(2);
        var first = result.entries().getFirst();
        assertThat(first.receivedCents()).isEqualTo(9000L);
        assertThat(first.receivedAt().getSecond()).isEqualTo(7);
        assertThat(first.payerLabel()).isEqualTo("**权");
        assertThat(result.entries().getLast().receivedAt()).isNull();
        assertThat(result.entries().getLast().payerLabel()).isNull();
    }

    @Test
    void unavailableAndUnauthorizedResponsesAllowManualEntry() {
        respond(401, "private diagnostic synthetic-token");
        var result = service("synthetic-token").parse(new ReceiptProof("fake", "hash"));
        assertThat(result.entries()).isEmpty();
        assertThat(result.message()).contains("手填").doesNotContain("synthetic-token", "private diagnostic");
        assertThat(service("").parse(new ReceiptProof("fake", "hash")).message()).contains("尚未配置");
    }

    @Test
    void feishuCardLinksToTheMerchantOrder() {
        String path = "https://example.test/live.html#digital/orders/receipt-demo";
        var card = json.valueToTree(MerchantNotifyService.feishuCard("待核款", "到账时间待核对", path, "打开后台核款", false));
        assertThat(card.path("msg_type").asText()).isEqualTo("interactive");
        assertThat(card.at("/card/header/template").asText()).isEqualTo("blue");
        assertThat(card.at("/card/body/elements/1/behaviors/0/default_url").asText()).isEqualTo(path);
    }

    private PaymentReceiptOcrService service(String key) {
        return new PaymentReceiptOcrService(json, key, "http://127.0.0.1:" + server.getAddress().getPort(), "mock", 2);
    }

    private void respond(int status, String body) {
        server.createContext("/chat/completions", request -> {
            try (request) {
                request.getRequestBody().readAllBytes();
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                request.sendResponseHeaders(status, bytes.length);
                request.getResponseBody().write(bytes);
            }
        });
        server.start();
    }
}
