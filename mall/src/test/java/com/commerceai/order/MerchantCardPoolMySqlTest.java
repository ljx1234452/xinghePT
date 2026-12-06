package com.commerceai.order;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.commerceai.product.CreateProductRequest;
import com.commerceai.product.Product;
import com.commerceai.product.ProductService;
import com.commerceai.upstream.AiviphaoClient;
import com.jayway.jsonpath.JsonPath;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.context.transaction.TestTransaction;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import static com.commerceai.security.SecurityFixtures.merchant;
import static com.commerceai.security.SecurityFixtures.merchantMustChangePassword;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@EnabledIfEnvironmentVariable(named = "XINGHE_TEST_DB_PASSWORD", matches = ".+")
@ActiveProfiles("demo")
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:mysql://${XINGHE_TEST_DB_HOST:127.0.0.1}:${XINGHE_TEST_DB_PORT:3307}/xinghe_mall_test"
                + "?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true",
        "spring.datasource.username=xinghe_test",
        "spring.datasource.password=${XINGHE_TEST_DB_PASSWORD}",
        "xinghe.monitor.scheduled-enabled=false", "xinghe.monitor.webhook-enabled=false"
})
@AutoConfigureMockMvc
@Transactional
class MerchantCardPoolMySqlTest {
    private static final String TENANT = "X-Expected-Tenant";
    private static final String TOKEN_HEADER = "X-Guest-Query-Token";
    private static final String TOKEN = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";
    private static final String TEST_PHONE = "13800000000";
    private static final AtomicInteger NEXT_IP = new AtomicInteger(100);
    private final String guestAddress = "192.0.2." + (1 + NEXT_IP.getAndIncrement());

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ProductService products;
    @Autowired private LocalCardInventory cardInventory;
    @Autowired private DigitalOrders digitalOrders;
    @Autowired private DigitalFulfillment fulfillment;
    @Autowired private TransactionTemplate tx;
    @MockitoSpyBean private DigitalOrderStore digitalStore;
    @MockitoBean private AiviphaoClient upstream;
    @MockitoBean private MerchantNotifyService notify;

    @BeforeEach
    void setup() {
        cardInventory.resetRateLimitsForTest();
        jdbc.update("UPDATE shop_payment_settings SET wechat_qr_url = 'https://example.test/wx.png', alipay_qr_url = 'https://example.test/ali.png' WHERE shop_id = 'a'");
    }

    @AfterEach
    void tearDown() {
        reset(digitalStore);
        cardInventory.resetRateLimitsForTest();
    }

    @Test
    void authTenantHeaderCsrfAndSessionGuards() throws Exception {
        var product = createDigitalProduct("a", "local_pool", "月卡");
        importCards("a", product.id(), null, "Shop12379@gmail.com----AuthGuardSecret1");
        String cardId = jdbc.queryForObject("SELECT id FROM local_card_key WHERE product_id = ?", String.class, product.id());
        String missingId = UUID.randomUUID().toString();

        // Missing X-Expected-Tenant -> 400 + Cache-Control: no-store
        mvc.perform(get("/api/merchant/card-keys").with(merchant("a")).param("productId", product.id()))
                .andExpect(status().isBadRequest())
                .andExpect(header().string("Cache-Control", containsString("no-store")));
        mvc.perform(post("/api/merchant/card-keys/query").with(merchant("a")).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"productId\":\"" + product.id() + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(header().string("Cache-Control", containsString("no-store")));
        mvc.perform(get("/api/merchant/card-keys/{id}/secret", cardId).with(merchant("a")))
                .andExpect(status().isBadRequest())
                .andExpect(header().string("Cache-Control", containsString("no-store")));
        mvc.perform(delete("/api/merchant/card-keys/{id}", cardId).with(merchant("a")).with(csrf().asHeader()))
                .andExpect(status().isBadRequest())
                .andExpect(header().string("Cache-Control", containsString("no-store")));
        mvc.perform(post("/api/merchant/card-keys/batch-delete").with(merchant("a")).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"ids\":[\"" + cardId + "\"]}"))
                .andExpect(status().isBadRequest())
                .andExpect(header().string("Cache-Control", containsString("no-store")));

        // Wrong X-Expected-Tenant -> 401 + Cache-Control: no-store
        mvc.perform(get("/api/merchant/card-keys").with(merchant("a")).header(TENANT, "b"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("Cache-Control", containsString("no-store")));

        // Missing CSRF on POST/DELETE -> 403
        mvc.perform(post("/api/merchant/card-keys/query").with(merchant("a")).header(TENANT, "a")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"productId\":\"" + product.id() + "\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(delete("/api/merchant/card-keys/{id}", cardId).with(merchant("a")).header(TENANT, "a"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/merchant/card-keys/batch-delete").with(merchant("a")).header(TENANT, "a")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"ids\":[\"" + cardId + "\"]}"))
                .andExpect(status().isForbidden());

