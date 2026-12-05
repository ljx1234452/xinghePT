package com.commerceai.order;

import com.commerceai.security.MerchantIdentity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@EnabledIfEnvironmentVariable(named = "XINGHE_TEST_DB_PASSWORD", matches = ".+")
@ActiveProfiles("demo")
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:mysql://${XINGHE_TEST_DB_HOST:127.0.0.1}:${XINGHE_TEST_DB_PORT:3307}/xinghe_mall_test"
                + "?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true",
        "spring.datasource.username=xinghe_test",
        "spring.datasource.password=${XINGHE_TEST_DB_PASSWORD}",
        "spring.task.scheduling.enabled=false",
        "xinghe.assistant.auth-secret=shop-assistant-context-test-key",
        "xinghe.assistant.tools-secret=shop-assistant-tools-test-key"
})
@AutoConfigureMockMvc
class ShopAssistantPolicyMySqlTest {
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ShopAssistantPolicies policies;
    @Autowired private AssistantService assistant;
    @Autowired private MockMvc mvc;
    @MockitoBean private AssistantAgentClient agent;

    @Test
    void defaultAssistantReadsOnlyTheShopsOrdersAndCanBeTurnedOffWithoutPublishing() {
        String shop = "default-" + UUID.randomUUID().toString().substring(0, 8);
        String customer = UUID.randomUUID().toString();
        String order = UUID.randomUUID().toString();
        String otherOrder = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO platform_shop (id, name, enabled) VALUES (?, '默认客服测试店', TRUE)", shop);
        try {
            jdbc.update("INSERT INTO customer_account (id, username, nickname, password_hash) VALUES (?, ?, '测试顾客', 'test')",
                    customer, customer);
            for (var number : List.of(order, otherOrder)) {
                jdbc.update("""
                        INSERT INTO mall_order (number, customer_id, shop_id, request_id, status, total_cents, recipient, phone, address)
                        VALUES (?, ?, ?, ?, 'pending', 3900, '测试', '13000000000', '测试地址')
                        """, number, customer, number.equals(order) ? shop : "a", number);
                jdbc.update("""
                        INSERT INTO mall_order_line (order_number, line_number, product_id, shop_name, item_name, price_cents, quantity)
                        VALUES (?, 1, ?, '测试店', '测试商品', 3900, 1)
                        """, number, number);
            }
            var thread = assistant.create(customer, UUID.randomUUID().toString(), shop);
            when(agent.chat(any())).thenAnswer(invocation -> {
                AssistantAgentClient.Chat chat = invocation.getArgument(0);
                assertThat(chat.shopId()).isEqualTo(shop);
                assertThat(chat.policyScope()).isNull();
                assertThat(chat.focusedOrderNumber()).isEqualTo(order);
                assertThat(chat.orders()).extracting(AssistantAgentClient.Order::number).containsExactly(order);
                for (var number : List.of(order, otherOrder)) {
                    var result = mvc.perform(get("/internal/mall-tools/orders/" + number)
                            .header("Authorization", "Bearer shop-assistant-tools-test-key")
                            .header("X-Mall-Context", chat.contextToken())).andExpect(status().isOk());
                    if (number.equals(order)) result.andExpect(jsonPath("$.orders[0].order.number").value(order));
                    else result.andExpect(jsonPath("$.orders").isEmpty());
                }
                return new AssistantAgentClient.Reply("订单待发货", List.of(), List.of(), List.of(), List.of(), order, null, false);
            });
            assertThat(policies.state(shop)).isEqualTo(new ShopAssistantPolicies.State(true, null, null));
            assertThat(assistant.shopStatus(shop).enabled()).isTrue();
            assertThat(assistant.send(customer, new AssistantService.Send(UUID.randomUUID().toString(),
                    "这笔订单发货了吗", order, null, thread.id())).agentMessage().orderNumber()).isEqualTo(order);

            assertThat(policies.enable(shop, false)).isEqualTo(new ShopAssistantPolicies.State(false, null, null));
            assertThat(assistant.shopStatus(shop).enabled()).isFalse();
            assertThat(assistant.shopStatus(shop).open()).isTrue();
            assertThatThrownBy(() -> assistant.send(customer, new AssistantService.Send(UUID.randomUUID().toString(),
                    "这笔订单发货了吗", order, null, thread.id())))
                    .isInstanceOf(ResponseStatusException.class).hasMessageContaining("409");

            assertThat(policies.enable(shop, true)).isEqualTo(new ShopAssistantPolicies.State(true, null, null));
            assertThat(assistant.send(customer, new AssistantService.Send(UUID.randomUUID().toString(),
                    "这笔订单发货了吗", order, null, thread.id())).agentMessage().orderNumber()).isEqualTo(order);
        } finally {
            jdbc.update("DELETE m FROM assistant_message m JOIN assistant_thread t ON t.id = m.thread_id WHERE t.customer_id = ?", customer);
            jdbc.update("DELETE FROM assistant_thread WHERE customer_id = ?", customer);
            jdbc.update("DELETE FROM mall_order_line WHERE order_number IN (?, ?)", order, otherOrder);
            jdbc.update("DELETE FROM mall_order WHERE customer_id = ?", customer);
            jdbc.update("DELETE FROM customer_account WHERE id = ?", customer);
            jdbc.update("DELETE FROM shop_assistant_settings WHERE shop_id = ?", shop);
            jdbc.update("DELETE FROM platform_shop WHERE id = ?", shop);
        }
    }

