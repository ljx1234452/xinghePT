package com.commerceai.order;

import com.commerceai.product.CreateProductRequest;
import com.commerceai.product.ProductService;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.commerceai.security.SecurityFixtures.merchant;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@EnabledIfEnvironmentVariable(named = "XINGHE_TEST_DB_PASSWORD", matches = ".+")
@ActiveProfiles("demo")
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:mysql://${XINGHE_TEST_DB_HOST:127.0.0.1}:${XINGHE_TEST_DB_PORT:3307}/xinghe_mall_test"
                + "?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true",
        "spring.datasource.username=xinghe_test",
        "spring.datasource.password=${XINGHE_TEST_DB_PASSWORD}"
})
@AutoConfigureMockMvc
class OrderFlowMySqlTest {
    private static final String CUSTOMER_ORDERS = "/api/customer/orders";
    private static final String ADDRESSES = "/api/customer/addresses";
    private static final String CART = "/api/customer/cart";
    private static final String MERCHANT_ORDERS = "/api/merchant/orders";
    private static final int PRICE_CENTS = 3990;
    private static final String SHIPPING = """
            {"carrier":"测试物流","tracking":"TRACK-0001"}
            """;

    @Autowired private JdbcTemplate jdbc;
    @Autowired private MockMvc mvc;
    @Autowired private CustomerAccounts customerAccounts;
    @Autowired private ProductService products;

