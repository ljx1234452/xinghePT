package com.commerceai.upstream;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AiviphaoClientTest {
    private static final String REQUEST = "001234567890123456";
    private HttpServer server;
    private AiviphaoClient client;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        client = new AiviphaoClient(new UpstreamProperties(true,
                URI.create("http://127.0.0.1:" + server.getAddress().getPort()), "fake-id", "fake-key", 1, "a"),
                JsonMapper.builder().build());
        server.start();
    }

    @AfterEach
    void stop() { server.stop(0); }

    @Test
    void usesFormAndPreservesUpstreamOrderNumbers() {
        var submitted = new AtomicReference<String>();
        server.createContext("/shared/authentication/connect", exchange -> respond(exchange, """
                {"code":200,"data":{"shopName":"test shop","balance":"9.10"}}
                """));
        server.createContext("/shared/commodity/trade", exchange -> {
            submitted.set(exchange.getRequestMethod() + "\n" + exchange.getRequestHeaders().getFirst("Content-Type")
                    + "\n" + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(exchange, """
                    {"code":200,"data":{"tradeNo":"00012345678901234567890","amount":"12.90","secret":"test-card"}}
                    """);
        });
        server.createContext("/shared/commodity/queryByRequest", exchange -> respond(exchange, """
                {"code":200,"data":{"found":true,"trade_no":"00012345678901234567890","status":1,"delivery_status":1,"secret":"test-card"}}
                """));
        server.createContext("/shared/commodity/query", exchange -> respond(exchange, """
                {"code":200,"data":{"status":1,"secret":"test-card","leave_message":"test-note"}}
                """));

        assertThat(client.connect().balanceCents()).isEqualTo(910);
        var trade = client.trade(order());
        assertThat(trade.tradeNo()).isEqualTo("00012345678901234567890");
        assertThat(trade.costCents()).isEqualTo(1290);
        assertThat(submitted.get()).startsWith("POST\napplication/x-www-form-urlencoded\n")
                .contains("app_id=fake-id", "device=0", "request_no=" + REQUEST, "email=user%40example.test")
                .doesNotContain("fake-key", "app_key=");
        assertThat(client.queryByRequest(REQUEST).delivered()).isTrue();
        assertThat(client.queryByTradeNo(trade.tradeNo()).note()).isEqualTo("test-note");
    }

    @Test
    void treatsDuplicateAndTimeoutAsUnconfirmedPurchasesButSupportsNotFound() {
        server.createContext("/shared/commodity/trade", exchange -> respond(exchange, """
                {"code":0,"msg":"重复请求"}
                """));
        server.createContext("/shared/commodity/queryByRequest", exchange -> respond(exchange, """
                {"code":200,"data":{"found":false,"request_no":"001234567890123456"}}
                """));
        assertThatThrownBy(() -> client.trade(order())).isInstanceOfSatisfying(AiviphaoClient.Failure.class,
                failure -> {
                    assertThat(failure.rejected()).isFalse();
                    assertThat(failure).hasMessage("上游未确认请求成功，请核对该订单");
                });
        assertThat(client.queryByRequest(REQUEST).found()).isFalse();

        server.removeContext("/shared/commodity/trade");
        server.createContext("/shared/commodity/trade", exchange -> {
            try { Thread.sleep(1800); } catch (InterruptedException error) { Thread.currentThread().interrupt(); }
            exchange.close();
        });
        assertThatThrownBy(() -> client.trade(order())).isInstanceOfSatisfying(AiviphaoClient.Failure.class,
                failure -> assertThat(failure.rejected()).isFalse());
    }

    @Test
    void distinguishesInventoryExhaustionFromAuthenticationAndUnknownErrors() {
        var message = new AtomicReference<>("库存不足");
        server.createContext("/shared/commodity/inventory", exchange -> respond(exchange,
                "{\"code\":0,\"msg\":\"" + message.get() + "\"}"));
        assertThatThrownBy(() -> client.inventoryForOrder("item", null, Map.of(), Duration.ofSeconds(2)))
                .isInstanceOfSatisfying(AiviphaoClient.Failure.class, failure -> {
                    assertThat(failure.rejected()).isTrue();
                    assertThat(failure.emptyInventory()).isTrue();
                });
        message.set("签名失败");
        assertThatThrownBy(() -> client.inventoryForOrder("item", null, Map.of(), Duration.ofSeconds(2)))
                .isInstanceOfSatisfying(AiviphaoClient.Failure.class, failure -> {
                    assertThat(failure.rejected()).isFalse();
                    assertThat(failure.emptyInventory()).isFalse();
                });
    }

    @Test
    void keepsReadOnlyDiagnosticsAndRedactsTheSigningKey() {
        server.createContext("/shared/authentication/connect", exchange -> respond(exchange, """
                {"code":0,"msg":"IP 未加白"}
                """));
        server.createContext("/shared/commodity/items", exchange -> respond(exchange, """
                {"code":0,"msg":"签名失败 fake-key"}
                """));
        server.createContext("/shared/commodity/item", exchange -> respond(exchange, """
                {"code":0,"msg":"商品码无效"}
                """));
        assertThatThrownBy(client::connect).hasMessage("IP 未加白");
        assertThatThrownBy(client::listItems).hasMessage("签名失败 [已隐去]");
        assertThatThrownBy(() -> client.getItem("invalid")).hasMessage("商品码无效");
    }

    @Test
    void omitsAbsentRaceAndSkuFromInventoryAndValuation() {
        var inventoryForm = new AtomicReference<String>();
        var valuationForm = new AtomicReference<String>();
        server.createContext("/shared/commodity/inventory", exchange -> {
            inventoryForm.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(exchange, """
                    {"code":200,"data":{"count":2}}
                    """);
        });
        server.createContext("/shared/commodity/valuation", exchange -> {
            valuationForm.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(exchange, """
                    {"code":200,"data":{"price":"12.345"}}
                    """);
        });
        assertThat(client.inventory("ABC", null, null).path("count").asInt()).isEqualTo(2);
        assertThat(client.valuation("ABC", 1, null, null).path("price").asString()).isEqualTo("12.345");
        assertThat(inventoryForm.get()).contains("sharedCode=ABC").doesNotContain("race=", "sku");
        assertThat(valuationForm.get()).contains("code=ABC", "num=1").doesNotContain("race=", "sku");
    }

    @Test
    void roundsSubcentBalanceAndCostToTheNearestCent() {
        server.createContext("/shared/authentication/connect", exchange -> respond(exchange, """
                {"code":200,"data":{"shopName":"test shop","balance":"12.345"}}
                """));
        server.createContext("/shared/commodity/trade", exchange -> respond(exchange, """
                {"code":200,"data":{"tradeNo":"trade-1","amount":"19.994","secret":"test-card"}}
                """));
        assertThat(client.connect().balanceCents()).isEqualTo(1235);
        assertThat(client.trade(order()).costCents()).isEqualTo(1999);
    }

    private static AiviphaoClient.TradeRequest order() {
        return new AiviphaoClient.TradeRequest(REQUEST, "ABC", 1, "13800000000", "", Map.of("时长", "月付"),
                Map.of("email", "user@example.test"));
    }

    private static void respond(HttpExchange exchange, String body) throws IOException {
        try (exchange) {
            var bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }
}
