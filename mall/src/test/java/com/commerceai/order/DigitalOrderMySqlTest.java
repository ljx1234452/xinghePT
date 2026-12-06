package com.commerceai.order;

import com.commerceai.product.CreateProductRequest;
import com.commerceai.product.Product;
import com.commerceai.product.ProductService;
import com.commerceai.upstream.AiviphaoClient;
import com.jayway.jsonpath.JsonPath;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.time.LocalDateTime;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.test.context.transaction.TestTransaction;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import static com.commerceai.security.SecurityFixtures.merchant;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@EnabledIfEnvironmentVariable(named = "XINGHE_TEST_DB_PASSWORD", matches = ".+")
@ActiveProfiles("demo")
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:mysql://${XINGHE_TEST_DB_HOST:127.0.0.1}:${XINGHE_TEST_DB_PORT:3307}/xinghe_mall_test"
                + "?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true",
        "spring.datasource.username=xinghe_test",
        "spring.datasource.password=${XINGHE_TEST_DB_PASSWORD}",
        "xinghe.monitor.scheduled-enabled=false", "xinghe.fulfillment-exceptions.scheduled-enabled=false", "xinghe.monitor.webhook-enabled=false"
})
@AutoConfigureMockMvc
@RecordApplicationEvents
@Transactional
class DigitalOrderMySqlTest {
    private static final String TOKEN_HEADER = "X-Guest-Query-Token";
    private static final String TOKEN = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";
    private static final String PUBLIC = "/api/public/orders";
    private static final String LOOKUP = PUBLIC + "/lookup";
    private static final String TEST_PHONE = "13800000000";
    private static final AtomicInteger NEXT_IP = new AtomicInteger();
    private final String guestAddress = "192.0.2." + (1 + NEXT_IP.getAndIncrement());

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private ProductService products;
    @Autowired private UpstreamScheduler scheduler;
    @Autowired private FixedPaymentQr paymentQr;
    @Autowired private DigitalOrderStore digitalStore;
    @Autowired private CustomerAccounts accounts;
    @Autowired private ApplicationEvents events;
    @Autowired private ShopMonitor monitor;
    @Autowired private MonitorNotifications notifications;
    @Autowired private FulfillmentExceptionQueue exceptionQueue;
    @Autowired private DigitalShopSettings shopSettings;
    @Autowired private org.springframework.context.ApplicationEventPublisher publisher;
    @Autowired private tools.jackson.databind.json.JsonMapper json;
    @MockitoBean private AiviphaoClient upstream;
    @MockitoSpyBean private FixedPaymentQr fixedQrSpy;
    @MockitoBean private MerchantNotifyService notify;

    @BeforeEach
    void enablePayments() throws Exception {
        when(upstream.availableFor("a")).thenReturn(true);
        when(upstream.account()).thenReturn("fixture-account");
        when(upstream.connect()).thenReturn(new AiviphaoClient.Balance("Fixture", 30000L));
        when(upstream.inventory(any(), any(), any())).thenReturn(json.readTree("{\"count\":4}"));
        when(upstream.inventoryForOrder(any(), any(), any(), any())).thenReturn(json.readTree("{\"count\":4}"));
        mvc.perform(put("/api/merchant/payment-settings").with(merchant("a")).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content("""
                                {"wechatQrUrl":"/images/test-qr.png","paymentNotice":"test notice","contactWechat":"test-shop"}
                                """))
                .andExpect(status().isOk());
    }

    @Test
    void a007ScansOldAndReceiptOnlyPaymentsAndSweepsAlreadyDeliveredCases() throws Exception {
        var product = product("manual", "card_secret", null);
        String oldPaid = number(place(order(product, "{}")));
        String receiptOnly = number(place(order(product, "{}")));
        String reported = number(place(order(product, "{}")));
        String alreadyDelivered = number(place(order(product, "{}")));
        marked(reported);
        refundAction(reported, "start-refund", "{}", "a").andExpect(status().isOk());
        jdbc.update("UPDATE mall_order SET refund_started_at = TIMESTAMPADD(MINUTE, -31, CURRENT_TIMESTAMP(6)) WHERE number = ?", reported);
        jdbc.update("UPDATE mall_order SET status = 'fulfill_failed', confirmed_paid_at = CURRENT_TIMESTAMP(6) WHERE number = ?", oldPaid);
        jdbc.update("UPDATE mall_order SET status = 'paid_pending_confirm' WHERE number = ?", receiptOnly);
        jdbc.update("""
                INSERT INTO payment_receipt (channel, transaction_no, order_number, received_cents, recorded_by, outcome)
                VALUES ('wechat_qr', 'receipt-only-test', ?, 2990, 'merchant-a', 'confirmed')
                """, receiptOnly);
        jdbc.update("UPDATE mall_order SET status = 'delivered', confirmed_paid_at = CURRENT_TIMESTAMP(6) WHERE number = ?", alreadyDelivered);

        exceptionQueue.scan("a");
        assertThat(exceptionQueue.find("a", oldPaid).status()).isEqualTo("open");
        assertThat(exceptionQueue.find("a", receiptOnly).status()).isEqualTo("open");
        assertThat(exceptionQueue.find("a", reported)).isNull();
        assertThat(exceptionQueue.find("a", alreadyDelivered)).isNull();
        jdbc.update("UPDATE mall_order SET status = 'delivered' WHERE number = ?", oldPaid);
        exceptionQueue.scan("a");
        assertThat(exceptionQueue.find("a", oldPaid).status()).isEqualTo("resolved");
        assertThat(notificationsFor(oldPaid)).isEqualTo(1);
    }