    @Test
    void twoCustomersCanOnlyBuyTheLastVariantOnce() throws Exception {
        // The workers must see committed fixtures and use independent MySQL transactions.
        var fixture = seed(1);
        try {
            try (var workers = Executors.newFixedThreadPool(2)) {
                var ready = new CountDownLatch(2);
                var start = new CountDownLatch(1);
                var first = workers.submit(() -> buyAfterStart(fixture, fixture.customer(), ready, start));
                var second = workers.submit(() -> buyAfterStart(fixture, fixture.otherCustomer(), ready, start));
                try {
                    assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
                } finally {
                    start.countDown();
                }
                assertThat(new int[]{first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS)})
                        .containsExactlyInAnyOrder(200, 409);
            }
            assertSingleOrder(fixture);
            assertStock(fixture, 0);
        } finally {
            cleanUp(fixture);
        }
    }

    @Test
    @Transactional
    void customerCancellationRequiresShopApprovalBeforeStockIsRestored() throws Exception {
        var fixture = seed(5);
        String requestId = id();
        var original = submit(fixture, fixture.customer(), requestId, 2).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("pending"))
                .andExpect(jsonPath("$.totalCents").value(7980)).andReturn();
        String number = orderNumber(original);
        assertThat(jdbc.queryForObject("SELECT order_type FROM mall_order WHERE number = ?", String.class, number))
                .isEqualTo("physical");

        submit(fixture, fixture.customer(), requestId, 2).andExpect(status().isOk())
                .andExpect(jsonPath("$.number").value(number));
        assertSingleOrder(fixture);
        assertStock(fixture, 3);

        mvc.perform(post(CUSTOMER_ORDERS + "/{number}/cancel", number)
                        .with(signedInCustomer(fixture.customer())).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"   \"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post(CUSTOMER_ORDERS + "/{number}/cancel", number)
                        .with(signedInCustomer(fixture.customer())).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"" + "字".repeat(201) + "\"}"))
                .andExpect(status().isBadRequest());
        assertStock(fixture, 3);
        var requested = mvc.perform(post(CUSTOMER_ORDERS + "/{number}/cancel", number)
                        .with(signedInCustomer(fixture.customer())).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"收货地址填错了\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("pending"))
                .andExpect(jsonPath("$.cancelRequest.status").value("pending")).andReturn();
        String initialRequest = JsonPath.read(requested.getResponse().getContentAsString(StandardCharsets.UTF_8), "$.cancelRequest.id");
        assertStock(fixture, 3);
        mvc.perform(get(MERCHANT_ORDERS + "/{number}", number).with(merchant("a")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.cancelRequest.reason").value("收货地址填错了"));
        mvc.perform(post(MERCHANT_ORDERS + "/{number}/ship", number).with(merchant("a")).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content(SHIPPING)).andExpect(status().isConflict());
        mvc.perform(post(MERCHANT_ORDERS + "/{number}/cancel", number).with(merchant("a")).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"商家取消\"}")).andExpect(status().isConflict());
        mvc.perform(post(CUSTOMER_ORDERS + "/{number}/cancel", number)
                        .with(signedInCustomer(fixture.customer())).with(csrf().asHeader()))
                .andExpect(status().isConflict());
        reviewCancel("b", number, initialRequest, "approve", "").andExpect(status().isNotFound());
        reviewCancel("a", number, initialRequest, "reject", " ").andExpect(status().isBadRequest());
        reviewCancel("a", number, initialRequest, "reject", "请和商家核对地址。")
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("pending"));
        mvc.perform(get(CUSTOMER_ORDERS + "/{number}", number).with(signedInCustomer(fixture.customer())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.cancelRequest.status").value("rejected"))
                .andExpect(jsonPath("$.cancelRequest.reviewReason").value("请和商家核对地址。"));
        assertStock(fixture, 3);
        var reapplied = mvc.perform(post(CUSTOMER_ORDERS + "/{number}/cancel", number)
                        .with(signedInCustomer(fixture.customer())).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"需要使用新地址\"}"))
                .andExpect(status().isOk()).andReturn();
        String secondRequest = JsonPath.read(reapplied.getResponse().getContentAsString(StandardCharsets.UTF_8), "$.cancelRequest.id");
        reviewCancel("a", number, initialRequest, "approve", "").andExpect(status().isConflict());
        reviewCancel("a", number, secondRequest, "approve", "").andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("cancelled")).andExpect(jsonPath("$.cancelRequest.status").value("approved"))
                .andExpect(jsonPath("$.cancellation.reason").value("需要使用新地址")).andExpect(jsonPath("$.cancellation.by").value("customer"));
        reviewCancel("a", number, secondRequest, "approve", "").andExpect(status().isConflict());
        assertSingleOrder(fixture);
        assertStock(fixture, 5);
    }

    private ResultActions reviewCancel(String shop, String number, String requestId, String action, String reason) throws Exception {
        return mvc.perform(post(MERCHANT_ORDERS + "/{number}/cancel-request", number).with(merchant(shop)).with(csrf().asHeader())
                .contentType(MediaType.APPLICATION_JSON).content("""
                        {"requestId":"%s","action":"%s","reason":"%s"}
                        """.formatted(requestId, action, reason)));
    }

    @Test
    @Transactional
    void onlyTheBuyerAndOwningShopCanAccessAndProcessTheOrder() throws Exception {
        var fixture = seed(3);
        String username = "order-test-" + fixture.customer().substring(0, 18);
        String number = orderNumber(submit(fixture, fixture.customer(), id(), 1)
                .andExpect(status().isOk()).andExpect(jsonPath("$.buyer").doesNotExist()).andReturn());

        mvc.perform(get(CUSTOMER_ORDERS + "/{number}", number)).andExpect(status().isUnauthorized());
        mvc.perform(get(CUSTOMER_ORDERS).with(signedInCustomer(fixture.otherCustomer())))
                .andExpect(status().isOk()).andExpect(jsonPath("$[*].number", not(hasItem(number))));
        mvc.perform(get(CUSTOMER_ORDERS + "/{number}", number).with(signedInCustomer(fixture.otherCustomer())))
                .andExpect(status().isNotFound());
        mvc.perform(post(CUSTOMER_ORDERS + "/{number}/cancel", number)
                        .with(signedInCustomer(fixture.otherCustomer())).with(csrf().asHeader()))
                .andExpect(status().isNotFound());

        mvc.perform(get(MERCHANT_ORDERS).with(merchant("b")))
                .andExpect(status().isOk()).andExpect(jsonPath("$[*].number", not(hasItem(number))));
        mvc.perform(get(MERCHANT_ORDERS + "/{number}", number).with(merchant("b")))
                .andExpect(status().isNotFound());
        mvc.perform(post(MERCHANT_ORDERS + "/{number}/ship", number).with(merchant("b")).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content(SHIPPING))
                .andExpect(status().isNotFound());

        mvc.perform(get(MERCHANT_ORDERS).with(merchant("a")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.number == '%s')].buyer.username", number).value(hasItem(username)));
        mvc.perform(get(MERCHANT_ORDERS + "/{number}", number).with(merchant("a")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.number").value(number))
                .andExpect(jsonPath("$.buyer.username").value(username))
                .andExpect(jsonPath("$.buyer.nickname").value("测试顾客"))
                .andExpect(jsonPath("$.buyer.passwordHash").doesNotExist())
                .andExpect(jsonPath("$.address.recipient").value("测试收货人"));
        mvc.perform(post(MERCHANT_ORDERS + "/{number}/ship", number).with(merchant("a")).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content(SHIPPING))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("shipped"));
        mvc.perform(get(CUSTOMER_ORDERS + "/{number}", number).with(signedInCustomer(fixture.customer())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.shipping.tracking").value("TRACK-0001"))
                .andExpect(jsonPath("$.buyer").doesNotExist());
        mvc.perform(post(CUSTOMER_ORDERS + "/{number}/receive", number)
                        .with(signedInCustomer(fixture.customer())).with(csrf().asHeader()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("completed"));
        assertStock(fixture, 2);
    }

    @Test
    @Transactional
    void addressBookIsPrivateAndChangesDoNotAlterAnOrderSnapshot() throws Exception {
        var fixture = seed(3);
        var buyer = signedInCustomer(fixture.customer());
        var other = signedInCustomer(fixture.otherCustomer());
        String saved = """
                {"recipient":"测试收货人","phone":"13800000000","address":"示例市星河路 1 号"}
                """;
        String edited = """
                {"recipient":"新收货人","phone":"13900000000","address":"示例市新街 2 号"}
                """;

        mvc.perform(get(ADDRESSES)).andExpect(status().isUnauthorized());
        mvc.perform(post(ADDRESSES).with(buyer).contentType(MediaType.APPLICATION_JSON).content(saved))
                .andExpect(status().isForbidden());
        var created = mvc.perform(post(ADDRESSES).with(buyer).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content(saved))
                .andExpect(status().isCreated()).andReturn();
        String id = JsonPath.read(created.getResponse().getContentAsString(StandardCharsets.UTF_8), "$.id");
        mvc.perform(get(ADDRESSES).with(buyer)).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].delivery.address").value("示例市星河路 1 号"));
        mvc.perform(get(ADDRESSES).with(other)).andExpect(status().isOk()).andExpect(jsonPath("$").isEmpty());
        mvc.perform(put(ADDRESSES + "/{id}", id).with(other).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content(edited))
                .andExpect(status().isNotFound());
        mvc.perform(delete(ADDRESSES + "/{id}", id).with(other).with(csrf().asHeader()))
                .andExpect(status().isNotFound());

        String number = orderNumber(submit(fixture, fixture.customer(), id(), 1).andExpect(status().isOk()).andReturn());
        mvc.perform(put(ADDRESSES + "/{id}", id).with(buyer).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content(edited))
                .andExpect(status().isOk()).andExpect(jsonPath("$.delivery.recipient").value("新收货人"));
        mvc.perform(get(CUSTOMER_ORDERS + "/{number}", number).with(buyer)).andExpect(status().isOk())
                .andExpect(jsonPath("$.address.recipient").value("测试收货人"))
                .andExpect(jsonPath("$.address.address").value("示例市星河路 1 号"));
        mvc.perform(delete(ADDRESSES + "/{id}", id).with(buyer).with(csrf().asHeader()))
                .andExpect(status().isNoContent());
        mvc.perform(get(ADDRESSES).with(buyer)).andExpect(status().isOk()).andExpect(jsonPath("$").isEmpty());
        mvc.perform(get(MERCHANT_ORDERS + "/{number}", number).with(merchant("a"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.address.phone").value("13800000000"))
                .andExpect(jsonPath("$.address.address").value("示例市星河路 1 号"));
    }

    @Test
    @Transactional
    void cartMergesAndChecksOutOneShopAtomicallyWithPerLineCancellation() throws Exception {
        var fixture = seed(5);
        String refill = seedCartProduct("a", "笔芯");
        String cup = seedCartProduct("b", "杯子");
        var buyer = signedInCustomer(fixture.customer());
        var other = signedInCustomer(fixture.otherCustomer());
        var first = addCart(fixture.customer(), "a", fixture.product(), fixture.variant());
        var merged = addCart(fixture.customer(), "a", fixture.product(), fixture.variant());
        assertThat(merged).isEqualTo(first);
        String refillRow = addCart(fixture.customer(), "a", refill, null);
        String cupRow = addCart(fixture.customer(), "b", cup, null);
        mvc.perform(get(CART).with(buyer)).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(3));
        mvc.perform(get(CART).with(other)).andExpect(status().isOk()).andExpect(jsonPath("$").isEmpty());
        mvc.perform(delete(CART + "/items/{id}", first).with(other).with(csrf().asHeader())).andExpect(status().isNotFound());
        mvc.perform(put(CART + "/items/{id}", first).with(buyer).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"quantity\":3}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.quantity").value(3));
        assertStock(fixture, 5);

        String requestId = id();
        String invalidStore = cartCheckout(requestId, first, cupRow, 500);
        checkoutCart(fixture.customer(), invalidStore).andExpect(status().isConflict());
        jdbc.update("UPDATE product SET price_cents = 600 WHERE id = ?", refill);
        checkoutCart(fixture.customer(), cartCheckout(requestId, first, refillRow, 500)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.latestPrices['" + refillRow + "']").value(600));
        jdbc.update("UPDATE product SET stock = 0 WHERE id = ?", refill);
        checkoutCart(fixture.customer(), cartCheckout(requestId, first, refillRow, 600)).andExpect(status().isConflict());
        assertStock(fixture, 5);
        mvc.perform(get(CART).with(buyer)).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(3));
        jdbc.update("UPDATE product SET stock = 5 WHERE id = ?", refill);

        String checkout = cartCheckout(requestId, first, refillRow, 600);
        String number = orderNumber(checkoutCart(fixture.customer(), checkout).andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(2)).andExpect(jsonPath("$.totalCents").value(12570)).andReturn());
        assertThat(jdbc.queryForObject("SELECT order_type FROM mall_order WHERE number = ?", String.class, number))
                .isEqualTo("physical");
        checkoutCart(fixture.customer(), checkout).andExpect(status().isOk()).andExpect(jsonPath("$.number").value(number));
        assertStock(fixture, 2);
        assertThat(jdbc.queryForObject("SELECT stock FROM product WHERE id = ?", Integer.class, refill)).isEqualTo(4);
        mvc.perform(get(CART).with(buyer)).andExpect(status().isOk()).andExpect(jsonPath("$[0].id").value(cupRow));
        mvc.perform(get(MERCHANT_ORDERS + "/{number}", number).with(merchant("a"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(2));
        mvc.perform(post(MERCHANT_ORDERS + "/{number}/cancel", number).with(merchant("a")).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"测试整单取消\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(2));
        assertStock(fixture, 5);
        assertThat(jdbc.queryForObject("SELECT stock FROM product WHERE id = ?", Integer.class, refill)).isEqualTo(5);
        assertThat(jdbc.queryForObject("SELECT stock FROM product WHERE id = ?", Integer.class, cup)).isEqualTo(5);
    }

    @Test
    @Transactional
    void cartRetryWithTheSameRequestDoesNotAddQuantityTwice() throws Exception {
        var fixture = seed(5);
        var buyer = signedInCustomer(fixture.customer());
        String body = """
                {"requestId":"%s","shopId":"a","productId":"%s","variantId":"%s","quantity":2}
                """.formatted(id(), fixture.product(), fixture.variant());
        for (int attempt = 0; attempt < 2; attempt++) {
            mvc.perform(post(CART + "/items").with(buyer).with(csrf().asHeader())
                            .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.quantity").value(2));
        }
        mvc.perform(post(CART + "/items").with(buyer).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content(body.replace("\"quantity\":2", "\"quantity\":1")))
                .andExpect(status().isConflict());
        mvc.perform(get(CART).with(buyer)).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].quantity").value(2));
    }

    @Test
    @Transactional
    void afterSaleTargetsOneLineAndOnlyItsBuyerAndMerchantCanHandleIt() throws Exception {
        var fixture = seed(5);
        String refill = seedCartProduct("a", "笔芯");
        var buyer = signedInCustomer(fixture.customer());
        var other = signedInCustomer(fixture.otherCustomer());
        String first = addCart(fixture.customer(), "a", fixture.product(), fixture.variant());
        String second = addCart(fixture.customer(), "a", refill, null);
        mvc.perform(put(CART + "/items/{id}", first).with(buyer).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"quantity\":3}"))
                .andExpect(status().isOk());
        var placed = checkoutCart(fixture.customer(), cartCheckout(id(), first, second, 500))
                .andExpect(status().isOk()).andReturn();
        String number = orderNumber(placed);
        var lineNumbers = JsonPath.<java.util.List<Integer>>read(placed.getResponse().getContentAsString(StandardCharsets.UTF_8),
                "$.items[?(@.productId == '" + refill + "')].lineNumber");
        int line = lineNumbers.getFirst();
        String customerPath = CUSTOMER_ORDERS + "/" + number + "/after-sales";
        String merchantPath = "/api/merchant/after-sales";
        String application = """
                {"lineNumber":%d,"reason":"wrong_item","description":"寄来了另一款笔芯，请帮忙核对。"}
                """.formatted(line);
        mvc.perform(post(customerPath).with(buyer).with(csrf().asHeader()).contentType(MediaType.APPLICATION_JSON).content(application))
                .andExpect(status().isConflict());
        mvc.perform(post(MERCHANT_ORDERS + "/{number}/ship", number).with(merchant("a")).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content(SHIPPING)).andExpect(status().isOk());
        mvc.perform(get(customerPath).with(other)).andExpect(status().isNotFound());
        mvc.perform(post(customerPath).with(other).with(csrf().asHeader()).contentType(MediaType.APPLICATION_JSON).content(application))
                .andExpect(status().isNotFound());
        mvc.perform(post(customerPath).with(buyer).contentType(MediaType.APPLICATION_JSON).content(application))
                .andExpect(status().isForbidden());
        var opened = mvc.perform(post(customerPath).with(buyer).with(csrf().asHeader()).contentType(MediaType.APPLICATION_JSON).content(application))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.itemName").value("笔芯"))
                .andExpect(jsonPath("$.status").value("pending")).andReturn();
        String ticketId = JsonPath.read(opened.getResponse().getContentAsString(StandardCharsets.UTF_8), "$.id");
        String ticketPath = merchantPath + "/" + ticketId;
        mvc.perform(post(customerPath).with(buyer).with(csrf().asHeader()).contentType(MediaType.APPLICATION_JSON).content(application))
                .andExpect(status().isConflict());
        mvc.perform(get(merchantPath).with(merchant("b"))).andExpect(status().isOk()).andExpect(jsonPath("$[*].id", not(hasItem(ticketId))));
        mvc.perform(post(ticketPath).with(merchant("b")).with(csrf().asHeader()).contentType(MediaType.APPLICATION_JSON).content("{\"action\":\"accept\"}"))
                .andExpect(status().isNotFound());
        mvc.perform(post(ticketPath).with(merchant("a")).with(csrf().asHeader()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\":\"resolve\",\"result\":\"已核对\"}"))
                .andExpect(status().isConflict());
        mvc.perform(post(ticketPath).with(merchant("a")).with(csrf().asHeader()).contentType(MediaType.APPLICATION_JSON).content("{\"action\":\"accept\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("accepted"));
        mvc.perform(get(customerPath).with(buyer)).andExpect(status().isOk()).andExpect(jsonPath("$[0].status").value("accepted"));
        mvc.perform(post(ticketPath).with(merchant("a")).with(csrf().asHeader()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\":\"resolve\",\"result\":\"已核对并联系顾客补寄正确款式。\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("resolved"));
        mvc.perform(get(customerPath).with(buyer)).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].result").value("已核对并联系顾客补寄正确款式。"));
        mvc.perform(post(CUSTOMER_ORDERS + "/{number}/receive", number).with(buyer).with(csrf().asHeader())).andExpect(status().isOk());
        var reopened = mvc.perform(post(customerPath).with(buyer).with(csrf().asHeader()).contentType(MediaType.APPLICATION_JSON).content(application))
                .andExpect(status().isCreated()).andReturn();
        String reopenedId = JsonPath.read(reopened.getResponse().getContentAsString(StandardCharsets.UTF_8), "$.id");
        mvc.perform(post(merchantPath + "/{id}", reopenedId).with(merchant("a")).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"action\":\"reject\",\"result\":\"请先核对已收到的补寄包裹。\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("rejected"));
        mvc.perform(get(customerPath).with(buyer)).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(2));
        assertStock(fixture, 2);
        assertThat(jdbc.queryForObject("SELECT stock FROM product WHERE id = ?", Integer.class, refill)).isEqualTo(4);
    }

    @Test
    @Transactional
    void supportIsPrivateAndKeepsMessageHistoryWhenAConversationEnds() throws Exception {
        var fixture = seed(5);
        String order = orderNumber(submit(fixture, fixture.customer(), id(), 1).andExpect(status().isOk()).andReturn());
        var customer = signedInCustomer(fixture.customer());
        var other = signedInCustomer(fixture.otherCustomer());
        String customerPath = "/api/customer/support";
        String merchantPath = "/api/merchant/support";
        mvc.perform(get(customerPath + "/unread")).andExpect(status().isUnauthorized());
        String input = """
                {"shopId":"a","requestId":"%s","text":"这单什么时候发货？","reference":{"kind":"order","id":"%s"}}
                """.formatted(id(), order);
        mvc.perform(post(customerPath + "/send").with(customer).with(csrf().asHeader()).contentType(MediaType.APPLICATION_JSON)
                        .content(input.replace("\"shopId\":\"a\"", "\"shopId\":\"b\""))).andExpect(status().isNotFound());
        var sent = mvc.perform(post(customerPath + "/send").with(customer).with(csrf().asHeader()).contentType(MediaType.APPLICATION_JSON).content(input))
                .andExpect(status().isOk()).andExpect(jsonPath("$.thread.status").value("waiting"))
                .andExpect(jsonPath("$.message.reference.orderNumber").value(order)).andReturn();
        String response = sent.getResponse().getContentAsString(StandardCharsets.UTF_8);
        String thread = JsonPath.read(response, "$.thread.id");
        int firstMessage = JsonPath.read(response, "$.message.id");
        String customerMessages = customerPath + "/" + thread + "/messages";
        String merchantMessages = merchantPath + "/" + thread + "/messages";
        mvc.perform(get(customerPath + "/unread").with(customer)).andExpect(status().isOk())
                .andExpect(jsonPath("$.unread").value(0));
        mvc.perform(post(customerPath + "/send").with(customer).with(csrf().asHeader()).contentType(MediaType.APPLICATION_JSON).content(input))
                .andExpect(status().isOk()).andExpect(jsonPath("$.message.id").value(firstMessage));
        mvc.perform(get(customerMessages).with(other)).andExpect(status().isNotFound());
        mvc.perform(get(merchantMessages).with(merchant("b"))).andExpect(status().isNotFound());
        mvc.perform(get(merchantMessages).with(merchant("a"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.messages.length()").value(1)).andExpect(jsonPath("$.thread.unread").value(1));
        mvc.perform(post(merchantPath + "/{id}/read", thread).with(merchant("a")).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"lastMessageId\":" + firstMessage + "}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.unread").value(0)).andExpect(jsonPath("$.status").value("waiting"));
        var reply = mvc.perform(post(merchantMessages).with(merchant("a")).with(csrf().asHeader()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"requestId\":\"" + id() + "\",\"text\":\"明天下午发货。\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.thread.status").value("replied")).andReturn();
        int replyId = JsonPath.read(reply.getResponse().getContentAsString(StandardCharsets.UTF_8), "$.message.id");
        mvc.perform(get(customerPath + "/unread").with(customer)).andExpect(status().isOk())
                .andExpect(jsonPath("$.unread").value(1));
        mvc.perform(get(customerPath + "/unread").with(other)).andExpect(status().isOk())
                .andExpect(jsonPath("$.unread").value(0));
        mvc.perform(get(customerMessages).param("after", String.valueOf(firstMessage)).with(customer)).andExpect(status().isOk())
                .andExpect(jsonPath("$.messages.length()").value(1)).andExpect(jsonPath("$.messages[0].text").value("明天下午发货。"))
                .andExpect(jsonPath("$.thread.unread").value(1));
        mvc.perform(post(customerPath + "/{id}/read", thread).with(customer).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"lastMessageId\":" + replyId + "}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.unread").value(0));
        mvc.perform(get(customerPath + "/unread").with(customer)).andExpect(status().isOk())
                .andExpect(jsonPath("$.unread").value(0));
        var question = mvc.perform(post(customerPath + "/send").with(customer).with(csrf().asHeader()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"shopId\":\"a\",\"requestId\":\"" + id() + "\",\"text\":\"收到，谢谢！\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.thread.id").value(thread))
                .andExpect(jsonPath("$.thread.status").value("waiting")).andReturn();
        int latest = JsonPath.read(question.getResponse().getContentAsString(StandardCharsets.UTF_8), "$.message.id");
        mvc.perform(post(merchantPath + "/{id}/close", thread).with(merchant("a")).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"lastMessageId\":" + replyId + "}")).andExpect(status().isConflict());
        mvc.perform(post(merchantPath + "/{id}/close", thread).with(merchant("a")).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"lastMessageId\":" + latest + "}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("closed"));
        mvc.perform(get(customerMessages).param("before", String.valueOf(latest)).with(customer)).andExpect(status().isOk())
                .andExpect(jsonPath("$.messages.length()").value(2));
        mvc.perform(post(customerPath + "/send").with(customer).with(csrf().asHeader()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"shopId\":\"a\",\"requestId\":\"" + id() + "\",\"text\":\"还有新的问题。\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.thread.id").value(not(thread)));
        jdbc.update("UPDATE platform_shop SET enabled = FALSE WHERE id = 'a'");
        mvc.perform(post(customerPath + "/send").with(customer).with(csrf().asHeader()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"shopId\":\"a\",\"requestId\":\"" + id() + "\",\"text\":\"再咨询\"}"))
                .andExpect(status().isConflict());
        mvc.perform(get(customerMessages).with(customer)).andExpect(status().isOk())
                .andExpect(jsonPath("$.thread.enabled").value(false)).andExpect(jsonPath("$.messages.length()").value(3));
    }

    @Test
    @Transactional
    void opensSeparateSupportConversationsAndDeletesOnlyTheViewersHistory() throws Exception {
        var fixture = seed(5);
        var customer = signedInCustomer(fixture.customer());
        var otherCustomer = signedInCustomer(fixture.otherCustomer());
        String customerPath = "/api/customer/support";
        String merchantPath = "/api/merchant/support";
        String request = """
                {"shopId":"a","requestId":"%s","text":"第一次咨询","newThread":true}
                """.formatted(id());
        var sent = mvc.perform(post(customerPath + "/send").with(customer).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content(request))
                .andExpect(status().isOk()).andReturn();
        String thread = JsonPath.read(sent.getResponse().getContentAsString(StandardCharsets.UTF_8), "$.thread.id");
        mvc.perform(post(customerPath + "/send").with(customer).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content(request))
                .andExpect(status().isOk()).andExpect(jsonPath("$.thread.id").value(thread));
        mvc.perform(post(customerPath + "/send").with(customer).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content(request.replace("第一次咨询", "另一件事")
                                .replace(JsonPath.<String>read(request, "$.requestId"), id())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.thread.id").value(not(thread)));

        var reply = mvc.perform(post(merchantPath + "/{id}/messages", thread).with(merchant("a")).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"requestId\":\"" + id() + "\",\"text\":\"第一条回复\"}"))
                .andExpect(status().isOk()).andReturn();
        String lastMessage = JsonPath.<Number>read(reply.getResponse().getContentAsString(StandardCharsets.UTF_8), "$.message.id").toString();
        String deletion = customerPath + "/" + thread;
        mvc.perform(delete(deletion).with(customer).param("lastMessageId", lastMessage)).andExpect(status().isForbidden());
        mvc.perform(delete(deletion).with(otherCustomer).with(csrf().asHeader()).param("lastMessageId", lastMessage))
                .andExpect(status().isNotFound());
        mvc.perform(delete(deletion).with(customer).with(csrf().asHeader()).param("lastMessageId", "0"))
                .andExpect(status().isConflict());
        mvc.perform(get(customerPath + "/unread").with(customer)).andExpect(jsonPath("$.unread").value(1));
        for (int retry = 0; retry < 2; retry++) {
            mvc.perform(delete(deletion).with(customer).with(csrf().asHeader()).param("lastMessageId", lastMessage))
                    .andExpect(status().isNoContent());
        }
        mvc.perform(get(customerPath).with(customer)).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(1));
        mvc.perform(get(deletion + "/messages").with(customer)).andExpect(status().isNotFound());
        mvc.perform(get(customerPath + "/unread").with(customer)).andExpect(jsonPath("$.unread").value(0));
        mvc.perform(get(merchantPath + "/{id}/messages", thread).with(merchant("a")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.messages.length()").value(2));

        mvc.perform(post(merchantPath + "/{id}/messages", thread).with(merchant("a")).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"requestId\":\"" + id() + "\",\"text\":\"这是新消息\"}"))
                .andExpect(status().isOk());
        mvc.perform(get(deletion + "/messages").with(customer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.messages.length()").value(1))
                .andExpect(jsonPath("$.messages[0].text").value("这是新消息")).andExpect(jsonPath("$.thread.unread").value(1));
        mvc.perform(get(deletion + "/messages").param("before", lastMessage).with(customer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.messages.length()").value(0));
    }

    @Test
    @Transactional
    void merchantCanStartAConversationWithAStoreCustomer() throws Exception {
        var fixture = seed(5);
        submit(fixture, fixture.customer(), id(), 1).andExpect(status().isOk());
        String merchantPath = "/api/merchant/support";
        String request = """
                {"customerId":"%s","requestId":"%s","text":"您好，这里是店铺客服。"}
                """.formatted(fixture.customer(), id());
        mvc.perform(get(merchantPath + "/recipients").with(merchant("a"))).andExpect(status().isOk())
                .andExpect(jsonPath("$[*].id", hasItem(fixture.customer())))
                .andExpect(jsonPath("$[*].id", not(hasItem(fixture.otherCustomer()))));
        mvc.perform(get(merchantPath + "/recipients").with(merchant("b"))).andExpect(status().isOk())
                .andExpect(jsonPath("$[*].id", not(hasItem(fixture.customer()))));
        mvc.perform(post(merchantPath + "/send").with(merchant("b")).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content(request))
                .andExpect(status().isNotFound());
        var sent = mvc.perform(post(merchantPath + "/send").with(merchant("a")).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content(request))
                .andExpect(status().isOk()).andReturn();
        String response = sent.getResponse().getContentAsString(StandardCharsets.UTF_8);
        String id = JsonPath.read(response, "$.thread.id");
        String last = JsonPath.<Number>read(response, "$.message.id").toString();
        mvc.perform(post(merchantPath + "/send").with(merchant("a")).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content(request))
                .andExpect(status().isOk()).andExpect(jsonPath("$.thread.id").value(id));
        mvc.perform(delete(merchantPath + "/{id}", id).with(merchant("b")).with(csrf().asHeader()).param("lastMessageId", last))
                .andExpect(status().isNotFound());
        mvc.perform(delete(merchantPath + "/{id}", id).with(merchant("a")).with(csrf().asHeader()).param("lastMessageId", last))
                .andExpect(status().isNoContent());
        mvc.perform(get(merchantPath + "/{id}/messages", id).with(merchant("a"))).andExpect(status().isNotFound());
        mvc.perform(get("/api/customer/support/{id}/messages", id).with(signedInCustomer(fixture.customer())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.messages[0].text").value("您好，这里是店铺客服。"));
    }

    private String seedCartProduct(String shop, String name) {
        return products.create(shop, new CreateProductRequest(
                name, new BigDecimal("5.00"), 5, true, "", "")).id();
    }

    private String addCart(String customer, String shop, String product, String variant) throws Exception {
        String body = """
                {"shopId":"%s","productId":"%s","variantId":%s,"quantity":1}
                """.formatted(shop, product, variant == null ? "null" : "\"" + variant + "\"");
        var added = mvc.perform(post(CART + "/items").with(signedInCustomer(customer)).with(csrf().asHeader())
                .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isOk()).andReturn();
        return JsonPath.read(added.getResponse().getContentAsString(StandardCharsets.UTF_8), "$.id");
    }

    private ResultActions checkoutCart(String customer, String body) throws Exception {
        return mvc.perform(post(CART + "/checkout").with(signedInCustomer(customer)).with(csrf().asHeader())
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private static String cartCheckout(String requestId, String first, String second, int secondPrice) {
        return """
                {"requestId":"%s","shopId":"a","delivery":{"recipient":"联调顾客","phone":"13800000000","address":"示例市星河路 1 号"},
                 "items":[{"id":"%s","quantity":3,"confirmedPrice":3990},{"id":"%s","quantity":1,"confirmedPrice":%d}]}
                """.formatted(requestId, first, second, secondPrice);
    }

    private int buyAfterStart(Fixture fixture, String customer, CountDownLatch ready, CountDownLatch start)
            throws Exception {
        ready.countDown();
        if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Checkout workers did not start");
        return submit(fixture, customer, id(), 1).andReturn().getResponse().getStatus();
    }

    private ResultActions submit(Fixture fixture, String customer, String requestId, int quantity) throws Exception {
        return mvc.perform(post(CUSTOMER_ORDERS).with(signedInCustomer(customer)).with(csrf().asHeader())
                .contentType(MediaType.APPLICATION_JSON).content("""
                        {"shopId":"a","productId":"%s","variantId":"%s","requestId":"%s","quantity":%d,
                         "confirmedPrice":%d,"recipient":"测试收货人","phone":"13800000000","address":"示例市星河路 1 号"}
                        """.formatted(fixture.product(), fixture.variant(), requestId, quantity, PRICE_CENTS)));
    }

    private Fixture seed(int stock) {
        String product = products.create("a", new CreateProductRequest(
                "订单测试鼠标垫", BigDecimal.valueOf(PRICE_CENTS, 2), stock, true, "", "")).id();
        var fixture = new Fixture(id(), id(), product, id());
        for (String customer : new String[]{fixture.customer(), fixture.otherCustomer()}) {
            jdbc.update("INSERT INTO customer_account (id, username, nickname, password_hash) VALUES (?, ?, ?, ?)",
                    customer, customerUsername(customer), "测试顾客", "unused-test-hash");
        }
        jdbc.update("""
                INSERT INTO product_variant (id, product_id, name, price_cents, stock, image_url, position)
                VALUES (?, ?, '深蓝款', ?, ?, '', 0)
                """, fixture.variant(), fixture.product(), PRICE_CENTS, stock);
        return fixture;
    }

    private RequestPostProcessor signedInCustomer(String customer) {
        return user(customerAccounts.loadUserByUsername(customerUsername(customer)));
    }

    private static String customerUsername(String customer) {
        return "order-test-" + customer.substring(0, 18);
    }

    private void cleanUp(Fixture fixture) {
        jdbc.update("""
                DELETE c FROM mall_order_cancellation c JOIN mall_order o ON o.number = c.order_number
                WHERE o.customer_id IN (?, ?)
                """, fixture.customer(), fixture.otherCustomer());
        jdbc.update("""
                DELETE i FROM mall_order_item i JOIN mall_order o ON i.order_number = o.number
                WHERE o.customer_id IN (?, ?)
                """, fixture.customer(), fixture.otherCustomer());
        jdbc.update("""
                DELETE i FROM mall_order_line i JOIN mall_order o ON i.order_number = o.number
                WHERE o.customer_id IN (?, ?)
                """, fixture.customer(), fixture.otherCustomer());
        jdbc.update("DELETE FROM mall_order WHERE customer_id IN (?, ?)", fixture.customer(), fixture.otherCustomer());
        jdbc.update("DELETE FROM product_variant WHERE id = ?", fixture.variant());
        jdbc.update("DELETE FROM product WHERE id = ?", fixture.product());
        jdbc.update("DELETE FROM customer_account WHERE id IN (?, ?)", fixture.customer(), fixture.otherCustomer());
    }

    private void assertSingleOrder(Fixture fixture) {
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mall_order WHERE customer_id IN (?, ?)", Long.class,
                fixture.customer(), fixture.otherCustomer())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mall_order_line WHERE product_id = ?", Long.class,
                fixture.product())).isEqualTo(1);
    }

    private void assertStock(Fixture fixture, int expected) {
        assertThat(jdbc.queryForObject("SELECT stock FROM product WHERE id = ?", Integer.class, fixture.product()))
                .isEqualTo(expected);
        assertThat(jdbc.queryForObject("SELECT stock FROM product_variant WHERE id = ?", Integer.class, fixture.variant()))
                .isEqualTo(expected);
    }

    private static String orderNumber(MvcResult result) throws Exception {
        return JsonPath.read(result.getResponse().getContentAsString(StandardCharsets.UTF_8), "$.number");
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }

    private record Fixture(String customer, String otherCustomer, String product, String variant) {}
}
