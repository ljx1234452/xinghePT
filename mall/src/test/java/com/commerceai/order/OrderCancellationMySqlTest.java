package com.commerceai.order;

import com.commerceai.product.CreateProductRequest;
import com.commerceai.product.ProductService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.util.UUID;

import static com.commerceai.security.SecurityFixtures.merchant;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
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
@Transactional
class OrderCancellationMySqlTest {
    private static final String ORDER = "/api/merchant/orders/{number}";

    @Autowired private JdbcTemplate jdbc;
    @Autowired private MockMvc mvc;
    @Autowired private OrderService orders;
    @Autowired private ProductService products;

    @Test
    void onlyOwningMerchantCanCancelPendingOrderAndRestockOnce() throws Exception {
        String customer = id();
        String product = products.create("a", new CreateProductRequest(
                "测试便笺", new BigDecimal("12.00"), 5, true, "", "")).id();
        String variant = id();
        jdbc.update("INSERT INTO customer_account (id, username, nickname, password_hash) VALUES (?, ?, ?, ?)",
                customer, "test-" + customer.substring(0, 12), "测试顾客", "fixture");
        jdbc.update("""
                INSERT INTO product_variant (id, product_id, name, price_cents, stock, image_url, position)
                VALUES (?, ?, '蓝色', 1200, 5, '', 0)
                """, variant, product);
        var placed = place(customer, product, variant);
        assertThat(stock("product", product)).isEqualTo(3);
        assertThat(stock("product_variant", variant)).isEqualTo(3);
        var reservedVersion = version(product);

        mvc.perform(post(ORDER + "/cancel", placed.number()).with(merchant("a")))
                .andExpect(status().isForbidden());
        mvc.perform(post(ORDER + "/cancel", placed.number()).with(merchant("b")).with(csrf().asHeader()))
                .andExpect(status().isNotFound());
        mvc.perform(post(ORDER + "/cancel", placed.number()).with(merchant("a")).with(csrf().asHeader()))
                .andExpect(status().isBadRequest());
        assertThat(orders.forCustomer(customer, placed.number()).status()).isEqualTo("pending");
        assertThat(version(product)).isEqualTo(reservedVersion);
        assertThat(stock("product_variant", variant)).isEqualTo(3);

        mvc.perform(post(ORDER + "/cancel", placed.number()).with(merchant("a")).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"  商品缺货，暂时无法发货  \"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("cancelled"))
                .andExpect(jsonPath("$.cancellation.by").value("merchant"));
        var cancelled = orders.forCustomer(customer, placed.number());
        assertThat(cancelled.status()).isEqualTo("cancelled");
        assertThat(cancelled.cancellation()).isEqualTo(new OrderService.Cancellation("merchant", "商品缺货，暂时无法发货"));
        assertThat(version(product)).isAfter(reservedVersion);
        mvc.perform(post(ORDER + "/cancel", placed.number()).with(merchant("a")).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"这条原因不会覆盖原记录\"}"))
                .andExpect(status().isConflict());
        assertThat(orders.forMerchant("a", placed.number()).cancellation()).isEqualTo(cancelled.cancellation());
        assertThat(stock("product", product)).isEqualTo(5);
        assertThat(stock("product_variant", variant)).isEqualTo(5);

        var shipped = place(customer, product, variant);
        mvc.perform(post(ORDER + "/ship", shipped.number()).with(merchant("a")).with(csrf().asHeader())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"carrier":"测试物流","tracking":"TRACK-0001"}
                                """))
                .andExpect(status().isOk());
        mvc.perform(post(ORDER + "/cancel", shipped.number()).with(merchant("a")).with(csrf().asHeader()))
                .andExpect(status().isConflict());
        assertThat(stock("product", product)).isEqualTo(3);
        assertThat(stock("product_variant", variant)).isEqualTo(3);
    }

    private OrderService.Order place(String customer, String product, String variant) {
        return orders.place(customer, new OrderService.Place(id(), "a", product, variant, 2, 1200,
                "测试收货人", "13800000000", "示例市星河路 1 号"));
    }

    private int stock(String table, String id) {
        return jdbc.queryForObject("SELECT stock FROM " + table + " WHERE id = ?", Integer.class, id);
    }

    private Timestamp version(String product) {
        return jdbc.queryForObject("SELECT updated_at FROM product WHERE id = ?", Timestamp.class, product);
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }
}