        // Cross-tenant ID and non-existent ID unified 404 + no-store
        mvc.perform(get("/api/merchant/card-keys/{id}/secret", cardId).with(merchant("b")).header(TENANT, "b"))
                .andExpect(status().isNotFound())
                .andExpect(header().string("Cache-Control", containsString("no-store")));
        mvc.perform(get("/api/merchant/card-keys/{id}/secret", missingId).with(merchant("b")).header(TENANT, "b"))
                .andExpect(status().isNotFound())
                .andExpect(header().string("Cache-Control", containsString("no-store")));
        mvc.perform(delete("/api/merchant/card-keys/{id}", cardId).with(merchant("b")).header(TENANT, "b").with(csrf().asHeader()))
                .andExpect(status().isNotFound())
                .andExpect(header().string("Cache-Control", containsString("no-store")));

        // GET with keyword query param is rejected
        mvc.perform(get("/api/merchant/card-keys").with(merchant("a")).header(TENANT, "a").param("query", "secret"))
                .andExpect(status().isBadRequest())
                .andExpect(header().string("Cache-Control", containsString("no-store")));

        // mustChangePassword merchant -> 403 + no-store; disabled merchant -> 401 + no-store
        jdbc.update("UPDATE platform_account SET must_change_password = TRUE WHERE username = 'merchant-a'");
        mvc.perform(get("/api/merchant/card-keys").with(merchantMustChangePassword("a")).header(TENANT, "a"))
                .andExpect(status().isForbidden())
                .andExpect(header().string("Cache-Control", containsString("no-store")));
        jdbc.update("UPDATE platform_account SET must_change_password = FALSE, enabled = FALSE WHERE username = 'merchant-a'");
        mvc.perform(get("/api/merchant/card-keys").with(merchant("a")).header(TENANT, "a"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("Cache-Control", containsString("no-store")));
    }