    @Test
    void a007ClaimAndEscalationAreTenantScopedAndIdempotentForPausedShops() throws Exception {
        var product = product("manual", "card_secret", null);
        String first = number(place(order(product, "{}")));
        String second = number(place(order(product, "{}")));
        jdbc.update("UPDATE mall_order SET status = 'fulfill_failed' WHERE number IN (?, ?)", first, second);
        exceptionQueue.scan("a");
        var deadline = Instant.now().plusSeconds(3600);
        String claim = json.writeValueAsString(new FulfillmentExceptionQueue.Claim("checking", deadline));
        String endpoint = "/api/merchant/orders/{number}/exception/claim";
        mvc.perform(post(endpoint, first).with(merchant("a")).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content(claim))
                .andExpect(status().isBadRequest());
        mvc.perform(post(endpoint, first).with(merchant("b")).with(csrf().asHeader())
                        .header("X-Expected-Tenant", "b").contentType(MediaType.APPLICATION_JSON).content(claim))
                .andExpect(status().isNotFound());
        mvc.perform(post(endpoint, first).with(merchant("a")).with(csrf().asHeader())
                        .header("X-Expected-Tenant", "a").contentType(MediaType.APPLICATION_JSON).content(claim))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"));
        assertThat(exceptionQueue.claim("a", first, "merchant-a", null).status()).isEqualTo("claimed");
        assertThatThrownBy(() -> exceptionQueue.claim("a", first, "other-merchant",
                new FulfillmentExceptionQueue.Claim("checking", deadline))).hasMessageContaining("409");
        var response = lookup(first, TEST_PHONE, null, guestAddress)
                .andExpect(status().isOk()).andExpect(jsonPath("$.buyerProgress").value("商家正在核实订单"))
                .andExpect(jsonPath("$.nextReplyAt").isString()).andReturn().getResponse().getContentAsString();
        assertThat(response).doesNotContain("merchant-a", "checking", "claimedBy", "eventKey");
        jdbc.update("UPDATE platform_shop SET enabled = FALSE WHERE id = 'a'");
        jdbc.update("UPDATE fulfillment_exception_case SET escalation_due_at = CURRENT_TIMESTAMP(6) WHERE order_number IN (?, ?)", first, second);
        exceptionQueue.scan(null);
        exceptionQueue.scan(null);
        assertThat(notificationsFor(first)).isEqualTo(1);
        assertThat(notificationsFor(second)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT escalation_level FROM fulfillment_exception_case WHERE order_number = ?",
                Integer.class, second)).isEqualTo(1);
        when(notify.deliver("a", "已付款待交付异常尚未认领", "请在商家后台查看并处理订单 " + second,
                "digital/orders/" + second, "red", true)).thenReturn(MerchantNotifyService.Result.SENT);
        jdbc.update("""
                UPDATE monitor_notification SET status = 'sent'
                WHERE event_key IS NOT NULL AND event_key <> ?
                """, "fulfillment:escalation:" + second);
        notifications.sendDue();
        assertThat(jdbc.queryForObject("SELECT status FROM monitor_notification WHERE event_key = ?", String.class,
                "fulfillment:escalation:" + second)).isEqualTo("sent");
        verify(upstream, times(0)).trade(any());
    }

    @Test
    void a007LostTradeResponseFreezesUntilEvidenceAndOnlyBuyerRefundCloses() throws Exception {
        var product = product("upstream_api", "card_secret", null);
        String number = number(place(order(product, "{}")));
        marked(number);
        when(upstream.trade(any())).thenThrow(new IllegalStateException("lost response after upstream charge"));
        merchantAction(number, "confirm-and-deliver", "{\"mode\":\"upstream_api\"}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("reconcile_required"));
        String original = jdbc.queryForObject("SELECT upstream_request_no FROM mall_order WHERE number = ?", String.class, number);
        when(upstream.queryByRequest(original)).thenReturn(new AiviphaoClient.Lookup(false, null, -1, -1, null, null, null));
        merchantAction(number, "reconcile-upstream", "{}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("reconcile_required"));
        merchantAction(number, "confirm-and-deliver", "{\"mode\":\"upstream_api\"}").andExpect(status().isConflict());
        merchantAction(number, "resolve-upstream", "{\"outcome\":\"refunded\",\"note\":\"Supplier refunded\"}")
                .andExpect(status().isBadRequest());
        merchantAction(number, "resolve-upstream", "{\"outcome\":\"refunded\",\"note\":\"Supplier refunded\",\"reference\":\"UPSTREAM-TEST\"}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("fulfill_failed"));
        assertThat(exceptionQueue.find("a", number).status()).isEqualTo("open");
        assertThat(notificationsFor(number)).isEqualTo(1);
        refundAction(number, "start-refund", "{}", "a").andExpect(status().isOk());
        refundAction(number, "start-refund", "{}", "a").andExpect(status().isConflict());
        var now = LocalDateTime.now(PaymentReceipts.RECEIPT_ZONE).withNano(0);
        String proof = """
                {"reason":"已退回原付款渠道","refunded":true,"refundCents":2990,"refundedAt":"%s",
                 "refundReference":"BUYER-REFUND-TEST","payment":{"receivedAt":"%s","receivedCents":2990}}
                """.formatted(now, now);
        refundAction(number, "refund-and-cancel", proof.replace("BUYER-REFUND-TEST", ""), "a").andExpect(status().isBadRequest());
        assertThat(exceptionQueue.find("a", number).status()).isEqualTo("open");
        refundAction(number, "refund-and-cancel", proof, "a").andExpect(status().isOk());
        assertThat(exceptionQueue.find("a", number).status()).isEqualTo("resolved");
        verify(upstream, times(1)).trade(any());
    }

    @Test
    void a007ZeroPaymentCodesBlocksNewOrderBeforeProbeButPreservesExistingBuyers() throws Exception {
        var product = product("upstream_api", "card_secret", null);
        String code = createFixedQr("现有测试码", 2990);
        verifyQr(code);
        String replayBody = order(product, "{}");
        String guest = number(place(replayBody));
        String paid = number(place(order(product, "{}")));
        marked(paid);
        String buyer = "buyer-" + UUID.randomUUID().toString().substring(0, 12);
        accounts.register(buyer, "测试买家", "local-fixture-password");
        var buyerSession = user(accounts.loadUserByUsername(buyer));
        String authenticated = number(mvc.perform(post("/api/customer/digital-orders").with(buyerSession).with(csrf().asHeader())
                .contentType(MediaType.APPLICATION_JSON).content(order(product, "{}"))));
        paymentQr.deactivate("a", code, false, "merchant-a");
        jdbc.update("UPDATE product SET stock = 3419 WHERE id = ?", product.id());
        jdbc.update("UPDATE product_variant SET stock = 3419 WHERE product_id = ?", product.id());
        long before = jdbc.queryForObject("SELECT COUNT(*) FROM mall_order WHERE shop_id = 'a'", Long.class);
        org.mockito.Mockito.clearInvocations(upstream);
        place(order(product, "{}")).andExpect(status().isConflict());
        verify(upstream, times(0)).inventoryForOrder(any(), any(), any(), any());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mall_order WHERE shop_id = 'a'", Long.class)).isEqualTo(before);
        mvc.perform(get("/api/shops/a/products/{id}", product.id())).andExpect(status().isOk())
                .andExpect(jsonPath("$.stock").value(3419)).andExpect(jsonPath("$.sellable").value(false))
                .andExpect(jsonPath("$.variants[0].paymentAvailable").value(false));
        place(replayBody).andExpect(jsonPath("$.number").value(guest)).andExpect(jsonPath("$.qrUrl").value(codeImage()));
        mvc.perform(get(PUBLIC + "/{number}", guest).with(guestIp()).header(TOKEN_HEADER, TOKEN))
                .andExpect(status().isOk()).andExpect(jsonPath("$.qrUrl").value(codeImage()));
        lookup(guest, TEST_PHONE, "a", guestAddress).andExpect(status().isOk());
        mvc.perform(get("/api/customer/digital-orders").with(buyerSession)).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].number").value(authenticated));
        merchantAction(paid, "confirm-and-deliver", """
                {"mode":"manual","manualSecret":"test-card","payment":{"receivedAt":"%s","receivedCents":2990,"qrId":"%s"}}
                """.formatted(LocalDateTime.now(PaymentReceipts.RECEIPT_ZONE).withNano(0), code))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("delivered"));
    }

    @Test
    void a007PaymentAvailabilityUsesColdImageAndRestoresAfterMatchingNewPrice() throws Exception {
        var product = product("manual", "card_secret", null);
        String code = createFixedQr("原价", 2990);
        verifyQr(code);
        var coldFirst = new FixedPaymentQr(jdbc, publisher, shopSettings);
        var coldSecond = new FixedPaymentQr(jdbc, publisher, shopSettings);
        String variant = product.variants().getFirst().id();
        assertThat(coldFirst.pick("a", "wechat_qr", product.id(), variant, 2990, null, true)).isNull();
        assertThat(coldFirst.verifyBuyerPayment("a", code)).isTrue();
        assertThat(coldSecond.verifyBuyerPayment("a", code)).isTrue();
        var revised = new CreateProductRequest.VariantRequest(variant, "月付", new BigDecimal("39.90"), 4, "",
                "标准质保", "特价", "manual", "card_secret", "UP-CODE", "通用", "{\"时长\":\"月付\"}", null);
        var update = new CreateProductRequest("数字商品测试", null, null, true, "", "", List.of(revised),
                "digital", "AI 会员", "标准质保", "使用说明", "manual");
        assertThatThrownBy(() -> products.update("a", product.id(), update))
                .hasMessageContaining("变价规格缺少匹配新价格的可用收款码");
        assertThat(jdbc.queryForObject("SELECT price_cents FROM product_variant WHERE id = ?", Integer.class, variant))
                .isEqualTo(2990);
        String replacement = createFixedQr("新价", 3990);
        verifyQr(replacement);
        products.update("a", product.id(), update);
        mvc.perform(get("/api/merchant/payment-qrs/{id}/buyer-payment-check", replacement).with(merchant("a")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.available").value(true));
        mvc.perform(get("/api/shops/a/products/{id}", product.id())).andExpect(status().isOk())
                .andExpect(jsonPath("$.variants[0].priceCents").value(3990))
                .andExpect(jsonPath("$.variants[0].sellable").value(true));
    }

    @Test
    void a007ConcurrentClaimScanAndColdBuyersKeepSingleCaseAndNotificationKeys() throws Exception {
        var product = product("manual", "card_secret", null);
        String code = createFixedQr("冷启测试码", 2990);
        verifyQr(code);
        String number = number(place(order(product, "{}")));
        jdbc.update("UPDATE mall_order SET status = 'fulfill_failed' WHERE number = ?", number);
        TestTransaction.flagForCommit();
        TestTransaction.end();
        var restart = new FulfillmentExceptionQueue(jdbc, digitalStore, notifications, transactions, false);
        var tx = new TransactionTemplate(transactions);
        try (var workers = Executors.newFixedThreadPool(5)) {
            tx.executeWithoutResult(status -> {
                exceptionQueue.detectLocked(digitalStore.lock("a", number));
                status.setRollbackOnly();
            });
            assertThat(exceptionQueue.find("a", number)).isNull();
            assertThat(notificationsFor(number)).isZero();
            restart.scan("a");
            assertThat(notificationsFor(number)).isEqualTo(1);
            jdbc.update("UPDATE fulfillment_exception_case SET escalation_due_at = CURRENT_TIMESTAMP(6) WHERE order_number = ?", number);
            var gate = new CountDownLatch(1);
            var claim = new FulfillmentExceptionQueue.Claim("checking", Instant.now().plusSeconds(900));
            var claims = List.of("first", "second").stream().map(operator -> workers.submit(() -> {
                if (!gate.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("claim start timed out");
                try {
                    restart.claim("a", number, operator, claim);
                    return 200;
                } catch (org.springframework.web.server.ResponseStatusException error) {
                    return error.getStatusCode().value();
                }
            })).toList();
            var scan = workers.submit(() -> {
                if (!gate.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("scan start timed out");
                restart.scan(null);
                return null;
            });
            var firstApp = new FixedPaymentQr(jdbc, publisher, shopSettings);
            var secondApp = new FixedPaymentQr(jdbc, publisher, shopSettings);
            var coldReads = List.of(firstApp, secondApp).stream().map(app -> workers.submit(() -> {
                if (!gate.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("cold buyer start timed out");
                return app.verifyBuyerPayment("a", code);
            })).toList();
            gate.countDown();
            assertThat(List.of(claims.get(0).get(10, TimeUnit.SECONDS), claims.get(1).get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 409);
            scan.get(10, TimeUnit.SECONDS);
            for (var read : coldReads) assertThat(read.get(10, TimeUnit.SECONDS)).isTrue();
            int count = notificationsFor(number);
            assertThat(count).isEqualTo(2);
            restart.scan(null);
            assertThat(notificationsFor(number)).isEqualTo(count);
            assertThat(exceptionQueue.find("a", number).status()).isEqualTo("claimed");
        } finally {
            restart.stop();
            jdbc.update("DELETE FROM payment_qr_attempt WHERE qr_id = ?", code);
            jdbc.update("DELETE FROM payment_qr_audit WHERE qr_id = ?", code);
            jdbc.update("DELETE FROM shop_payment_qr WHERE id = ?", code);
            cleanLocalFirstFixture(product, number);
        }
    }

    @Test
    void a007ConcurrentConfirmAndReconciliationNeverTradeTwice() throws Exception {
        var product = product("upstream_api", "card_secret", null);
        String number = number(place(order(product, "{}")));
        marked(number);
        TestTransaction.flagForCommit();
        TestTransaction.end();
        var enteredTrade = new CountDownLatch(1);
        var releaseTrade = new CountDownLatch(1);
        when(upstream.trade(any())).thenAnswer(command -> {
            enteredTrade.countDown();
            if (!releaseTrade.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("trade gate timed out");
            throw new IllegalStateException("response lost after test charge");
        });
        when(upstream.queryByRequest(any())).thenReturn(new AiviphaoClient.Lookup(false, null, -1, -1, null, null, null));
        try (var executor = Executors.newSingleThreadExecutor()) {
            var first = executor.submit(() -> merchantAction(number, "confirm-and-deliver", "{\"mode\":\"upstream_api\"}")
                    .andReturn().getResponse().getStatus());
            try {
                assertThat(enteredTrade.await(5, TimeUnit.SECONDS)).isTrue();
                merchantAction(number, "confirm-and-deliver", "{\"mode\":\"upstream_api\"}").andExpect(status().isConflict());
                jdbc.update("UPDATE mall_order SET upstream_next_check_at = CURRENT_TIMESTAMP(6) WHERE number = ?", number);
                scheduler.reconcile();
            } finally {
                releaseTrade.countDown();
            }
            assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo(200);
            assertThat(jdbc.queryForObject("SELECT status FROM mall_order WHERE number = ?", String.class, number))
                    .isEqualTo("reconcile_required");
            verify(upstream, times(1)).trade(any());
            assertThat(notificationsFor(number)).isEqualTo(1);
        } finally {
            cleanLocalFirstFixture(product, number);
        }
    }

    @Test
    void a007SingleAndBatchPublicationRequireAnyOnePayableInStockVariant() throws Exception {
        var product = product("manual", "card_secret", null);
        jdbc.update("UPDATE product SET published = FALSE WHERE id = ?", product.id());
        String version = jdbc.queryForObject("SELECT updated_at FROM product WHERE id = ?", java.sql.Timestamp.class,
                product.id()).toInstant().toString();
        String initial = createFixedQr("原价码", 2990);
        verifyQr(initial);
        paymentQr.deactivate("a", initial, false, "merchant-a");
        String path = "/api/merchant/products/{id}/publication";
        String batch = """
                {"published":true,"items":[{"id":"%s","version":"%s"}]}
                """.formatted(product.id(), version);
        mvc.perform(put(path, product.id()).with(merchant("a")).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"published\":true}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/merchant/products/publication/batch").with(merchant("a")).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content(batch))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].state").value("failed"));
        verifyQr(createFixedQr("恢复码", 2990));
        mvc.perform(post("/api/merchant/products/publication/batch").with(merchant("a")).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content(batch))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].state").value("saved"));
        mvc.perform(get("/api/shops/a/products").param("shop", "a"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.products[?(@.id == '%s')].sellable", product.id()).value(true));
    }

    @Test
    void a007DisablingTheLastCodeDuringProbePreventsOrderInsertion() throws Exception {
        var product = product("upstream_api", "card_secret", null);
        String code = createFixedQr("竞态测试码", 2990);
        verifyQr(code);
        TestTransaction.flagForCommit();
        TestTransaction.end();
        var insideProbe = new CountDownLatch(1);
        var continueProbe = new CountDownLatch(1);
        when(upstream.inventoryForOrder(any(), any(), any(), any())).thenAnswer(call -> {
            insideProbe.countDown();
            if (!continueProbe.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("probe gate timed out");
            return json.readTree("{\"count\":4}");
        });
        try (var executor = Executors.newSingleThreadExecutor()) {
            var place = executor.submit(() -> place(order(product, "{}")).andReturn().getResponse().getStatus());
            try {
                assertThat(insideProbe.await(5, TimeUnit.SECONDS)).isTrue();
                paymentQr.deactivate("a", code, false, "merchant-a");
            } finally {
                continueProbe.countDown();
            }
            assertThat(place.get(10, TimeUnit.SECONDS)).isEqualTo(409);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mall_order_line WHERE product_id = ?", Long.class,
                    product.id())).isZero();
        } finally {
            jdbc.update("DELETE FROM payment_qr_audit WHERE qr_id = ?", code);
            jdbc.update("DELETE FROM shop_payment_qr WHERE id = ?", code);
            cleanLocalFirstFixture(product);
        }
    }

    private int notificationsFor(String number) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM monitor_notification WHERE route = ? AND event_key IS NOT NULL
                """, Integer.class, "digital/orders/" + number);
    }

    @Test
    void guestOrderIsIdempotentAndDeliveryRequiresTheOrderToken() throws Exception {
        var product = product("upstream_api", "card_secret", null);
        mvc.perform(get("/api/shops/a/products/{id}", product.id()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.productType").value("digital"))
                .andExpect(jsonPath("$.variants[0].badgeText").value("特价"))
                .andExpect(jsonPath("$.variants[0].upstreamCode").doesNotExist())
                .andExpect(jsonPath("$.variants[0].upstreamRace").doesNotExist())
                .andExpect(jsonPath("$.variants[0].upstreamSkuJson").doesNotExist());
        mvc.perform(get("/api/merchant/products/{id}", product.id()).with(merchant("a")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.variants[0].upstreamCode").value("UP-CODE"));

        String body = order(product, "{}");
        String number = number(place(body).andExpect(jsonPath("$.status").value("unpaid"))
                .andExpect(jsonPath("$.qrUrl").value("/images/test-qr.png")));
        place(body).andExpect(jsonPath("$.number").value(number));
        assertThat(jdbc.queryForObject("SELECT stock FROM product WHERE id = ?", Integer.class, product.id())).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT guest_query_token_hash FROM mall_order WHERE number = ?", String.class, number))
                .hasSize(64).isNotEqualTo(TOKEN);
        mvc.perform(get(PUBLIC + "/{number}", number)).andExpect(status().isNotFound());
        mvc.perform(post(PUBLIC + "/{number}/mark-paid", number).header(TOKEN_HEADER, "incorrect"))
                .andExpect(status().isNotFound());
        marked(number);
        marked(number);
        mvc.perform(get("/api/merchant/digital-orders/{number}", number).with(merchant("b"))).andExpect(status().isNotFound());

        when(upstream.availableFor("a")).thenReturn(true);
        when(upstream.account()).thenReturn("account-a");
        when(upstream.timeoutSeconds()).thenReturn(1L);
        when(upstream.trade(any())).thenReturn(new AiviphaoClient.Trade("000123456789012345678", 1290L, "test-card", null));
        when(upstream.queryByRequest(any())).thenReturn(new AiviphaoClient.Lookup(true,
                "000123456789012345678", 1, 1, "test-card", "test note", null));

        merchantAction(number, "confirm-and-deliver", """
                {"mode":"upstream_api"}
                """).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("delivered"))
                .andExpect(jsonPath("$.upstreamRequestNo").value(org.hamcrest.Matchers.matchesPattern("[0-9]{18}")));
        merchantAction(number, "confirm-and-deliver", "{}").andExpect(status().isConflict());
        verify(upstream, times(1)).trade(any());
        mvc.perform(get(PUBLIC + "/{number}", number).header(TOKEN_HEADER, TOKEN))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.deliverySecret").value("test-card"))
                .andExpect(jsonPath("$.upstreamTradeNo").doesNotExist());
    }

    @Test
    void guestProgressReturnsOnlyTheReadOnlyProjectionAndUniformNotFound() throws Exception {
        String buyer = "buyer-" + UUID.randomUUID().toString().substring(0, 12);
        accounts.register(buyer, "测试买家", "local-fixture-password");
        var buyerSession = user(accounts.loadUserByUsername(buyer));
        var product = product("manual", "card_secret", null);
        String guest = number(place(order(product, "{}")));
        String bound = number(mvc.perform(post("/api/customer/digital-orders").with(buyerSession).with(csrf().asHeader())
                .contentType(MediaType.APPLICATION_JSON).content(order(product, "{}"))));
        String physical = number(mvc.perform(post("/api/customer/digital-orders").with(buyerSession).with(csrf().asHeader())
                .contentType(MediaType.APPLICATION_JSON).content(order(product, "{}"))));
        jdbc.update("""
                UPDATE mall_order SET order_type = 'physical', status = 'pending', recipient = '合成收件人', address = '测试地址'
                WHERE number = ?
                """, physical);

        var unpaid = lookup(guest, TEST_PHONE, null, guestAddress)
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.status").value("unpaid"))
                .andExpect(jsonPath("$.canViewSecretWithGuestToken").value(false))
                .andReturn().getResponse();
        assertThat(json.readTree(unpaid.getContentAsString()).propertyNames()).containsExactlyInAnyOrder(
                "orderNumber", "status", "productTitle", "variantName", "quantity", "totalCents", "createdAt",
                "paidReportedAt", "confirmedAt", "deliveredAt", "canViewSecretWithGuestToken");

        var missing = lookup(UUID.randomUUID().toString(), TEST_PHONE, null, guestAddress)
                .andExpect(status().isNotFound()).andExpect(header().string("Cache-Control", "no-store"))
                .andReturn().getResponse().getContentAsString();
        for (var result : List.of(
                lookup(guest, "13800000001", null, guestAddress), lookup(bound, TEST_PHONE, null, guestAddress),
                lookup(physical, TEST_PHONE, null, guestAddress), lookup(guest, TEST_PHONE, "b", guestAddress))) {
            var response = result.andExpect(status().isNotFound()).andExpect(header().string("Cache-Control", "no-store"))
                    .andReturn().getResponse();
            assertThat(response.getContentAsString()).isEqualTo(missing);
        }

        jdbc.update("""
                UPDATE mall_order SET status = 'delivered', buyer_marked_paid_at = CURRENT_TIMESTAMP(6),
                    confirmed_paid_at = CURRENT_TIMESTAMP(6), delivered_at = CURRENT_TIMESTAMP(6),
                    delivery_secret = 'synthetic-secret', delivery_note = 'synthetic-note',
                    buyer_inputs_json = '{"email":"synthetic@example.invalid"}' WHERE number = ?
                """, guest);
        var delivered = lookup(guest.toUpperCase(Locale.ROOT), TEST_PHONE, "a", guestAddress)
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.orderNumber").value(guest)).andExpect(jsonPath("$.status").value("delivered"))
                .andExpect(jsonPath("$.productTitle").value("数字商品测试")).andExpect(jsonPath("$.variantName").value("月付"))
                .andExpect(jsonPath("$.quantity").value(1)).andExpect(jsonPath("$.totalCents").value(2990))
                .andExpect(jsonPath("$.canViewSecretWithGuestToken").value(true))
                .andExpect(jsonPath("$.paidReportedAt").isString()).andExpect(jsonPath("$.confirmedAt").isString())
                .andExpect(jsonPath("$.deliveredAt").isString()).andReturn().getResponse();
        assertThat(json.readTree(delivered.getContentAsString()).propertyNames())
                .containsExactlyInAnyOrderElementsOf(json.readTree(unpaid.getContentAsString()).propertyNames());
        assertThat(delivered.getContentAsString()).doesNotContain("synthetic-", "synthetic@", "test-qr");

        mvc.perform(get(PUBLIC + "/{number}", guest).header(TOKEN_HEADER, TOKEN))
                .andExpect(status().isOk()).andExpect(jsonPath("$.deliverySecret").value("synthetic-secret"));
        mvc.perform(post(LOOKUP).with(guestIp()).contentType(MediaType.APPLICATION_JSON).content("{"))
                .andExpect(status().isBadRequest()).andExpect(header().string("Cache-Control", "no-store"));
    }

    @Test
    void progressLookupDoesNotAuthorizeExistingWrites() throws Exception {
        var product = product("manual", "card_secret", null);
        String guest = number(place(order(product, "{}")));
        lookup(guest, TEST_PHONE, "a", guestAddress).andExpect(status().isOk());
        mvc.perform(post(PUBLIC + "/{number}/mark-paid", guest).with(guestIp()))
                .andExpect(status().isNotFound());
        mvc.perform(post(PUBLIC + "/{number}/switch-payment-qr", guest).with(guestIp())
                        .contentType(MediaType.APPLICATION_JSON).content("""
                                {"qrId":"synthetic-qr","noDebit":true}
                                """)).andExpect(status().isNotFound());
        mvc.perform(post(PUBLIC + "/{number}/payment-issue", guest).with(guestIp())
                        .contentType(MediaType.APPLICATION_JSON).content("""
                                {"qrId":"synthetic-qr","reason":"failed"}
                                """)).andExpect(status().isNotFound());
        mvc.perform(post("/api/customer/orders/{number}/cancel", guest).with(csrf().asHeader()))
                .andExpect(status().isUnauthorized());
        assertThat(jdbc.queryForObject("SELECT status FROM mall_order WHERE number = ?", String.class, guest))
                .isEqualTo("unpaid");
        marked(guest);
    }

    @Test
    void lookupLimitsCanonicalOrderAcrossIpsAndKeepsPlacementAvailable() throws Exception {
        var product = product("manual", "card_secret", null);
        String guest = number(place(order(product, "{}")));
        for (int i = 0; i < 6; i++) {
            lookup(guest, TEST_PHONE, "a", guestAddress).andExpect(status().isOk());
        }
        for (int i = 0; i < 5; i++) {
            lookup(guest, "13800000001", "a", "198.51.100." + (i + 1)).andExpect(status().isNotFound());
        }
        lookup(" " + guest.toUpperCase(Locale.ROOT) + " ", TEST_PHONE, "b", "198.51.100.6")
                .andExpect(status().isTooManyRequests()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("Retry-After", "60"));
        for (int i = 0; i < 4; i++) {
            lookup(UUID.randomUUID().toString(), TEST_PHONE, "a", guestAddress).andExpect(status().isNotFound());
        }
        lookup(UUID.randomUUID().toString(), TEST_PHONE, "a", guestAddress)
                .andExpect(status().isTooManyRequests()).andExpect(header().string("Cache-Control", "no-store"));
        place(order(product, "{}")).andExpect(status().isOk());
    }

    @Test
    void recoveryQueriesStaleOriginalRequestAndBlocksFallbackUntilKnown() throws Exception {
        var product = product("upstream_api", "card_secret", null);
        String number = number(place(order(product, "{}")));
        marked(number);
        String original = "001234567890123456";
        jdbc.update("""
                UPDATE mall_order SET status = 'fulfilling', confirmed_paid_at = CURRENT_TIMESTAMP(6),
                    upstream_request_no = ?, upstream_app_id = 'account-a',
                    upstream_attempt_started_at = TIMESTAMPADD(SECOND, -60, CURRENT_TIMESTAMP(6)),
                    upstream_next_check_at = TIMESTAMPADD(SECOND, -30, CURRENT_TIMESTAMP(6))
                WHERE number = ?
                """, original, number);
        when(upstream.availableFor("a")).thenReturn(true);
        when(upstream.account()).thenReturn("account-a");
        when(upstream.queryByRequest(original)).thenReturn(new AiviphaoClient.Lookup(false, null, -1, -1, null, null, null));
        scheduler.reconcile();
        assertThat(jdbc.queryForObject("SELECT status FROM mall_order WHERE number = ?", String.class, number))
                .isEqualTo("reconcile_required");
        merchantAction(number, "confirm-and-deliver", """
                {"mode":"manual","manualSecret":"unsafe-while-unknown"}
                """).andExpect(status().isConflict());

        merchantAction(number, "resolve-upstream", """
                {"outcome":"not_charged","note":"Compared to the upstream account statement","reference":"SUPPLIER-TEST-123"}
                """).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("fulfill_failed"));
        merchantAction(number, "confirm-and-deliver", """
                {"mode":"manual","manualSecret":"fallback-card"}
                """).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("delivered"))
                .andExpect(jsonPath("$.upstreamRequestNo").value(original));
        verify(upstream, times(0)).trade(any());
    }

    @Test
    void directRechargeCompletesAfterMerchantVerificationAndMasksTheRecipient() throws Exception {
        var product = product("manual", "direct_recharge",
                """
                [{"name":"email","label":"接收邮箱","required":true}]
                """);
        place(order(product, "{}")).andExpect(status().isBadRequest());
        String number = number(place(order(product, "{\"email\":\"buyer@example.test\"}")));
        marked(number);
        merchantAction(number, "confirm-and-deliver", """
                {"mode":"manual"}
                """).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("delivering"));
        merchantAction(number, "complete-recharge", """
                {"verificationNote":"Recharge confirmed","deliveryNote":"已核验"}
                """).andExpect(status().isOk()).andExpect(jsonPath("$.verifiedBy").value("merchant-a"));
        mvc.perform(get(PUBLIC + "/{number}", number).header(TOKEN_HEADER, TOKEN))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("delivered"))
                .andExpect(jsonPath("$.deliverySecret").doesNotExist())
                .andExpect(jsonPath("$.maskedRecipient").value("b***@example.test"))
                .andExpect(jsonPath("$.verificationNote").doesNotExist());
    }

    @Test
    void cardPoolRejectsDuplicatesAndConsumesACardOnlyOnce() throws Exception {
        var product = product("local_pool", "card_secret", null);
        String imports = """
                {"productId":"%s","cards":"fixture-card"}
                """.formatted(product.id());
        importCards(imports).andExpect(status().isOk()).andExpect(jsonPath("$.imported").value(1));
        importCards(imports).andExpect(status().isConflict());
        String number = number(place(order(product, "{}")));
        marked(number);
        merchantAction(number, "confirm-and-deliver", "{}").andExpect(status().isOk())
                .andExpect(jsonPath("$.deliverySecret").value("fixture-card"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM local_card_key WHERE order_number = ? AND status = 'sold'",
                Long.class, number)).isEqualTo(1);
    }

    @Test
    void localFirstDeliversTheWholeOrderFromMatchingAndSharedCards() throws Exception {
        var product = product("local_then_upstream", "card_secret", null);
        String variant = product.variants().getFirst().id();
        importCards("""
                {"productId":"%s","cards":"local-shared"}
                """.formatted(product.id())).andExpect(status().isOk());
        importCards("""
                {"productId":"%s","variantId":"%s","cards":"local-matching"}
                """.formatted(product.id(), variant)).andExpect(status().isOk());
        String number = number(place(order(product, "{}", 2)));
        marked(number);
        merchantAction(number, "confirm-and-deliver", """
                {"manualNote":"测试说明"}
                """).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("delivered"))
                .andExpect(jsonPath("$.deliveryMode").value("local_pool"))
                .andExpect(jsonPath("$.deliverySecret").value("local-matching\nlocal-shared"))
                .andExpect(jsonPath("$.deliveryNote").value("测试说明"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM local_card_key WHERE order_number = ? AND status = 'sold'",
                Integer.class, number)).isEqualTo(2);
        verify(upstream, times(0)).trade(any());
    }

    @Test
    void localFirstFallsBackToUpstreamForTheWholeQuantity() throws Exception {
        var product = product("local_then_upstream", "card_secret", null);
        importCards("""
                {"productId":"%s","cards":"local-card-kept-for-next-order"}
                """.formatted(product.id())).andExpect(status().isOk());
        when(upstream.availableFor("a")).thenReturn(true);
        when(upstream.account()).thenReturn("fixture-account");
        String tradeNo = "000123456789012345678";
        when(upstream.trade(any())).thenReturn(new AiviphaoClient.Trade(tradeNo, 2580L, null, null));
        when(upstream.queryByRequest(any())).thenReturn(new AiviphaoClient.Lookup(true, tradeNo, 1, 1,
                "upstream-first\nupstream-second", null, 2580L));
        String number = number(place(order(product, "{}", 2)));
        marked(number);
        merchantAction(number, "confirm-and-deliver", "{}").andExpect(status().isOk())
                .andExpect(jsonPath("$.deliveryMode").value("upstream_api"))
                .andExpect(jsonPath("$.deliverySecret").value("upstream-first\nupstream-second"))
                .andExpect(jsonPath("$.status").value("delivered"));
        assertThat(jdbc.queryForObject("SELECT status FROM local_card_key WHERE product_id = ?", String.class, product.id()))
                .isEqualTo("available");
        String requestNo = jdbc.queryForObject("SELECT upstream_request_no FROM mall_order WHERE number = ?", String.class, number);
        verify(upstream).trade(argThat(request -> requestNo.equals(request.requestNo()) && request.quantity() == 2));
    }

    @Test
    void localFirstLeavesPartialCardsAvailableAndDoesNotRetryRejectedUpstreamOrders() throws Exception {
        var product = product("local_then_upstream", "card_secret", null);
        importCards("""
                {"productId":"%s","cards":"local-remains-available"}
                """.formatted(product.id())).andExpect(status().isOk());
        when(upstream.availableFor("a")).thenReturn(true);
        when(upstream.account()).thenReturn("fixture-account");
        var rejected = mock(AiviphaoClient.Failure.class);
        when(rejected.rejected()).thenReturn(true);
        when(rejected.getMessage()).thenReturn("fixture rejection");
        when(upstream.trade(any())).thenThrow(rejected);
        String number = number(place(order(product, "{}", 2)));
        marked(number);
        merchantAction(number, "confirm-and-deliver", "{}").andExpect(status().isOk())
                .andExpect(jsonPath("$.deliveryMode").value("upstream_api"))
                .andExpect(jsonPath("$.upstreamRequestNo").isString())
                .andExpect(jsonPath("$.status").value("fulfill_failed"));
        assertThat(jdbc.queryForObject("SELECT status FROM local_card_key WHERE product_id = ?", String.class, product.id()))
                .isEqualTo("available");
        merchantAction(number, "confirm-and-deliver", """
                {"mode":"local_then_upstream"}
                """).andExpect(status().isConflict());
        verify(upstream).trade(argThat(request -> request.quantity() == 2));
        verify(upstream, times(1)).trade(any());
    }

    @Test
    void localFirstWithoutAnyPhysicalStockNeverAllocatesAPaymentQr() throws Exception {
        var product = product("local_then_upstream", "card_secret", null, null);
        String qrId = createFixedQr("混合发货测试码", 2990);
        verifyQr(qrId);
        when(upstream.availableFor("a")).thenReturn(false);
        String request = order(product, "{}");
        place(request).andExpect(status().isConflict());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mall_order_line WHERE product_id = ?", Integer.class, product.id())).isZero();
        importCards("""
                {"productId":"%s","cards":"card-after-initial-rejection"}
                """.formatted(product.id())).andExpect(status().isOk());
        String number = number(place(request).andExpect(jsonPath("$.paymentQrId").value(qrId)));
        marked(number);
        var arrived = LocalDateTime.now(PaymentReceipts.RECEIPT_ZONE).withNano(0);
        String command = """
                {"payment":{"receivedAt":"%s","receivedCents":2990,"qrId":"%s"}}
                """.formatted(arrived, qrId);
        merchantAction(number, "confirm-and-deliver", command).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("delivered"))
                .andExpect(jsonPath("$.deliveryMode").value("local_pool"));
        verify(upstream, times(0)).trade(any());
    }

    @Test
    void mixedModeUsesTheLargerWholeOrderRouteAndRejectsQuantityTwo() throws Exception {
        var product = product("local_then_upstream", "card_secret", null);
        String variant = product.variants().getFirst().id();
        importCards("{\"productId\":\"" + product.id() + "\",\"cards\":\"one-local-card\"}").andExpect(status().isOk());
        when(upstream.inventoryForOrder(any(), any(), any(), any())).thenReturn(json.readTree("{\"count\":1}"));
        String body = order(product, "{}", 2);
        place(body).andExpect(status().isConflict());
        assertThat(jdbc.queryForObject("SELECT stock FROM product_variant WHERE id = ?", Integer.class, variant)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mall_order_line WHERE product_id = ?", Integer.class, product.id())).isZero();
    }

    @Test
    void upstreamDirectoryStockRequiresAnEnabledBindingAndLocalModesForSharedCards() throws Exception {
        var product = product("upstream_api", "card_secret", null);
        String variant = product.variants().getFirst().id();
        importCards("{\"productId\":\"" + product.id() + "\",\"cards\":\"unsupported-shared-card\"}").andExpect(status().isOk());
        digitalStore.recalculateProduct("a", product.id());
        assertThat(jdbc.queryForObject("SELECT stock FROM product_variant WHERE id = ?", Integer.class, variant)).isZero();
        assertThat(jdbc.queryForObject("SELECT stock FROM product WHERE id = ?", Integer.class, product.id())).isZero();
        String sku = jdbc.queryForObject("SELECT upstream_sku_json FROM product_variant WHERE id = ?", String.class, variant);
        assertThat(digitalStore.syncUpstreamStock("a", product.id(), variant, "UP-CODE", "通用", sku, 3)).isTrue();
        assertThat(jdbc.queryForObject("SELECT stock FROM product_variant WHERE id = ?", Integer.class, variant)).isEqualTo(3);
        when(upstream.availableFor("a")).thenReturn(false);
        digitalStore.recalculateProduct("a", product.id());
        assertThat(jdbc.queryForObject("SELECT stock FROM product_variant WHERE id = ?", Integer.class, variant)).isZero();
        assertThat(jdbc.queryForObject("SELECT stock FROM product WHERE id = ?", Integer.class, product.id())).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM local_card_key WHERE product_id = ?", String.class, product.id())).isEqualTo("available");

        when(upstream.availableFor("a")).thenReturn(true);
        var unbound = product("local_then_upstream", "card_secret", null, null);
        String unboundVariant = unbound.variants().getFirst().id();
        String unboundSku = jdbc.queryForObject("SELECT upstream_sku_json FROM product_variant WHERE id = ?", String.class, unboundVariant);
        assertThat(digitalStore.syncUpstreamStock("a", unbound.id(), unboundVariant, "UP-CODE", "通用", unboundSku, 7)).isFalse();
        assertThat(jdbc.queryForObject("SELECT stock FROM product_variant WHERE id = ?", Integer.class, unboundVariant)).isZero();
        importCards("{\"productId\":\"" + unbound.id() + "\",\"cards\":\"only-local-route\"}").andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT stock FROM product_variant WHERE id = ?", Integer.class, unboundVariant)).isEqualTo(1);
    }

    @Test
    void sameUpstreamSkuAcrossVariantsSharesOneReservedBudget() throws Exception {
        var first = new CreateProductRequest.VariantRequest(null, "月付 A", new BigDecimal("29.90"), 99, "",
                "标准质保", "", "upstream_api", "card_secret", "UP-CODE", "通用", "{\"时长\":\"月付\"}", null);
        var second = new CreateProductRequest.VariantRequest(null, "月付 B", new BigDecimal("29.90"), 99, "",
                "标准质保", "", "upstream_api", "card_secret", "UP-CODE", "通用", "{\"时长\":\"月付\"}", null);
        Product product = products.create("a", new CreateProductRequest("共享上游库存", null, null, false, "", "",
                List.of(first, second), "digital", "AI 会员", "标准质保", "使用说明", "upstream_api"));
        jdbc.update("UPDATE product SET published = TRUE WHERE id = ?", product.id());
        var probeEntered = new CountDownLatch(1);
        var releaseProbe = new CountDownLatch(1);
        org.mockito.Mockito.doAnswer(call -> {
            probeEntered.countDown();
            if (!releaseProbe.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("probe gate timed out");
            return json.readTree("{\"count\":1}");
        }).when(upstream).inventoryForOrder(any(), any(), any(), any());
        var body1 = (tools.jackson.databind.node.ObjectNode) json.readTree(order(product, "{}")).deepCopy();
        body1.put("variantId", product.variants().get(0).id());
        var body2 = (tools.jackson.databind.node.ObjectNode) json.readTree(order(product, "{}")).deepCopy();
        body2.put("variantId", product.variants().get(1).id());
        TestTransaction.flagForCommit();
        TestTransaction.end();
        try (var executor = Executors.newFixedThreadPool(2)) {
            var start = new CountDownLatch(1);
            var requestsStarted = new CountDownLatch(2);
            var submissions = List.of(json.writeValueAsString(body1), json.writeValueAsString(body2)).stream()
                    .map(body -> executor.submit(() -> {
                        requestsStarted.countDown();
                        if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("placements did not start");
                        return place(body).andReturn().getResponse().getStatus();
                    })).toList();
            assertThat(requestsStarted.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(probeEntered.await(5, TimeUnit.SECONDS)).isTrue();
            Thread.sleep(100);
            releaseProbe.countDown();
            var results = submissions.stream().map(future -> {
                try { return future.get(15, TimeUnit.SECONDS); }
                catch (Exception error) { throw new IllegalStateException(error); }
            }).toList();
            assertThat(results).containsExactlyInAnyOrder(200, 409);
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mall_order_line WHERE product_id = ?", Integer.class, product.id())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(DISTINCT stock_reserve_binding_key) FROM mall_order WHERE shop_id = 'a' AND stock_reserve_source = 'upstream' AND number IN (SELECT order_number FROM mall_order_line WHERE product_id = ?)", Integer.class, product.id())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mall_order o JOIN mall_order_line i ON i.order_number = o.number WHERE i.product_id = ? AND o.legacy_qr_url IS NOT NULL", Integer.class, product.id())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mall_order WHERE shop_id='a' AND stock_reserve_source='upstream' AND number IN (SELECT order_number FROM mall_order_line WHERE product_id=?) AND stock_reserve_state='reserved'", Integer.class, product.id())).isEqualTo(1);
        cleanLocalFirstFixture(product);
    }

    @Test
    void localFirstPreflightCannotFallBackToAnUnprobedStaleUpstreamSnapshot() throws Exception {
        var product = product("local_then_upstream", "card_secret", null);
        String variant = product.variants().getFirst().id();
        String sku = jdbc.queryForObject("SELECT upstream_sku_json FROM product_variant WHERE id = ?", String.class, variant);
        assertThat(digitalStore.syncUpstreamStock("a", product.id(), variant, "UP-CODE", "通用", sku, 8)).isTrue();
        importCards("{\"productId\":\"" + product.id() + "\",\"cards\":\"last-local-card\"}").andExpect(status().isOk());
        String qr = createFixedQr("local race", 2990);
        verifyQr(qr);
        var body1 = order(product, "{}");
        var body2 = order(product, "{}");
        var assignmentEntered = new CountDownLatch(1);
        var releaseAssignment = new CountDownLatch(1);
        var assignments = new AtomicInteger();
        org.mockito.Mockito.doAnswer(call -> {
            if (assignments.incrementAndGet() == 1) {
                assignmentEntered.countDown();
                if (!releaseAssignment.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("payment assignment gate timed out");
            }
            return call.callRealMethod();
        }).when(fixedQrSpy).assign(any(), any());
        TestTransaction.flagForCommit();
        TestTransaction.end();
        try (var executor = Executors.newFixedThreadPool(2)) {
            var start = new CountDownLatch(1);
            var requestsStarted = new CountDownLatch(2);
            var submissions = List.of(body1, body2).stream().map(body -> executor.submit(() -> {
                requestsStarted.countDown();
                if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("placements did not start");
                return place(body).andReturn().getResponse().getStatus();
            })).toList();
            assertThat(requestsStarted.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(assignmentEntered.await(5, TimeUnit.SECONDS)).isTrue();
            Thread.sleep(150);
            releaseAssignment.countDown();
            var results = submissions.stream().map(future -> {
                try { return future.get(15, TimeUnit.SECONDS); }
                catch (Exception error) { throw new IllegalStateException(error); }
            }).toList();
            assertThat(results).containsExactlyInAnyOrder(200, 409);
        } finally {
            releaseAssignment.countDown();
            org.mockito.Mockito.reset(fixedQrSpy);
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mall_order_line WHERE product_id = ?", Integer.class, product.id())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM local_card_key WHERE product_id = ? AND status='reserved'", Integer.class, product.id())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT stock FROM product WHERE id = ?", Integer.class, product.id())).isEqualTo(8);
        assertThat(jdbc.queryForList("SELECT stock FROM product_variant WHERE product_id = ?", Integer.class, product.id())).containsOnly(8);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mall_order o JOIN mall_order_line i ON i.order_number=o.number WHERE i.product_id=? AND o.payment_qr_id = ?", Integer.class, product.id(), qr)).isEqualTo(1);
        verify(upstream, times(0)).inventoryForOrder(any(), any(), any(), any());
        cleanLocalFirstFixture(product);
        jdbc.update("DELETE FROM payment_qr_attempt WHERE qr_id = ?", qr);
        jdbc.update("DELETE FROM shop_payment_qr WHERE id = ?", qr);
    }

    @Test
    void concurrentVariantsCannotReserveTheSameLastSharedCard() throws Exception {
        var first = new CreateProductRequest.VariantRequest(null, "月付 A", new BigDecimal("29.90"), 99, "",
                "标准质保", "", "local_pool", "card_secret", null, null, null, null);
        var second = new CreateProductRequest.VariantRequest(null, "月付 B", new BigDecimal("29.90"), 99, "",
                "标准质保", "", "local_pool", "card_secret", null, null, null, null);
        Product product = products.create("a", new CreateProductRequest("共享通用卡测试", null, null, false, "", "",
                List.of(first, second), "digital", "AI 会员", "标准质保", "使用说明", "local_pool"));
        jdbc.update("UPDATE product SET published = TRUE WHERE id = ?", product.id());
        importCards("{\"productId\":\"" + product.id() + "\",\"cards\":\"only-one-shared-card\"}")
                .andExpect(status().isOk());
        var body1 = (tools.jackson.databind.node.ObjectNode) json.readTree(order(product, "{}")).deepCopy();
        body1.put("variantId", product.variants().get(0).id());
        var body2 = (tools.jackson.databind.node.ObjectNode) json.readTree(order(product, "{}")).deepCopy();
        body2.put("variantId", product.variants().get(1).id());
        TestTransaction.flagForCommit();
        TestTransaction.end();
        try (var executor = Executors.newFixedThreadPool(2)) {
            var start = new CountDownLatch(1);
            var submissions = List.of(json.writeValueAsString(body1), json.writeValueAsString(body2)).stream()
                    .map(body -> executor.submit(() -> {
                        if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("placements did not start");
                        return place(body).andReturn().getResponse().getStatus();
                    })).toList();
            start.countDown();
            var results = submissions.stream().map(future -> {
                try { return future.get(15, TimeUnit.SECONDS); }
                catch (Exception error) { throw new IllegalStateException(error); }
            }).toList();
            assertThat(results).containsExactlyInAnyOrder(200, 409);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mall_order_line WHERE product_id = ?", Integer.class, product.id())).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM local_card_key WHERE product_id = ? AND status = 'reserved'", Integer.class, product.id())).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mall_order o JOIN mall_order_line i ON i.order_number = o.number WHERE i.product_id = ? AND o.legacy_qr_url IS NOT NULL", Integer.class, product.id())).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT stock FROM product WHERE id = ?", Integer.class, product.id())).isZero();
            assertThat(jdbc.queryForList("SELECT stock FROM product_variant WHERE product_id = ?", Integer.class, product.id())).containsOnly(0);
        }
        cleanLocalFirstFixture(product);
    }

    @Test
    void orderProbeFailsClosedAndIdempotentReplayDoesNotProbeAgain() throws Exception {
        var product = product("upstream_api", "card_secret", null);
        String request = order(product, "{}");
        TestTransaction.flagForCommit();
        TestTransaction.end();
        var failure = mock(AiviphaoClient.Failure.class);
        when(failure.rejected()).thenReturn(false);
        org.mockito.Mockito.doThrow(failure).when(upstream).inventoryForOrder(any(), any(), any(), any());
        try {
            place(request).andExpect(status().isConflict());
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mall_order_line WHERE product_id = ?", Integer.class, product.id())).isZero();

            org.mockito.Mockito.doAnswer(call -> {
                assertThat(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                return json.readTree("{\"count\":3}");
            }).when(upstream).inventoryForOrder(any(), any(), any(), any());
            String accepted = number(place(request));
            org.mockito.Mockito.doThrow(failure).when(upstream).inventoryForOrder(any(), any(), any(), any());
            assertThat(number(place(request))).isEqualTo(accepted);
            verify(upstream, times(2)).inventoryForOrder(any(), any(), any(), any());
        } finally {
            jdbc.update("DELETE FROM mall_order_line WHERE product_id = ?", product.id());
            jdbc.update("DELETE FROM mall_order WHERE shop_id = 'a' AND request_id = ?", UUID.fromString(JsonPath.read(request, "$.requestId")).toString());
            jdbc.update("DELETE FROM product_variant WHERE product_id = ?", product.id());
            jdbc.update("DELETE FROM product WHERE id = ?", product.id());
            TestTransaction.start();
        }
    }

    @Test
    void explicitUpstreamShortagePersistsZeroAndNeverAllocatesPayment() throws Exception {
        var product = product("upstream_api", "card_secret", null);
        String variant = product.variants().getFirst().id();
        when(upstream.inventoryForOrder(any(), any(), any(), any())).thenReturn(json.readTree("{\"count\":0}"));
        String request = order(product, "{}");
        TestTransaction.flagForCommit();
        TestTransaction.end();
        place(request).andExpect(status().isConflict());
        assertThat(jdbc.queryForObject("SELECT stock FROM product_variant WHERE id = ?", Integer.class, variant)).isZero();
        assertThat(jdbc.queryForObject("SELECT upstream_stock_snapshot FROM product_variant WHERE id = ?", Integer.class, variant)).isZero();
        assertThat(jdbc.queryForObject("SELECT upstream_stock_checked_at IS NOT NULL FROM product_variant WHERE id = ?", Boolean.class, variant)).isTrue();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mall_order_line WHERE product_id = ?", Integer.class, product.id())).isZero();
        verify(upstream, times(1)).inventoryForOrder(any(), any(), any(), any());
        cleanLocalFirstFixture(product);
    }

    @Test
    void latePositiveStockSampleCannotOverwriteNewerZeroAndRebindRejectsOldProbe() throws Exception {
        var product = product("upstream_api", "card_secret", null);
        String variant = product.variants().getFirst().id();
        String sku = jdbc.queryForObject("SELECT upstream_sku_json FROM product_variant WHERE id = ?", String.class, variant);
        long bindingGeneration = jdbc.queryForObject("SELECT upstream_binding_version FROM product_variant WHERE id = ?", Long.class, variant);
        Instant older = Instant.now().minusSeconds(10);
        Instant newer = Instant.now();
        TestTransaction.flagForCommit();
        TestTransaction.end();
        assertThat(digitalStore.syncUpstreamStock("a", product.id(), variant, "UP-CODE", "通用", sku, 0, newer)).isTrue();
        assertThat(digitalStore.syncUpstreamStock("a", product.id(), variant, "UP-CODE", "通用", sku, 4, older)).isFalse();
        assertThat(jdbc.queryForObject("SELECT stock FROM product_variant WHERE id = ?", Integer.class, variant)).isZero();
        var update = new CreateProductRequest.VariantRequest(variant, "月付", new BigDecimal("29.90"), 99, "",
                "标准质保", "特价", "upstream_api", "card_secret", "REBOUND-CODE", "通用", "{\"时长\":\"月付\"}", null);
        products.update("a", product.id(), new CreateProductRequest("数字商品测试", null, null, true, "", "", List.of(update),
                "digital", "AI 会员", "标准质保", "使用说明", "upstream_api"));
        assertThat(jdbc.queryForObject("SELECT upstream_stock_snapshot IS NULL FROM product_variant WHERE id = ?", Boolean.class, variant)).isTrue();
        var reboundBack = new CreateProductRequest.VariantRequest(variant, "月付", new BigDecimal("29.90"), 99, "",
                "标准质保", "特价", "upstream_api", "card_secret", "UP-CODE", "通用", sku, null);
        products.update("a", product.id(), new CreateProductRequest("数字商品测试", null, null, true, "", "", List.of(reboundBack),
                "digital", "AI 会员", "标准质保", "使用说明", "upstream_api"));
        assertThat(jdbc.queryForObject("SELECT upstream_binding_version FROM product_variant WHERE id = ?", Long.class, variant))
                .isGreaterThan(bindingGeneration);
        assertThat(digitalStore.syncUpstreamStock("a", product.id(), variant, "UP-CODE", "通用", sku, 4,
                Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS), bindingGeneration)).isFalse();
        cleanLocalFirstFixture(product);
    }

    @Test
    void productEditKeepsVariantIdentityButProtectsReservedCardsAndActiveOrders() throws Exception {
        var product = product("local_pool", "card_secret", null);
        String variant = product.variants().getFirst().id();
        String sku = jdbc.queryForObject("SELECT upstream_sku_json FROM product_variant WHERE id = ?", String.class, variant);
        var changedMode = new CreateProductRequest.VariantRequest(variant, "月付", new BigDecimal("29.90"), 99, "",
                "标准质保", "特价", "upstream_api", "card_secret", "UP-CODE", "通用", sku, null);
        importCards("{\"productId\":\"" + product.id() + "\",\"variantId\":\"" + variant + "\",\"cards\":\"protected-card\"}")
                .andExpect(status().isOk());
        assertThatThrownBy(() -> products.update("a", product.id(), new CreateProductRequest("数字商品测试", null, null,
                true, "", "", List.of(changedMode), "digital", "AI 会员", "标准质保", "使用说明", "local_pool")))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        assertThat(jdbc.queryForObject("SELECT id FROM product_variant WHERE product_id = ?", String.class, product.id())).isEqualTo(variant);
        jdbc.update("DELETE FROM local_card_key WHERE product_id = ?", product.id());
        importCards("{\"productId\":\"" + product.id() + "\",\"variantId\":\"" + variant + "\",\"cards\":\"reserved-card\"}")
                .andExpect(status().isOk());
        place(order(product, "{}")).andExpect(status().isOk());
        assertThatThrownBy(() -> products.update("a", product.id(), new CreateProductRequest("数字商品测试", null, null,
                true, "", "", List.of(changedMode), "digital", "AI 会员", "标准质保", "使用说明", "local_pool")))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
    }

    @Test
    void concurrentConfirmationsCannotReuseTheSameSharedCard() throws Exception {
        var product = product("local_then_upstream", "card_secret", null);
        when(upstream.availableFor("a")).thenReturn(false);
        importCards("""
                {"productId":"%s","cards":"only-one-shared-card"}
                """.formatted(product.id())).andExpect(status().isOk());
        String first = number(place(order(product, "{}")));
        place(order(product, "{}")).andExpect(status().isConflict());
        marked(first);
        TestTransaction.flagForCommit();
        TestTransaction.end();
        try (var executor = Executors.newFixedThreadPool(2)) {
            var start = new CountDownLatch(1);
            var submissions = List.of(first, first).stream().map(number -> executor.submit(() -> {
                if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("confirmations did not start");
                return merchantAction(number, "confirm-and-deliver", "{}").andReturn().getResponse().getStatus();
            })).toList();
            start.countDown();
            for (var submission : submissions) assertThat(submission.get(15, TimeUnit.SECONDS)).isIn(200, 409);
            assertThat(submissions.stream().map(java.util.concurrent.Future::resultNow).toList())
                    .containsExactlyInAnyOrder(200, 409);
            assertThat(jdbc.queryForObject("SELECT status FROM mall_order WHERE number = ?", String.class, first))
                    .isEqualTo("delivered");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM local_card_key WHERE product_id = ? AND status = 'sold'",
                    Integer.class, product.id())).isEqualTo(1);
            verify(upstream, times(0)).trade(any());
        } finally {
            cleanLocalFirstFixture(product, first);
        }
    }

    private void cleanLocalFirstFixture(Product product, String... numbers) {
        for (String number : numbers) {
            jdbc.update("DELETE FROM monitor_notification WHERE shop_id = 'a' AND route = ?", "digital/orders/" + number);
            jdbc.update("DELETE FROM fulfillment_exception_case WHERE order_number = ?", number);
            jdbc.update("DELETE FROM mall_order_line WHERE order_number = ?", number);
            jdbc.update("DELETE FROM mall_order WHERE number = ?", number);
        }
        jdbc.update("DELETE FROM local_card_key WHERE product_id = ?", product.id());
        jdbc.update("DELETE FROM product_variant WHERE product_id = ?", product.id());
        jdbc.update("DELETE FROM product WHERE id = ?", product.id());
    }

    @Test
    void localFirstParticipatesInMonitoringWithoutReplacingMerchantStock() {
        var product = product("local_then_upstream", "card_secret", null);
        String variant = product.variants().getFirst().id();
        when(upstream.availableFor("a")).thenReturn(true);
        when(upstream.connect()).thenReturn(new AiviphaoClient.Balance("Fixture", 30000L));
        when(upstream.inventory(any(), any(), any())).thenReturn(json.readTree("{\"count\":0}"));
        monitor.run("a", true);
        assertThat(jdbc.queryForObject("SELECT stock FROM monitor_inventory WHERE variant_id = ?", Integer.class, variant))
                .isZero();
        assertThat(jdbc.queryForObject("SELECT stock FROM product_variant WHERE id = ?", Integer.class, variant)).isZero();
        assertThat(monitor.overview("a").alerts()).extracting(MonitorAlerts.Alert::title).contains("本地卡密余量不足");
    }

    @Test
    void newCardVariantDefaultsToLocalFirstAndRechargeDefaultsToUpstream() {
        var card = product(null, "card_secret", null, null);
        assertThat(card.deliveryMode()).isEqualTo("local_then_upstream");
        assertThat(card.variants().getFirst().deliveryMode()).isEqualTo("local_then_upstream");
        var recharge = product(null, "direct_recharge", """
                [{"name":"email","label":"邮箱","required":true}]
                """);
        assertThat(recharge.variants().getFirst().deliveryMode()).isEqualTo("upstream_api");
    }

    @Test
    void registeredBuyerCanReadTheirDigitalOrderWithoutGuestCredential() throws Exception {
        String buyer = "buyer-" + UUID.randomUUID().toString().substring(0, 12);
        String other = "buyer-" + UUID.randomUUID().toString().substring(0, 12);
        accounts.register(buyer, "测试买家", "local-fixture-password");
        accounts.register(other, "测试顾客", "local-fixture-password");
        var buyerSession = user(accounts.loadUserByUsername(buyer));
        var otherSession = user(accounts.loadUserByUsername(other));
        var product = product("manual", "card_secret", null);
        String number = number(mvc.perform(post("/api/customer/digital-orders").with(buyerSession).with(csrf().asHeader())
                .contentType(MediaType.APPLICATION_JSON).content(order(product, "{}"))));
        mvc.perform(get("/api/customer/digital-orders").with(buyerSession))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].number").value(number));
        mvc.perform(get("/api/customer/digital-orders/{number}", number).with(otherSession)).andExpect(status().isNotFound());
        mvc.perform(get(PUBLIC + "/{number}", number).header(TOKEN_HEADER, TOKEN)).andExpect(status().isNotFound());
        mvc.perform(post("/api/customer/orders/{number}/mark-paid", number).with(buyerSession).with(csrf().asHeader()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("paid_pending_confirm"));
    }

    @Test
    void claimRequiresCustomerAndCsrfAndPreservesDeliveredOrderWhileRevokingGuestAccess() throws Exception {
        String buyer = "claim-" + UUID.randomUUID().toString().substring(0, 12);
        String other = "claim-" + UUID.randomUUID().toString().substring(0, 12);
        accounts.register(buyer, "合成认领顾客", "synthetic-password-42");
        accounts.register(other, "合成其他顾客", "synthetic-password-42");
        var buyerSession = user(accounts.loadUserByUsername(buyer));
        var otherSession = user(accounts.loadUserByUsername(other));
        var product = product("manual", "card_secret", null);
        String body = order(product, "{}");
        String number = number(place(body));
        jdbc.update("""
                UPDATE mall_order SET status='delivered', buyer_marked_paid_at=CURRENT_TIMESTAMP(6),
                    confirmed_paid_at=CURRENT_TIMESTAMP(6), delivered_at=CURRENT_TIMESTAMP(6),
                    delivery_secret='synthetic-claim-secret', delivery_note='synthetic delivery note'
                WHERE number=?
                """, number);
        String hashBefore = jdbc.queryForObject("SELECT guest_query_token_hash FROM mall_order WHERE number=?", String.class, number);
        String statusBefore = jdbc.queryForObject("SELECT status FROM mall_order WHERE number=?", String.class, number);

        mvc.perform(post("/api/customer/digital-orders/claim").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"orderNumber\":\"" + number + "\",\"guestQueryToken\":\"" + TOKEN + "\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/customer/digital-orders/claim").with(csrf().asHeader()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"orderNumber\":\"" + number + "\",\"guestQueryToken\":\"" + TOKEN + "\"}"))
                .andExpect(status().isUnauthorized());

        var wrong = mvc.perform(post("/api/customer/digital-orders/claim").with(otherSession).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"orderNumber\":\"" + number + "\",\"guestQueryToken\":\"" + "B".repeat(43) + "\"}"))
                .andExpect(status().isNotFound()).andReturn().getResponse().getContentAsString();
        mvc.perform(post("/api/customer/digital-orders/claim").with(buyerSession).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"orderNumber\":\"" + number + "\",\"guestQueryToken\":\"" + TOKEN + "\"}"))
                .andExpect(status().isNoContent()).andExpect(content().string(""));
        // The owning customer can retry idempotently with the original proof.
        mvc.perform(post("/api/customer/digital-orders/claim").with(buyerSession).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"orderNumber\":\"" + number + "\",\"guestQueryToken\":\"" + TOKEN + "\"}"))
                .andExpect(status().isNoContent());
        var crossCustomer = mvc.perform(post("/api/customer/digital-orders/claim").with(otherSession).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"orderNumber\":\"" + number + "\",\"guestQueryToken\":\"" + TOKEN + "\"}"))
                .andExpect(status().isNotFound()).andReturn().getResponse().getContentAsString();
        assertThat(crossCustomer).isEqualTo(wrong);
        assertThat(jdbc.queryForObject("SELECT customer_id FROM mall_order WHERE number=?", String.class, number))
                .isEqualTo(accounts.loadUserByUsername(buyer).getUsername());
        assertThat(jdbc.queryForObject("SELECT guest_query_token_hash FROM mall_order WHERE number=?", String.class, number)).isEqualTo(hashBefore);
        assertThat(jdbc.queryForObject("SELECT status FROM mall_order WHERE number=?", String.class, number)).isEqualTo(statusBefore);
        assertThat(jdbc.queryForObject("SELECT delivery_secret FROM mall_order WHERE number=?", String.class, number)).isEqualTo("synthetic-claim-secret");
        mvc.perform(get(PUBLIC + "/{number}", number).header(TOKEN_HEADER, TOKEN)).andExpect(status().isNotFound());
        mvc.perform(post(PUBLIC).with(guestIp()).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isConflict()).andExpect(result -> assertThat(result.getResponse().getContentAsString())
                        .doesNotContain("synthetic-claim-secret", TOKEN, "guest_query_token_hash", "customer_id"));
        mvc.perform(get("/api/customer/digital-orders/{number}", number).with(buyerSession))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("delivered"))
                .andExpect(jsonPath("$.deliverySecret").value("synthetic-claim-secret"));
    }

    @Test
    void simultaneousClaimsByTheSameCustomerAreIdempotent() throws Exception {
        String buyer = "claim-race-" + UUID.randomUUID().toString().substring(0, 8);
        accounts.register(buyer, "并发认领顾客", "synthetic-password-42");
        var product = product("manual", "card_secret", null);
        String number = number(place(order(product, "{}")));
        TestTransaction.flagForCommit();
        TestTransaction.end();
        try (var workers = Executors.newFixedThreadPool(2)) {
            var ready = new CountDownLatch(2);
            var start = new CountDownLatch(1);
            var tasks = List.of(1, 2).stream().map(ignored -> workers.submit(() -> {
                ready.countDown();
                if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("claim workers did not start");
                return mvc.perform(post("/api/customer/digital-orders/claim")
                                .with(user(accounts.loadUserByUsername(buyer))).with(csrf().asHeader())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"orderNumber\":\"" + number + "\",\"guestQueryToken\":\"" + TOKEN + "\"}"))
                        .andReturn().getResponse().getStatus();
            })).toList();
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(new int[]{tasks.get(0).get(15, TimeUnit.SECONDS), tasks.get(1).get(15, TimeUnit.SECONDS)})
                    .containsExactlyInAnyOrder(204, 204);
        } finally {
            jdbc.update("DELETE FROM mall_order_line WHERE order_number=?", number);
            jdbc.update("DELETE FROM mall_order WHERE number=?", number);
            jdbc.update("DELETE FROM product_variant WHERE product_id=?", product.id());
            jdbc.update("DELETE FROM product WHERE id=?", product.id());
            jdbc.update("DELETE FROM customer_account_access WHERE customer_id IN (SELECT id FROM customer_account WHERE username=?)", buyer);
            jdbc.update("DELETE FROM customer_account WHERE username=?", buyer);
        }
    }

    @Test
    void claimRejectsRequestIdAlreadyUsedByTheSameCustomerForAPhysicalOrder() throws Exception {
        String buyer = "claim-cross-" + UUID.randomUUID().toString().substring(0, 8);
        accounts.register(buyer, "跨类型请求顾客", "synthetic-password-42");
        var buyerSession = user(accounts.loadUserByUsername(buyer));
        var digital = product("manual", "card_secret", null);
        String guestBody = order(digital, "{}");
        String requestId = JsonPath.read(guestBody, "$.requestId");
        String number = number(place(guestBody));
        var physical = products.create("a", new CreateProductRequest("合成实物订单商品", new BigDecimal("5.00"), 5, true, "", ""));
        mvc.perform(post("/api/customer/orders").with(buyerSession).with(csrf().asHeader()).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"requestId":"%s","shopId":"a","productId":"%s","variantId":null,"quantity":1,
                                 "confirmedPrice":500,"recipient":"合成收件人","phone":"13800000000","address":"合成地址"}
                                """.formatted(requestId, physical.id())))
                .andExpect(status().isOk());
        mvc.perform(post("/api/customer/digital-orders/claim").with(buyerSession).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"orderNumber\":\"" + number + "\",\"guestQueryToken\":\"" + TOKEN + "\"}"))
                .andExpect(status().isConflict());
        assertThat(jdbc.queryForObject("SELECT customer_id FROM mall_order WHERE number=?", String.class, number)).isNull();
    }

    @Test
    void unauthorizedGuestAccessIsIndistinguishableAndBuyerPayloadExcludesInternalFields() throws Exception {
        var product = product("manual", "card_secret", null);
        String number = number(place(order(product, "{}")));
        for (String target : List.of(number, UUID.randomUUID().toString())) {
            for (String token : List.of("", "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBA")) {
                var getRequest = get(PUBLIC + "/{number}", target);
                var markRequest = post(PUBLIC + "/{number}/mark-paid", target);
                if (!token.isEmpty()) {
                    getRequest.header(TOKEN_HEADER, token);
                    markRequest.header(TOKEN_HEADER, token);
                }
                mvc.perform(getRequest).andExpect(status().isNotFound())
                        .andExpect(jsonPath("$.detail").value("找不到订单或订单不可访问"));
                mvc.perform(markRequest).andExpect(status().isNotFound())
                        .andExpect(jsonPath("$.detail").value("找不到订单或订单不可访问"));
            }
        }
        assertThat(jdbc.queryForObject("SELECT guest_query_token_hash FROM mall_order WHERE number = ?", String.class, number))
                .isEqualTo(java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(new byte[32])));
        mvc.perform(get(PUBLIC + "/{number}", number).header(TOKEN_HEADER, TOKEN))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.deliverySecret").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.upstreamTradeNo").doesNotHaveJsonPath())
                .andExpect(jsonPath("$.upstreamCostCents").doesNotHaveJsonPath())
                .andExpect(jsonPath("$.verificationNote").doesNotHaveJsonPath())
                .andExpect(jsonPath("$.guestQueryToken").doesNotHaveJsonPath());
        marked(number);
        marked(number);
        assertThat(events.stream(MerchantNotifyService.PaymentMarked.class)).singleElement()
                .satisfies(event -> assertThat(event.number()).isEqualTo(number));
    }

    @Test
    void rejectsWebhookAddressesAndUntrustedCheckoutFields() throws Exception {
        for (String address : List.of("http://127.0.0.1:8818", "http://169.254.169.254",
                "https://example.test/hook", "https://open.feishu.cn.example.test/hook")) {
            mvc.perform(put("/api/merchant/payment-settings").with(merchant("a")).with(csrf().asHeader())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"notifyWebhookUrl\":\"" + address + "\"}"))
                    .andExpect(status().isBadRequest());
        }
        var product = product("manual", "card_secret", null);
        String request = order(product, "{}");
        place(request.replace("\"confirmedPrice\":2990", "\"confirmedPrice\":1")).andExpect(status().isConflict());
        place(request.replace("\"confirmedPrice\":2990", "\"confirmedPrice\":2990,\"paid\":true"))
                .andExpect(status().isBadRequest());
        assertThat(jdbc.queryForObject("SELECT stock FROM product WHERE id = ?", Integer.class, product.id())).isEqualTo(4);
    }

    @Test
    void otherShopCannotFulfillAnOrderOrDeleteItsCard() throws Exception {
        var product = product("local_pool", "card_secret", null);
        importCards("{\"productId\":\"" + product.id() + "\",\"cards\":\"test-isolation-card\"}").andExpect(status().isOk());
        String number = number(place(order(product, "{}")));
        marked(number);
        String card = jdbc.queryForObject("SELECT id FROM local_card_key WHERE product_id = ?", String.class, product.id());
        mvc.perform(post("/api/merchant/orders/{number}/confirm-and-deliver", number)
                        .with(merchant("b")).with(csrf().asHeader()).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isNotFound());
        mvc.perform(delete("/api/merchant/card-keys/{id}", card).with(merchant("b")).header("X-Expected-Tenant", "b").with(csrf().asHeader()))
                .andExpect(status().isNotFound());
        assertThat(jdbc.queryForObject("SELECT status FROM local_card_key WHERE id = ?", String.class, card)).isEqualTo("reserved");
    }

    @Test
    void cancellationAndScheduledExpiryRestoreStockExactlyOnce() throws Exception {
        var product = product("manual", "card_secret", null);
        String cancelled = number(place(order(product, "{}")));
        String expired = number(place(order(product, "{}")));
        marked(cancelled);
        mvc.perform(post("/api/merchant/digital-orders/{number}/cancel", cancelled).with(merchant("a")).with(csrf().asHeader()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("cancelled"));
        jdbc.update("UPDATE mall_order SET created_at = TIMESTAMPADD(MINUTE, -31, CURRENT_TIMESTAMP(6)) WHERE number = ?", expired);
        mvc.perform(get(PUBLIC + "/{number}", expired).header(TOKEN_HEADER, TOKEN))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("unpaid"))
                .andExpect(jsonPath("$.paymentExpiresAt").isString()).andExpect(jsonPath("$.qrUrl").doesNotExist());
        scheduler.expireUnpaid();
        scheduler.expireUnpaid();
        mvc.perform(get(PUBLIC + "/{number}", expired).header(TOKEN_HEADER, TOKEN))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("cancelled"));
        assertThat(jdbc.queryForObject("SELECT stock FROM product WHERE id = ?", Integer.class, product.id())).isEqualTo(4);
        assertThat(jdbc.queryForObject("SELECT stock FROM product_variant WHERE id = ?", Integer.class, product.variants().getFirst().id())).isEqualTo(4);
    }

    @Test
    void fixedQrRequiresVerificationMatchesPriceAndNeverReusesReceipt() throws Exception {
        var product = product("manual", "card_secret", null);
        String first = createFixedQr("测试主码", 2990);
        String backup = createFixedQr("测试备用码", 2990);
        String other = createFixedQr("其他金额", 4990);
        verifyQr(first);
        verifyQr(backup);
        verifyQr(other);
        place(order(product, "{}").replace("\"quantity\":1", "\"quantity\":2")).andExpect(status().isBadRequest());
        String body = order(product, "{}");
        String one = number(place(body).andExpect(jsonPath("$.paymentQrId").isString()));
        String selected = jdbc.queryForObject("SELECT payment_qr_id FROM mall_order WHERE number = ?", String.class, one);
        place(body).andExpect(jsonPath("$.paymentQrId").value(selected));
        String two = number(place(order(product, "{}")));
        assertThat(jdbc.queryForObject("SELECT payment_qr_id FROM mall_order WHERE number = ?", String.class, two))
                .isNotEqualTo(selected).isIn(first, backup);
        String replacement = selected.equals(first) ? backup : first;
        String path = PUBLIC + "/{number}/switch-payment-qr";
        String switchInput = "{\"qrId\":\"" + selected + "\",\"noDebit\":true}";
        mvc.perform(post(path, one).contentType(MediaType.APPLICATION_JSON).content(switchInput))
                .andExpect(status().isNotFound());
        mvc.perform(post(path, one).with(guestIp()).header(TOKEN_HEADER, TOKEN)
                        .contentType(MediaType.APPLICATION_JSON).content(switchInput))
                .andExpect(status().isOk()).andExpect(jsonPath("$.paymentQrId").value(replacement));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM payment_qr_attempt WHERE order_number = ?", Integer.class, one))
                .isEqualTo(2);

        marked(one);
        marked(two);
        var arrived = java.time.LocalDateTime.now(PaymentReceipts.RECEIPT_ZONE).withNano(0);
        assertThat(events.stream(MerchantNotifyService.PaymentMarked.class))
                .anyMatch(event -> event.number().equals(one) && event.description().contains("买家报付款时间（北京时间）"));
        String command = """
                {"mode":"manual","manualSecret":"synthetic-card","payment":{
                  "receivedAt":"%s","receivedCents":2990,"qrId":"%s"}}
                """.formatted(arrived, replacement);
        merchantAction(one, "confirm-and-deliver", command.replace("2990", "2900")).andExpect(status().isBadRequest());
        merchantAction(one, "confirm-and-deliver", command).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("delivered"));
        merchantAction(two, "confirm-and-deliver", command).andExpect(status().isConflict());
        var extra = mvc.perform(post("/api/merchant/digital-orders/{number}/late-payment", one)
                        .with(merchant("a")).with(csrf().asHeader()).contentType(MediaType.APPLICATION_JSON).content("""
                            {"qrId":"%s","receivedAt":"%s","receivedCents":2990,"payerLabel":"**涛"}
                            """.formatted(selected, arrived.plusSeconds(1))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.receipts[1].extraPayment").value(true))
                .andExpect(jsonPath("$.receipts[1].outcome").value("late")).andReturn().getResponse();
        String key = JsonPath.read(extra.getContentAsString(StandardCharsets.UTF_8), "$.receipts[1].receiptKey");
        mvc.perform(post("/api/merchant/digital-orders/{number}/late-refund", one)
                        .with(merchant("a")).with(csrf().asHeader()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"receiptKey\":\"" + key + "\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.receipts[1].outcome").value("refunded"));
        mvc.perform(get(PUBLIC + "/{number}", one).with(guestIp()).header(TOKEN_HEADER, TOKEN))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("delivered"))
                .andExpect(jsonPath("$.deliverySecret").value("synthetic-card"));
    }

    @Test
    void fixedQrDebitReportBlocksSwitchAndClosedOrderKeepsLatePaymentRecord() throws Exception {
        var product = product("manual", "card_secret", null);
        String first = createFixedQr("测试码", 2990);
        verifyQr(first);
        String number = number(place(order(product, "{}")));
        for (int i = 0; i < 2; i++) {
            mvc.perform(post(PUBLIC + "/{number}/payment-issue", number).with(guestIp()).header(TOKEN_HEADER, TOKEN)
                            .contentType(MediaType.APPLICATION_JSON).content("""
                                {"qrId":"%s","reason":"debited"}
                                """.formatted(first)))
                    .andExpect(status().isNoContent());
        }
        mvc.perform(get(PUBLIC + "/{number}", number).with(guestIp()).header(TOKEN_HEADER, TOKEN))
                .andExpect(status().isOk()).andExpect(jsonPath("$.paymentReviewRequired").value(true))
                .andExpect(jsonPath("$.qrUrl").doesNotExist());
        assertThat(jdbc.queryForObject("SELECT reports FROM payment_qr_report WHERE order_number = ?",
                Integer.class, number)).isEqualTo(2);
        mvc.perform(post("/api/merchant/digital-orders/{number}/cancel", number).with(merchant("a")).with(csrf().asHeader()))
                .andExpect(status().isOk());
        var received = mvc.perform(post("/api/merchant/digital-orders/{number}/late-payment", number).with(merchant("a")).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content("""
                            {"qrId":"%s","receivedAt":"%s","receivedCents":2990}
                            """.formatted(first, java.time.LocalDateTime.now(PaymentReceipts.RECEIPT_ZONE).withNano(0))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.receipts[0].outcome").value("late"))
                .andExpect(jsonPath("$.receipts[0].extraPayment").value(false)).andReturn().getResponse();
        String key = JsonPath.read(received.getContentAsString(StandardCharsets.UTF_8), "$.receipts[0].receiptKey");
        mvc.perform(post("/api/merchant/digital-orders/{number}/late-refund", number).with(merchant("a")).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content("""
                            {"receiptKey":"%s","refundReference":"refund-1"}
                            """.formatted(key)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.receipts[0].outcome").value("refunded"));
    }

    @Test
    void scheduledImageCheckRemovesDamagedCodeAndKeepsHealthyBackup() throws Exception {
        var product = product("manual", "card_secret", null);
        String damaged = createFixedQr("待损坏主码", 2990);
        String backup = createFixedQr("正常备用码", 2990);
        verifyQr(damaged);
        verifyQr(backup);
        jdbc.update("UPDATE shop_payment_qr SET image_url = 'damaged' WHERE id = ?", damaged);
        paymentQr.checkImages();
        assertThat(paymentQr.list("a")).filteredOn(code -> code.id().equals(damaged)).singleElement().satisfies(code -> assertThat(code.imageOk()).isFalse());
        assertThat(paymentQr.list("a")).filteredOn(code -> code.id().equals(backup)).singleElement().satisfies(code -> assertThat(code.imageOk()).isTrue());
        place(order(product, "{}")).andExpect(status().isOk()).andExpect(jsonPath("$.paymentQrId").value(backup));
    }

    @Test
    void receiptProofIsOptionalPrivateAndCannotBeReused() throws Exception {
        var product = product("manual", "card_secret", null);
        String code = createFixedQr("核款截图测试码", 2990);
        verifyQr(code);
        String first = number(place(order(product, "{}")));
        String second = number(place(order(product, "{}")));
        String image = codeImage();
        String endpoint = "/api/merchant/digital-orders/{number}/parse-receipt-image";
        String input = "{\"imageUrl\":\"" + image + "\"}";
        mvc.perform(post(endpoint, first).with(merchant("b")).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content(input))
                .andExpect(status().isNotFound());
        mvc.perform(post(endpoint, first).with(merchant("a")).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content(input))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.duplicateProof").value(false));
        marked(first);
        marked(second);
        var arrival = java.time.LocalDateTime.now(PaymentReceipts.RECEIPT_ZONE).withNano(0);
        String command = """
                {"mode":"manual","manualSecret":"test-proof-card","payment":{
                  "receivedAt":"%s","receivedCents":2990,"qrId":"%s","proofImageUrl":"%s"}}
                """.formatted(arrival, code, image);
        merchantAction(first, "confirm-and-deliver", command).andExpect(status().isOk());
        var review = mvc.perform(get("/api/merchant/digital-orders/{number}/payment-review", first).with(merchant("a")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.receipts[0].hasProof").value(true))
                .andExpect(jsonPath("$.receipts[0].proofImageUrl").doesNotExist()).andReturn().getResponse();
        String key = JsonPath.read(review.getContentAsString(StandardCharsets.UTF_8), "$.receipts[0].receiptKey");
        String proofPath = "/api/merchant/digital-orders/{number}/receipts/{key}/proof";
        mvc.perform(get(proofPath, first, key).with(merchant("b"))).andExpect(status().isNotFound());
        mvc.perform(get(proofPath, second, key).with(merchant("a"))).andExpect(status().isNotFound());
        mvc.perform(get(proofPath, first, key).with(merchant("a"))).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store")).andExpect(jsonPath("$.imageUrl").value(image));
        mvc.perform(post(endpoint, second).with(merchant("a")).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content(input))
                .andExpect(status().isOk()).andExpect(jsonPath("$.duplicateProof").value(true));
        merchantAction(second, "confirm-and-deliver", command.replace(arrival.toString(), arrival.plusSeconds(1).toString())
                        .replace("image/png", "IMAGE/PNG"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.detail").value("这张收款截图已登记，请换用单笔账单截图"));
    }

    @Test
    void firstMerchantReadAndRefundMaintainBuyerProgressAndRestoreStockOnce() throws Exception {
        var product = product("manual", "card_secret", null);
        String code = createFixedQr("退款留证测试码", 2990);
        verifyQr(code);
        String order = number(place(order(product, "{}")));
        marked(order);
        String detail = "/api/merchant/digital-orders/{number}";
        mvc.perform(get(detail, order).with(merchant("b"))).andExpect(status().isNotFound());
        mvc.perform(get(PUBLIC + "/{number}", order).with(guestIp()).header(TOKEN_HEADER, TOKEN))
                .andExpect(status().isOk()).andExpect(jsonPath("$.merchantViewedAt").doesNotExist());
        mvc.perform(get(detail, order).with(merchant("a"))).andExpect(status().isOk());
        var firstRead = jdbc.queryForObject("SELECT merchant_viewed_at FROM mall_order WHERE number = ?", java.sql.Timestamp.class, order);
        assertThat(firstRead).isNotNull();
        mvc.perform(get(detail, order).with(merchant("a"))).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT merchant_viewed_at FROM mall_order WHERE number = ?", java.sql.Timestamp.class, order))
                .isEqualTo(firstRead);
        mvc.perform(get(PUBLIC + "/{number}", order).with(guestIp()).header(TOKEN_HEADER, TOKEN))
                .andExpect(status().isOk()).andExpect(jsonPath("$.merchantViewedAt").isString())
                .andExpect(jsonPath("$.upstreamTradeNo").doesNotHaveJsonPath());
        refundAction(order, "start-refund", "{}", "b").andExpect(status().isNotFound());
        refundAction(order, "start-refund", "{}", "a").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("refund_pending"));
        merchantAction(order, "confirm-and-deliver", "{\"mode\":\"manual\",\"manualSecret\":\"should-not-deliver\"}")
                .andExpect(status().isConflict());
        refundAction(order, "refund-and-cancel", "{\"refunded\":true,\"reason\":\"仅填写说明\"}", "a")
                .andExpect(status().isBadRequest());

        var now = LocalDateTime.now(PaymentReceipts.RECEIPT_ZONE).withNano(0);
        String reason = "已按原付款渠道退回。".repeat(12);
        String refund = """
                {"reason":"%s","refunded":true,"refundCents":2990,"refundedAt":"%s","refundReference":"refund-test",
                 "payment":{"qrId":"%s","receivedAt":"%s","receivedCents":2990,"proofImageUrl":"%s"}}
                """.formatted(reason, now, code, now, codeImage());
        refundAction(order, "refund-and-cancel", refund.replace("\"refundCents\":2990", "\"refundCents\":100"), "a")
                .andExpect(status().isBadRequest());
        for (int attempt = 0; attempt < 2; attempt++) {
            refundAction(order, "refund-and-cancel", refund, "a").andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("cancelled")).andExpect(jsonPath("$.closeKind").value("refunded"));
        }
        mvc.perform(get(PUBLIC + "/{number}", order).with(guestIp()).header(TOKEN_HEADER, TOKEN))
                .andExpect(status().isOk()).andExpect(jsonPath("$.closedAt").isString()).andExpect(jsonPath("$.cancelReason").doesNotHaveJsonPath())
                .andExpect(jsonPath("$.refundReference").doesNotHaveJsonPath()).andExpect(jsonPath("$.deliverySecret").doesNotExist());
        assertThat(jdbc.queryForObject("SELECT outcome FROM payment_receipt WHERE order_number = ?", String.class, order)).isEqualTo("refunded");
        assertThat(jdbc.queryForObject("SELECT refund_reference FROM payment_receipt WHERE order_number = ?", String.class, order)).isEqualTo("refund-test");
        assertThat(jdbc.queryForObject("SELECT stock FROM product WHERE id = ?", Integer.class, product.id())).isEqualTo(4);
    }

    @Test
    void refundLockProtectsUnresolvedUpstreamAndResumesOriginalStatus() throws Exception {
        var product = product("upstream_api", "card_secret", null);
        String order = number(place(order(product, "{}")));
        marked(order);
        for (String unsafe : List.of("fulfilling", "reconcile_required", "delivering", "delivered")) {
            jdbc.update("UPDATE mall_order SET status = ?, delivery_mode = 'upstream_api' WHERE number = ?", unsafe, order);
            refundAction(order, "start-refund", "{}", "a").andExpect(status().isConflict());
        }
        jdbc.update("""
                UPDATE mall_order SET status = 'fulfill_failed', upstream_request_no = '012345678901234567',
                    upstream_status = 'refunded' WHERE number = ?
                """, order);
        refundAction(order, "start-refund", "{}", "a").andExpect(status().isOk())
                .andExpect(jsonPath("$.refundPreviousStatus").value("fulfill_failed"));
        refundAction(order, "resume-after-refund", "{}", "a").andExpect(status().isBadRequest());
        refundAction(order, "resume-after-refund", "{\"noRefund\":true}", "a").andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("fulfill_failed"));

        var now = LocalDateTime.now(PaymentReceipts.RECEIPT_ZONE).withNano(0);
        jdbc.update("""
                INSERT INTO payment_receipt (channel, transaction_no, order_number, received_cents, recorded_by, outcome, received_at)
                VALUES ('wechat_qr', 'existing-confirmed-payment', ?, 2990, 'merchant-a', 'confirmed', ?)
                """, order, now);
        refundAction(order, "start-refund", "{}", "a").andExpect(status().isOk());
        refundAction(order, "refund-and-cancel", """
                {"reason":"上游已退款，现已原路退回买家款项","refunded":true,"refundCents":2990,"refundedAt":"%s","refundReference":"BUYER-REFUND-TEST"}
                """.formatted(now), "a").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("cancelled"));
        assertThat(jdbc.queryForObject("SELECT outcome FROM payment_receipt WHERE order_number = ?", String.class, order)).isEqualTo("refunded");
        assertThat(jdbc.queryForObject("SELECT stock FROM product WHERE id = ?", Integer.class, product.id())).isEqualTo(4);
    }

    @Test
    void upstreamStockCannotRestoreUnitsHeldByRefundOrCreateStockOnClosure() throws Exception {
        var product = product("upstream_api", "card_secret", null);
        String order = number(place(order(product, "{}")));
        marked(order);
        refundAction(order, "start-refund", "{}", "a").andExpect(status().isOk());
        String variant = product.variants().getFirst().id();
        String sku = jdbc.queryForObject("SELECT upstream_sku_json FROM product_variant WHERE id = ?", String.class, variant);
        TestTransaction.flagForCommit();
        TestTransaction.end();
        assertThat(digitalStore.syncUpstreamStock("a", product.id(), variant, "UP-CODE", "通用", sku, 1)).isTrue();
        assertThat(jdbc.queryForObject("SELECT stock FROM product_variant WHERE id = ?", Integer.class, variant)).isZero();
        assertThat(digitalStore.syncUpstreamStock("a", product.id(), variant, "UP-CODE", "通用", sku, 0)).isTrue();
        var now = LocalDateTime.now(PaymentReceipts.RECEIPT_ZONE).withNano(0);
        refundAction(order, "refund-and-cancel", """
                {"reason":"已原路退款","refunded":true,"refundCents":2990,"refundedAt":"%s","refundReference":"STOCK-REFUND-TEST",
                 "payment":{"receivedAt":"%s","receivedCents":2990}}
                """.formatted(now, now), "a").andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT stock FROM product_variant WHERE id = ?", Integer.class, variant)).isZero();
        assertThat(digitalStore.syncUpstreamStock("a", product.id(), variant, "UP-CODE", "通用", sku, 1)).isTrue();
        assertThat(jdbc.queryForObject("SELECT stock FROM product WHERE id = ?", Integer.class, product.id())).isEqualTo(1);
        cleanLocalFirstFixture(product, order);
    }

    @Test
    void closingConsumedUpstreamOrderKeepsItsReservationUntilTheStockSampleCatchesUp() throws Exception {
        var product = product("upstream_api", "card_secret", null);
        when(upstream.inventoryForOrder(any(), any(), any(), any())).thenReturn(json.readTree("{\"count\":4}"));
        String number = number(place(order(product, "{}")));
        String variant = product.variants().getFirst().id();
        jdbc.update("UPDATE mall_order SET status='delivering', upstream_trade_no='fixture-trade', stock_reserve_state='consumed_upstream' WHERE number=?", number);
        var active = digitalStore.lock("a", number);
        digitalStore.cancel(active, "merchant_cancelled", "close after upstream accepted");
        assertThat(jdbc.queryForObject("SELECT stock_reserve_state FROM mall_order WHERE number = ?", String.class, number))
                .isEqualTo("consumed_upstream");
        assertThat(jdbc.queryForObject("SELECT stock FROM product_variant WHERE id = ?", Integer.class, variant)).isEqualTo(3);
        String sku = jdbc.queryForObject("SELECT upstream_sku_json FROM product_variant WHERE id = ?", String.class, variant);
        assertThat(digitalStore.syncUpstreamStock("a", product.id(), variant, "UP-CODE", "通用", sku, 3)).isTrue();
        assertThat(jdbc.queryForObject("SELECT stock FROM product_variant WHERE id = ?", Integer.class, variant)).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT stock_reserve_state FROM mall_order WHERE number = ?", String.class, number))
                .isEqualTo("consumed_upstream");
    }

    @Test
    void upstreamRefreshAndCloseRaceCompletesWithOrderThenProductLocking() throws Exception {
        var product = product("upstream_api", "card_secret", null);
        when(upstream.inventoryForOrder(any(), any(), any(), any())).thenReturn(json.readTree("{\"count\":4}"));
        String number = number(place(order(product, "{}")));
        jdbc.update("UPDATE mall_order SET status='delivering', upstream_trade_no='fixture-trade', stock_reserve_state='consumed_upstream' WHERE number=?", number);
        String variant = product.variants().getFirst().id();
        String sku = jdbc.queryForObject("SELECT upstream_sku_json FROM product_variant WHERE id = ?", String.class, variant);
        TestTransaction.flagForCommit();
        TestTransaction.end();
        var tx = new TransactionTemplate(transactions);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        var orderLocked = new CountDownLatch(1);
        var releaseClose = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var close = executor.submit(() -> tx.executeWithoutResult(status -> {
                var row = digitalStore.lock("a", number);
                orderLocked.countDown();
                try {
                    if (!releaseClose.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("close gate timed out");
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(error);
                }
                digitalStore.cancel(row, "merchant_cancelled", "race close");
            }));
            assertThat(orderLocked.await(5, TimeUnit.SECONDS)).isTrue();
            var refresh = executor.submit(() -> digitalStore.syncUpstreamStock("a", product.id(), variant,
                    "UP-CODE", "通用", sku, 3, Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS)));
            assertThat(refresh.get(10, TimeUnit.SECONDS)).isTrue();
            releaseClose.countDown();
            close.get(10, TimeUnit.SECONDS);
        } finally {
            releaseClose.countDown();
        }
        assertThat(jdbc.queryForObject("SELECT status FROM mall_order WHERE number = ?", String.class, number)).isEqualTo("cancelled");
        assertThat(jdbc.queryForObject("SELECT stock_reserve_state FROM mall_order WHERE number = ?", String.class, number)).isEqualTo("consumed_upstream");
        assertThat(jdbc.queryForObject("SELECT stock FROM product_variant WHERE id = ?", Integer.class, variant)).isEqualTo(3);
        cleanLocalFirstFixture(product, number);
    }

    @Test
    void monitorUsesCheckoutEligibilityAndOnlyShowsTheCurrentShop() throws Exception {
        Product product = product("local_pool", "card_secret", null);
        importCards("{\"productId\":\"" + product.id() + "\",\"cards\":\"monitor-card\"}").andExpect(status().isOk());
        String order = number(place(order(product, "{}")));
        marked(order);
        jdbc.update("UPDATE mall_order SET buyer_marked_paid_at = TIMESTAMPADD(MINUTE, -12, CURRENT_TIMESTAMP(6)) WHERE number = ?", order);
        String qr = createFixedQr("different amount", 1000);
        verifyQr(qr);
        paymentQr.checkImages();
        monitor.run("a", false);
        monitor.run("a", false);
        var board = monitor.overview("a");
        assertThat(board.alerts()).extracting(MonitorAlerts.Alert::title)
                .contains("本地卡密余量不足", "待核款超过 10 分钟")
                .doesNotContain("商品缺可用收款码");
        assertThat(board.notifications()).extracting(MonitorNotifications.Delivery::title).doesNotHaveDuplicates();

        String replacement = createFixedQr("exact amount", 2990);
        verifyQr(replacement);
        monitor.run("a", false);
        assertThat(monitor.overview("a").alerts()).extracting(MonitorAlerts.Alert::key)
                .noneMatch(key -> key.startsWith("qr_missing:"));

        String overview = "/api/merchant/monitor/overview";
        mvc.perform(get(overview).with(merchant("a"))).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.orders.paidPendingConfirm").value(1))
                .andExpect(jsonPath("$.notifyWebhookUrl").doesNotHaveJsonPath());
        mvc.perform(get(overview).with(merchant("b"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.orders.paidPendingConfirm").value(0)).andExpect(jsonPath("$.alerts").isEmpty());
        mvc.perform(post("/api/merchant/monitor/check-now").with(merchant("b")))
                .andExpect(status().isForbidden());
    }

    @Test
    void upstreamInspectionIsReadOnlyAndKeepsPreviousSamplesDuringAnOutage() {
        var product = product("upstream_api", "card_secret", null);
        when(upstream.availableFor("a")).thenReturn(true);
        when(upstream.connect()).thenReturn(new AiviphaoClient.Balance("Fixture", 30000L));
        when(upstream.inventory(any(), any(), any())).thenReturn(json.readTree("{\"count\":0}"));

        monitor.run("a", false);
        assertThat(monitor.overview("a").alerts()).extracting(MonitorAlerts.Alert::title).contains("上游断货");
        assertThat(jdbc.queryForObject("SELECT stock FROM product WHERE id = ?", Integer.class, product.id())).isZero();

        when(upstream.connect()).thenThrow(AiviphaoClient.Failure.class);
        when(upstream.inventory(any(), any(), any())).thenThrow(AiviphaoClient.Failure.class);
        monitor.run("a", false);
        assertThat(monitor.overview("a").alerts()).extracting(MonitorAlerts.Alert::title).doesNotContain("上游连接异常");
        monitor.run("a", false);
        var outage = monitor.overview("a");
        assertThat(outage.upstream().staleVariants()).isEqualTo(1);
        assertThat(outage.upstream().connection().balanceCents()).isEqualTo(30000L);
        assertThat(outage.alerts()).filteredOn(alert -> alert.status().equals("active"))
                .extracting(MonitorAlerts.Alert::title).contains("上游连接异常", "上游断货");
        assertThat(jdbc.queryForObject("SELECT stock FROM monitor_inventory WHERE shop_id = 'a'", Integer.class)).isZero();
        doReturn(new AiviphaoClient.Balance("Fixture", 35000L)).when(upstream).connect();
        doReturn(json.readTree("{\"count\":3}")).when(upstream).inventory(any(), any(), any());
        monitor.run("a", false);
        monitor.run("a", false);
        assertThat(monitor.overview("a").notifications()).extracting(MonitorNotifications.Delivery::title)
                .containsOnlyOnce("星河商城已恢复 · 上游连接异常", "星河商城已恢复 · 上游断货");
        verify(upstream, times(0)).trade(any());
    }

    @Test
    void monitorRetriesNotificationAndRejectsCrossShopRetry() throws Exception {
        String title = "监控通知测试";
        jdbc.update("UPDATE monitor_notification SET status = 'sent' WHERE status <> 'sent'");
        notifications.enqueue("a", title, "test", "digital/monitor", "red");
        long id = notifications.recent("a").getFirst().id();
        when(notify.deliver("a", title, "test", "digital/monitor", "red"))
                .thenReturn(MerchantNotifyService.Result.UNCONFIGURED, MerchantNotifyService.Result.FAILED, MerchantNotifyService.Result.SENT);
        notifications.sendDue();
        assertThat(notifications.recent("a").getFirst().status()).isEqualTo("waiting_config");
        assertThat(notifications.recent("a").getFirst().attempts()).isZero();
        String retry = "/api/merchant/monitor/notifications/{id}/retry";
        mvc.perform(post(retry, id).with(merchant("b")).with(csrf().asHeader())).andExpect(status().isNotFound());
        mvc.perform(post(retry, id).with(merchant("a")).with(csrf().asHeader())).andExpect(status().isOk());

        notifications.sendDue();
        assertThat(notifications.recent("a").getFirst().status()).isEqualTo("pending");
        assertThat(notifications.recent("a").getFirst().attempts()).isEqualTo(1);
        notifications.sendDue();
        verify(notify, times(2)).deliver("a", title, "test", "digital/monitor", "red");
        jdbc.update("UPDATE monitor_notification SET next_at = CURRENT_TIMESTAMP(6) WHERE id = ?", id);
        notifications.sendDue();
        assertThat(notifications.recent("a").getFirst().status()).isEqualTo("sent");
        assertThat(notifications.recent("a").getFirst().attempts()).isEqualTo(2);
    }

    private ResultActions refundAction(String number, String action, String body, String shop) throws Exception {
        return mvc.perform(post("/api/merchant/digital-orders/{number}/{action}", number, action)
                .with(merchant(shop)).with(csrf().asHeader()).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private static String codeImage() throws Exception {
        var pixels = new com.google.zxing.qrcode.QRCodeWriter().encode("synthetic test code",
                com.google.zxing.BarcodeFormat.QR_CODE, 150, 150);
        var stream = new java.io.ByteArrayOutputStream();
        com.google.zxing.client.j2se.MatrixToImageWriter.writeToStream(pixels, "PNG", stream);
        return "data:image/png;base64," + java.util.Base64.getEncoder().encodeToString(stream.toByteArray());
    }

    private String createFixedQr(String label, long amount) throws Exception {
        String image = codeImage();
        var response = mvc.perform(post("/api/merchant/payment-qrs").with(merchant("a")).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content("""
                            {"label":"%s","channel":"wechat_qr","amountCents":%d,"imageUrl":"%s"}
                            """.formatted(label, amount, image)))
                .andExpect(status().isOk()).andReturn().getResponse();
        return JsonPath.read(response.getContentAsString(StandardCharsets.UTF_8), "$.id");
    }

    private void verifyQr(String id) throws Exception {
        mvc.perform(post("/api/merchant/payment-qrs/{id}/verify", id).with(merchant("a")).with(csrf().asHeader()))
                .andExpect(status().isNoContent());
    }

    private Product product(String mode, String kind, String fields) {
        return product(mode, kind, fields, "UP-CODE");
    }

    private Product product(String mode, String kind, String fields, String upstreamCode) {
        var sku = new CreateProductRequest.VariantRequest(null, "月付", new BigDecimal("29.90"), 4, "",
                "标准质保", "特价", mode, kind, upstreamCode, "通用", "{\"时长\":\"月付\"}", fields);
        var product = products.create("a", new CreateProductRequest("数字商品测试", null, null, false, "", "", List.of(sku),
                "digital", "AI 会员", "标准质保", "使用说明", mode));
        // Fulfillment fixtures represent products listed before the publication gate.
        jdbc.update("UPDATE product SET published = TRUE WHERE id = ?", product.id());
        return product;
    }

    private static String order(Product product, String inputs) {
        return order(product, inputs, 1);
    }

    private static String order(Product product, String inputs, int quantity) {
        return """
                {"shopId":"a","productId":"%s","variantId":"%s","quantity":%d,"phone":"13800000000",
                 "paymentChannel":"wechat_qr","requestId":"%s","guestQueryToken":"%s","buyerInputs":%s,"confirmedPrice":2990}
                """.formatted(product.id(), product.variants().getFirst().id(), quantity, UUID.randomUUID(), TOKEN, inputs);
    }

    private ResultActions place(String body) throws Exception {
        return mvc.perform(post(PUBLIC).with(guestIp()).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private ResultActions lookup(String number, String phone, String shop, String address) throws Exception {
        var payload = json.createObjectNode().put("orderNumber", number).put("phone", phone);
        if (shop != null) payload.put("shopSlug", shop);
        return mvc.perform(post(LOOKUP)
                .with(request -> { request.setRemoteAddr(address); return request; })
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(payload)));
    }

    private void marked(String number) throws Exception {
        mvc.perform(post(PUBLIC + "/{number}/mark-paid", number).with(guestIp()).header(TOKEN_HEADER, TOKEN))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("paid_pending_confirm"));
    }

    private RequestPostProcessor guestIp() {
        return request -> {
            request.setRemoteAddr(guestAddress);
            return request;
        };
    }

    private ResultActions merchantAction(String number, String action, String body) throws Exception {
        return mvc.perform(post("/api/merchant/orders/{number}/{action}", number, action).with(merchant("a")).with(csrf().asHeader())
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private ResultActions importCards(String body) throws Exception {
        return mvc.perform(post("/api/merchant/card-keys/batch").with(merchant("a")).with(csrf().asHeader())
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private static String number(ResultActions result) throws Exception {
        return JsonPath.read(result.andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.number");
    }
}