    @Test
    void requiresBuildAndPreviewBeforePublishAndGuardsConcurrentDraftEdits() {
        String shop = "policy-" + UUID.randomUUID().toString().substring(0, 8);
        jdbc.update("INSERT INTO platform_shop (id, name, enabled) VALUES (?, '青屿测试店', TRUE)", shop);
        try {
            var merchant = new MerchantIdentity("merchant-" + shop, shop, "青屿测试店", false, 0, 0);
            var content = new ShopAssistantPolicies.Content("16点前当日发", "默认顺丰", "满99包邮", "破损补发",
                    List.of(new ShopAssistantPolicies.Faq("可以写贺卡吗", "下单备注即可免费代写")));
            var saved = policies.save(shop, new ShopAssistantPolicies.Save(null, content));
            assertThat(saved.draft()).isNotNull();
            assertThat(saved.draft().buildStatus()).isEqualTo("pending");
            assertThat(saved.enabled()).isTrue();
            assertThat(policies.requireEnabled(shop)).isNull();

            assertThatThrownBy(() -> policies.save(shop, new ShopAssistantPolicies.Save(null, content)))
                    .isInstanceOf(ResponseStatusException.class).hasMessageContaining("409");
            assertThatThrownBy(() -> policies.preview(shop, saved.draft().id(), "多久发货"))
                    .isInstanceOf(ResponseStatusException.class).hasMessageContaining("409");

            doNothing().when(agent).buildPolicy(any());
            policies.buildNext();
            var built = policies.state(shop);
            assertThat(built.draft().buildStatus()).isEqualTo("ready");
            assertThat(built.draft().previewed()).isFalse();

            assertThatThrownBy(() -> policies.publish(merchant, built.draft().id()))
                    .isInstanceOf(ResponseStatusException.class).hasMessageContaining("409");

            when(agent.chat(any())).thenReturn(new AssistantAgentClient.Reply(
                    "16点前当日发", List.of(), List.of(), List.of(),
                    List.of(
                            new AssistantAgentClient.Citation("发货时效", "青屿测试店 · 店铺政策", shop, built.draft().id()),
                            new AssistantAgentClient.Citation("越权引用", "其他店", "b", UUID.randomUUID().toString())
                    ), null, null, false));
            var preview = policies.preview(shop, built.draft().id(), "多久发货");
            assertThat(preview.reply()).isEqualTo("16点前当日发");
            assertThat(preview.citations()).hasSize(1);

            policies.enable(shop, false);
            var published = policies.publish(merchant, built.draft().id());
            assertThat(published.activeVersion()).isEqualTo(built.draft().id());
            assertThat(published.enabled()).isFalse();
            assertThat(policies.active(shop)).isNull();

            var enabled = policies.enable(shop, true);
            assertThat(enabled.enabled()).isTrue();
            assertThat(policies.active(shop))
                    .isEqualTo(new AssistantAgentClient.PolicyScope(shop, built.draft().id()));
        } finally {
            jdbc.update("DELETE FROM shop_assistant_policy WHERE shop_id = ?", shop);
            jdbc.update("DELETE FROM shop_assistant_settings WHERE shop_id = ?", shop);
            jdbc.update("DELETE FROM platform_shop WHERE id = ?", shop);
        }
    }
}