    @Test
    void safePreviewMaskingSearchWildcardsUnicodeAndZeroLogLeakage() throws Exception {
        var product = createDigitalProduct("a", "local_pool", "标准版");
        String emailCard = "Shop12379@gmail.com----UltraSecretPass99";
        String shortEmailCard = "ab@example.com|PipeSecret88";
        String unknownComposite = "user123----PlainPass77";
        String shortCard = "XY";
        String wildcardUnicode = "中文卡密_100%\\tailToken";
        String decoyCard = "中文卡密X100ZZZtailToken";

        importCards("a", product.id(), null, String.join("\n",
                emailCard, shortEmailCard, unknownComposite, shortCard, wildcardUnicode, decoyCard));

        Logger orderLogger = (Logger) LoggerFactory.getLogger("com.commerceai.order");
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        orderLogger.addAppender(appender);
        try {
            // List must never expose plaintext, password segment, or secret_hash
            String listBody = mvc.perform(get("/api/merchant/card-keys")
                            .with(merchant("a")).header(TENANT, "a").param("productId", product.id()))
                    .andExpect(status().isOk())
                    .andExpect(header().string("Cache-Control", containsString("no-store")))
                    .andExpect(jsonPath("$.truncated").value(false))
                    .andExpect(jsonPath("$.counts.available").value(6))
                    .andExpect(jsonPath("$.counts.scope").value("page"))
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

            assertThat(listBody)
                    .doesNotContain("UltraSecretPass99")
                    .doesNotContain("PipeSecret88")
                    .doesNotContain("PlainPass77")
                    .doesNotContain("tailToken")
                    .doesNotContain("secretHash")
                    .doesNotContain("secret_hash")
                    .contains("Sh***79@gmail.com")
                    .contains("***@example.com")
                    .contains("\"secretPreview\":\"****\"");

            // Exact whole-card SHA-256 search works even without productId
            String exactBody = mvc.perform(post("/api/merchant/card-keys/query")
                            .with(merchant("a")).header(TENANT, "a").with(csrf().asHeader())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"query\":\"" + emailCard + "\"}"))
                    .andExpect(status().isOk())
                    .andExpect(header().string("Cache-Control", containsString("no-store")))
                    .andExpect(jsonPath("$.items.length()").value(1))
                    .andExpect(jsonPath("$.items[0].secretPreview").value("Sh***79@gmail.com"))
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            String emailCardId = JsonPath.read(exactBody, "$.items[0].id");
            String emailShortId = JsonPath.read(exactBody, "$.items[0].shortId");
            assertThat(emailShortId).isEqualTo(emailCardId.substring(0, 8));

            // Fragment search escapes %, _, \ literally and handles Unicode
            mvc.perform(post("/api/merchant/card-keys/query")
                            .with(merchant("a")).header(TENANT, "a").with(csrf().asHeader())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"productId\":\"" + product.id() + "\",\"query\":\"中文卡密_100%\\\\\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.items.length()").value(1));

            // Fragment search requires productId and length 2..64
            mvc.perform(post("/api/merchant/card-keys/query")
                            .with(merchant("a")).header(TENANT, "a").with(csrf().asHeader())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"query\":\"Shop123\"}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(header().string("Cache-Control", containsString("no-store")));
            mvc.perform(post("/api/merchant/card-keys/query")
                            .with(merchant("a")).header(TENANT, "a").with(csrf().asHeader())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"productId\":\"" + product.id() + "\",\"query\":\"a\"}"))
                    .andExpect(status().isBadRequest());

            // On-demand single secret endpoint returns plaintext with no-store
            mvc.perform(get("/api/merchant/card-keys/{id}/secret", emailCardId)
                            .with(merchant("a")).header(TENANT, "a"))
                    .andExpect(status().isOk())
                    .andExpect(header().string("Cache-Control", containsString("no-store")))
                    .andExpect(jsonPath("$.id").value(emailCardId))
                    .andExpect(jsonPath("$.secretText").value(emailCard));

            // DTO toString() must never leak secret or query
            assertThat(new LocalCardInventory.QueryRequest(product.id(), null, null, "SecretSearchTerm").toString())
                    .doesNotContain("SecretSearchTerm");
            assertThat(new LocalCardInventory.SecretView(emailCardId, emailCard).toString())
                    .doesNotContain("UltraSecretPass99");

            // Logs must NEVER contain any plaintext secret or search keyword
            String allLogs = appender.list.stream().map(ILoggingEvent::getFormattedMessage)
                    .reduce("", (a, b) -> a + "\n" + b);
            assertThat(allLogs)
                    .contains("merchant_card_secret_view")
                    .contains(emailCardId)
                    .doesNotContain("UltraSecretPass99")
                    .doesNotContain("Shop12379@gmail.com")
                    .doesNotContain("中文卡密_100%");
        } finally {
            orderLogger.detachAppender(appender);
        }
    }

    @Test
    void rateLimitingOnSecretAndFragmentSearch() throws Exception {
        var product = createDigitalProduct("a", "local_pool", "限频测试");
        importCards("a", product.id(), null, "RateLimitCard-001");
        String cardId = jdbc.queryForObject("SELECT id FROM local_card_key WHERE product_id = ?", String.class, product.id());

        for (int i = 0; i < LocalCardInventory.SECRET_LIMIT_PER_MINUTE; i++) {
            mvc.perform(get("/api/merchant/card-keys/{id}/secret", cardId).with(merchant("a")).header(TENANT, "a"))
                    .andExpect(status().isOk());
        }
        mvc.perform(get("/api/merchant/card-keys/{id}/secret", cardId).with(merchant("a")).header(TENANT, "a"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(header().string("Retry-After", "60"));

        for (int i = 0; i < LocalCardInventory.SEARCH_LIMIT_PER_MINUTE; i++) {
            mvc.perform(post("/api/merchant/card-keys/query").with(merchant("a")).header(TENANT, "a").with(csrf().asHeader())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"productId\":\"" + product.id() + "\",\"query\":\"RateLimit\"}"))
                    .andExpect(status().isOk());
        }
        mvc.perform(post("/api/merchant/card-keys/query").with(merchant("a")).header(TENANT, "a").with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"productId\":\"" + product.id() + "\",\"query\":\"RateLimit\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(header().string("Retry-After", "60"));
    }

    @Test
    void threeStatesReservedAtUnknownStatusDuplicatesAndOver500Truncation() throws Exception {
        var product = createDigitalProduct("a", "local_pool", "三态测试");
        importCards("a", product.id(), null, "Card-1\nCard-2\nCard-3\nCard-4\nCard-5");

        // Place order -> reserves 1 card with reserved_at set
        String order1 = placeOrder(product);
        var reservedRow = jdbc.queryForMap("SELECT id, status, reserved_at, sold_at FROM local_card_key WHERE order_number = ?", order1);
        assertThat(reservedRow.get("status")).isEqualTo("reserved");
        assertThat(reservedRow.get("reserved_at")).isNotNull();
        assertThat(reservedRow.get("sold_at")).isNull();

        // Exact order number search finds the reserved card
        mvc.perform(post("/api/merchant/card-keys/query").with(merchant("a")).header(TENANT, "a").with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"query\":\"" + order1 + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].status").value("reserved"))
                .andExpect(jsonPath("$.items[0].reservedAt").isNotEmpty());

        // Cancel order -> releases card and clears reserved_at
        mvc.perform(post("/api/merchant/digital-orders/{number}/cancel", order1)
                        .with(merchant("a")).with(csrf().asHeader()))
                .andExpect(status().isOk());
        var releasedRow = jdbc.queryForMap("SELECT status, order_number, reserved_at FROM local_card_key WHERE id = ?", reservedRow.get("id"));
        assertThat(releasedRow.get("status")).isEqualTo("available");
        assertThat(releasedRow.get("order_number")).isNull();
        assertThat(releasedRow.get("reserved_at")).isNull();

        // Place & deliver -> reserved -> sold clears reserved_at and sets sold_at
        String order2 = placeOrder(product);
        markPaid(order2);
        confirmDeliver(order2);
        var soldRow = jdbc.queryForMap("SELECT id, status, reserved_at, sold_at FROM local_card_key WHERE order_number = ?", order2);
        assertThat(soldRow.get("status")).isEqualTo("sold");
        assertThat(soldRow.get("reserved_at")).isNull();
        assertThat(soldRow.get("sold_at")).isNotNull();

        // Historical reserved card with NULL reserved_at + unknown status card are both undeletable
        List<String> availIds = jdbc.queryForList(
                "SELECT id FROM local_card_key WHERE product_id = ? AND status = 'available' ORDER BY id", String.class, product.id());
        String legacyNullReservedId = availIds.get(0);
        String unknownStatusId = availIds.get(1);
        String deletableId = availIds.get(2);
        jdbc.update("UPDATE local_card_key SET status = 'reserved', reserved_at = NULL WHERE id = ?", legacyNullReservedId);
        jdbc.update("UPDATE local_card_key SET status = 'weird' WHERE id = ?", unknownStatusId);

        mvc.perform(delete("/api/merchant/card-keys/{id}", unknownStatusId).with(merchant("a")).header(TENANT, "a").with(csrf().asHeader()))
                .andExpect(status().isConflict());
        mvc.perform(delete("/api/merchant/card-keys/{id}", legacyNullReservedId).with(merchant("a")).header(TENANT, "a").with(csrf().asHeader()))
                .andExpect(status().isConflict());

        // Duplicate IDs + non-deletable IDs in batch-delete
        mvc.perform(post("/api/merchant/card-keys/batch-delete").with(merchant("a")).header(TENANT, "a").with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ids\":[\"" + deletableId + "\",\"" + deletableId + "\",\"" + legacyNullReservedId + "\",\"" + unknownStatusId + "\"]}"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.deleted").value(1))
                .andExpect(jsonPath("$.skipped").value(2));

        // Invalid UUID and oversized body (>32KB) rejected
        mvc.perform(post("/api/merchant/card-keys/batch-delete").with(merchant("a")).header(TENANT, "a").with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"ids\":[\"not-a-uuid\"]}"))
                .andExpect(status().isBadRequest());
        String hugeBody = "{\"ids\":[\"" + "a".repeat(33_000) + "\"]}";
        mvc.perform(post("/api/merchant/card-keys/batch-delete").with(merchant("a")).header(TENANT, "a").with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content(hugeBody))
                .andExpect(status().isPayloadTooLarge())
                .andExpect(header().string("Cache-Control", containsString("no-store")));

        // >500 rows truncation test
        var bigProduct = createDigitalProduct("a", "local_pool", "大池子");
        var batch1 = new ArrayList<String>();
        for (int i = 0; i < 500; i++) batch1.add("BigPool-A-" + i);
        importCards("a", bigProduct.id(), null, String.join("\n", batch1));
        importCards("a", bigProduct.id(), null, "BigPool-B-1\nBigPool-B-2");
        mvc.perform(get("/api/merchant/card-keys").with(merchant("a")).header(TENANT, "a").param("productId", bigProduct.id()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(500))
                .andExpect(jsonPath("$.truncated").value(true))
                .andExpect(jsonPath("$.counts.available").value(500))
                .andExpect(jsonPath("$.counts.scope").value("page"));
    }

    @Test
    void legacyReservationProtectionCoversExclusiveAndSharedPools() throws Exception {
        var product = createDigitalProduct("a", "local_pool", "历史占位测试");
        String variantId = product.variants().getFirst().id();
        // 3 exclusive cards + 2 shared cards
        importCards("a", product.id(), variantId, "Excl-1\nExcl-2\nExcl-3");
        importCards("a", product.id(), null, "Shared-1\nShared-2");

        // Insert a V13 legacy exclusive reservation (qty=2) that has NOT row-locked local_card_key
        String legacyOrderNo = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO mall_order (number, shop_id, request_id, status, order_type, total_cents, phone, buyer_phone,
                    payment_channel, buyer_inputs_json, delivery_mode, delivery_kind, digital_snapshot,
                    stock_reserve_source, stock_reserve_state, stock_reserve_binding_key)
                VALUES (?, 'a', ?, 'paid_pending_confirm', 'digital', 5980, ?, ?, 'wechat_qr', '{}',
                    'local_pool', 'card_secret', '{"usageGuide":"","fields":[]}',
                    'local', 'reserved', ?)
                """, legacyOrderNo, UUID.randomUUID().toString(), TEST_PHONE, TEST_PHONE, "local-legacy:exclusive:" + variantId);
        jdbc.update("""
                INSERT INTO mall_order_line (order_number, line_number, product_id, variant_id, shop_name,
                    item_name, variant_name, price_cents, quantity)
                VALUES (?, 1, ?, ?, '青屿文具', '历史占位测试', '历史占位测试', 2990, 2)
                """, legacyOrderNo, product.id(), variantId);

        List<String> exclIds = jdbc.queryForList(
                "SELECT id FROM local_card_key WHERE product_id = ? AND variant_id = ? ORDER BY id", String.class, product.id(), variantId);
        List<String> sharedIds = jdbc.queryForList(
                "SELECT id FROM local_card_key WHERE product_id = ? AND variant_id IS NULL ORDER BY id", String.class, product.id());

        // Batch delete ALL 3 exclusive + 2 shared:
        // Exclusive has 3 avail - 2 legacyExclusive = 1 deletable
        // Shared has 2 avail - 2 legacyShared (local-legacy:%) = 0 deletable
        var allIds = new ArrayList<String>();
        allIds.addAll(exclIds);
        allIds.addAll(sharedIds);
        String body = "{\"ids\":[\"" + String.join("\",\"", allIds) + "\"]}";
        mvc.perform(post("/api/merchant/card-keys/batch-delete").with(merchant("a")).header(TENANT, "a").with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deleted").value(1))
                .andExpect(jsonPath("$.skipped").value(4));

        // Trying single delete on remaining protected exclusive or shared card must return 409
        String remainingExcl = jdbc.queryForObject(
                "SELECT id FROM local_card_key WHERE product_id = ? AND variant_id = ? LIMIT 1", String.class, product.id(), variantId);
        mvc.perform(delete("/api/merchant/card-keys/{id}", remainingExcl).with(merchant("a")).header(TENANT, "a").with(csrf().asHeader()))
                .andExpect(status().isConflict());
        mvc.perform(delete("/api/merchant/card-keys/{id}", sharedIds.getFirst()).with(merchant("a")).header(TENANT, "a").with(csrf().asHeader()))
                .andExpect(status().isConflict());

        // Legacy order can still be fulfilled directly from available -> sold!
        confirmDeliver(legacyOrderNo);
        Integer soldForLegacy = jdbc.queryForObject(
                "SELECT COUNT(*) FROM local_card_key WHERE order_number = ? AND status = 'sold' AND reserved_at IS NULL AND sold_at IS NOT NULL",
                Integer.class, legacyOrderNo);
        assertThat(soldForLegacy).isEqualTo(2);
    }

    @Test
    void recalculateFailureRollsBackEntireBatch() throws Exception {
        var p1 = createDigitalProduct("a", "local_pool", "回滚商品A");
        var p2 = createDigitalProduct("a", "local_pool", "回滚商品B");
        importCards("a", p1.id(), null, "RB-A1\nRB-A2");
        importCards("a", p2.id(), null, "RB-B1\nRB-B2");

        String firstProduct = p1.id().compareTo(p2.id()) < 0 ? p1.id() : p2.id();
        String secondProduct = p1.id().compareTo(p2.id()) < 0 ? p2.id() : p1.id();
        String id1 = jdbc.queryForObject("SELECT id FROM local_card_key WHERE product_id = ? LIMIT 1", String.class, firstProduct);
        String id2 = jdbc.queryForObject("SELECT id FROM local_card_key WHERE product_id = ? LIMIT 1", String.class, secondProduct);

        TestTransaction.flagForCommit();
        TestTransaction.end();

        try {
            doThrow(new IllegalStateException("simulated recalc failure"))
                    .when(digitalStore).recalculateProduct("a", secondProduct);

            assertThatThrownBy(() -> cardInventory.deleteBatch("a", List.of(id1, id2)))
                    .isInstanceOf(IllegalStateException.class);

            // Both products' cards must remain untouched (entire batch rolled back)
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM local_card_key WHERE product_id = ?", Integer.class, firstProduct))
                    .isEqualTo(2);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM local_card_key WHERE product_id = ?", Integer.class, secondProduct))
                    .isEqualTo(2);
            assertThat(jdbc.queryForObject("SELECT stock FROM product WHERE id = ?", Integer.class, firstProduct))
                    .isEqualTo(2);
        } finally {
            reset(digitalStore);
            tx.executeWithoutResult(ignored -> {
                for (String pid : List.of(firstProduct, secondProduct)) {
                    jdbc.update("DELETE FROM local_card_key WHERE product_id = ?", pid);
                    jdbc.update("DELETE FROM product_variant WHERE product_id = ?", pid);
                    jdbc.update("DELETE FROM product WHERE id = ?", pid);
                }
            });
        }
    }

    @Test
    void concurrentMultiProductBatchDeleteReserveFulfillCancelAndImport() throws Exception {
        // Commit setup so multiple real MySQL connections contend concurrently
        var p1 = createDigitalProduct("a", "local_pool", "并发商品1");
        var p2 = createDigitalProduct("a", "local_pool", "并发商品2");
        var cards1 = new ArrayList<String>();
        var cards2 = new ArrayList<String>();
        for (int i = 0; i < 12; i++) {
            cards1.add("Conc-P1-" + i + "-" + UUID.randomUUID());
            cards2.add("Conc-P2-" + i + "-" + UUID.randomUUID());
        }
        importCards("a", p1.id(), null, String.join("\n", cards1));
        importCards("a", p2.id(), null, String.join("\n", cards2));

        List<String> ids1 = jdbc.queryForList("SELECT id FROM local_card_key WHERE product_id = ? ORDER BY id", String.class, p1.id());
        List<String> ids2 = jdbc.queryForList("SELECT id FROM local_card_key WHERE product_id = ? ORDER BY id", String.class, p2.id());

        TestTransaction.flagForCommit();
        TestTransaction.end();

        var createdOrders = java.util.Collections.synchronizedList(new ArrayList<String>());
        var pool = Executors.newFixedThreadPool(5);
        var start = new CountDownLatch(1);
        try {
            // Worker 1: batch-delete [p1, p2]
            Future<LocalCardInventory.BatchDeleteResult> f1 = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                var req = new ArrayList<String>();
                req.addAll(ids1.subList(0, 4));
                req.addAll(ids2.subList(0, 4));
                return cardInventory.deleteBatch("a", req);
            });
            // Worker 2: batch-delete [p2, p1] (reverse order to stress product_id ASC lock ordering!)
            Future<LocalCardInventory.BatchDeleteResult> f2 = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                var req = new ArrayList<String>();
                req.addAll(ids2.subList(2, 6));
                req.addAll(ids1.subList(2, 6));
                return cardInventory.deleteBatch("a", req);
            });
            // Worker 3: place order on p1, mark paid, fulfill (takeCards)
            Future<String> f3 = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                var placed = digitalOrders.place(null, new DigitalOrders.Place(
                        "a", p1.id(), p1.variants().getFirst().id(), 2, TEST_PHONE, "wechat_qr",
                        java.util.Map.of(), UUID.randomUUID().toString(), TOKEN, 2990));
                createdOrders.add(placed.number());
                digitalOrders.markPaid(placed.number(), null, TOKEN);
                var delivered = fulfillment.confirm("a", placed.number(),
                        new DigitalFulfillment.Confirm("local_pool", null, null, null), "merchant-a");
                return delivered.status();
            });
            // Worker 4: place order on p2, then cancel (release)
            Future<String> f4 = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                var placed = digitalOrders.place(null, new DigitalOrders.Place(
                        "a", p2.id(), p2.variants().getFirst().id(), 2, TEST_PHONE, "wechat_qr",
                        java.util.Map.of(), UUID.randomUUID().toString(), TOKEN, 2990));
                createdOrders.add(placed.number());
                var cancelled = digitalOrders.cancel("a", placed.number());
                return cancelled.status();
            });
            // Worker 5: concurrent import into p1 & p2
            Future<Integer> f5 = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                int c1 = cardInventory.add("a", new LocalCardInventory.Import(p1.id(), null, "Conc-Import-P1-" + UUID.randomUUID()));
                int c2 = cardInventory.add("a", new LocalCardInventory.Import(p2.id(), null, "Conc-Import-P2-" + UUID.randomUUID()));
                return c1 + c2;
            });

            start.countDown();

            var r1 = f1.get(15, TimeUnit.SECONDS);
            var r2 = f2.get(15, TimeUnit.SECONDS);
            assertThat(f3.get(15, TimeUnit.SECONDS)).isEqualTo("delivered");
            assertThat(f4.get(15, TimeUnit.SECONDS)).isEqualTo("cancelled");
            assertThat(f5.get(15, TimeUnit.SECONDS)).isEqualTo(2);
            assertThat(r1.deleted() + r1.skipped()).isEqualTo(8);
            assertThat(r2.deleted() + r2.skipped()).isEqualTo(8);

            // Final DB stock must exactly match remaining available local_card_key counts
            for (Product p : List.of(p1, p2)) {
                Integer avail = jdbc.queryForObject(
                        "SELECT COUNT(*) FROM local_card_key WHERE product_id = ? AND status = 'available'", Integer.class, p.id());
                Integer prodStock = jdbc.queryForObject("SELECT stock FROM product WHERE id = ?", Integer.class, p.id());
                Integer varStock = jdbc.queryForObject("SELECT stock FROM product_variant WHERE product_id = ?", Integer.class, p.id());
                assertThat(prodStock).isEqualTo(avail);
                assertThat(varStock).isEqualTo(avail);
            }
        } finally {
            pool.shutdownNow();
            tx.executeWithoutResult(ignored -> {
                for (String orderNo : createdOrders) {
                    jdbc.update("DELETE FROM mall_order_line WHERE order_number = ?", orderNo);
                    jdbc.update("DELETE FROM mall_order WHERE number = ?", orderNo);
                }
                for (String pid : List.of(p1.id(), p2.id())) {
                    jdbc.update("DELETE FROM local_card_key WHERE product_id = ?", pid);
                    jdbc.update("DELETE FROM product_variant WHERE product_id = ?", pid);
                    jdbc.update("DELETE FROM product WHERE id = ?", pid);
                }
            });
        }
    }

    private Product createDigitalProduct(String shop, String mode, String name) {
        var variant = new CreateProductRequest.VariantRequest(null, name, new BigDecimal("29.90"), 0, "",
                "标准质保", "特价", mode, "card_secret", "UP-CODE", "通用", "{\"时长\":\"月付\"}", null);
        var product = products.create(shop, new CreateProductRequest(name, null, null, false, "", "", List.of(variant),
                "digital", "AI 会员", "标准质保", "使用说明", mode));
        jdbc.update("UPDATE product SET published = TRUE WHERE id = ?", product.id());
        return product;
    }

    private void importCards(String shop, String productId, String variantId, String cards) throws Exception {
        String variantJson = variantId == null ? "null" : "\"" + variantId + "\"";
        mvc.perform(post("/api/merchant/card-keys/batch").with(merchant(shop)).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"productId\":\"" + productId + "\",\"variantId\":" + variantJson + ",\"cards\":"
                                + new tools.jackson.databind.json.JsonMapper().writeValueAsString(cards) + "}"))
                .andExpect(status().isOk());
    }

    private String placeOrder(Product product) throws Exception {
        String body = "{\"shopId\":\"a\",\"productId\":\"" + product.id() + "\",\"variantId\":\""
                + product.variants().getFirst().id() + "\",\"quantity\":1,\"phone\":\"" + TEST_PHONE
                + "\",\"paymentChannel\":\"wechat_qr\",\"buyerInputs\":{},\"requestId\":\"" + UUID.randomUUID()
                + "\",\"guestQueryToken\":\"" + TOKEN + "\",\"confirmedPrice\":2990}";
        ResultActions res = mvc.perform(post("/api/public/orders").with(guestIp())
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk());
        return JsonPath.read(res.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.number");
    }

    private void markPaid(String number) throws Exception {
        mvc.perform(post("/api/public/orders/{number}/mark-paid", number).with(guestIp()).header(TOKEN_HEADER, TOKEN))
                .andExpect(status().isOk());
    }

    private void confirmDeliver(String number) throws Exception {
        mvc.perform(post("/api/merchant/orders/{number}/confirm-and-deliver", number)
                        .with(merchant("a")).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("delivered"));
    }

    private RequestPostProcessor guestIp() {
        return request -> {
            request.setRemoteAddr(guestAddress);
            return request;
        };
    }
}
