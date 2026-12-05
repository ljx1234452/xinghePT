package com.commerceai.order;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@EnabledIfEnvironmentVariable(named = "XINGHE_TEST_DB_PASSWORD", matches = ".+")
@ActiveProfiles("demo")
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:mysql://${XINGHE_TEST_DB_HOST:127.0.0.1}:${XINGHE_TEST_DB_PORT:3307}/xinghe_mall_test"
                + "?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true",
        "spring.datasource.username=xinghe_test",
        "spring.datasource.password=${XINGHE_TEST_DB_PASSWORD}",
        "xinghe.assistant.auth-secret=assistant-context-test-key",
        "xinghe.assistant.tools-secret=mall-tools-test-key",
        "xinghe.assistant.action-drafts-enabled=true"
})
@AutoConfigureMockMvc
class AssistantMySqlTest {
    @Autowired private JdbcTemplate jdbc;
    @Autowired private MockMvc mvc;
    @Autowired private JsonMapper json;
    @Autowired private AssistantService assistant;
    @Autowired private SupportService support;
    @Autowired private CustomerAccounts customerAccounts;
    @Autowired private OrderService orders;
    @Autowired private AfterSalesService afterSales;
    @MockitoBean private AssistantAgentClient agent;
    @MockitoBean private ShopAssistantPolicies policies;

    @Test
    void liveLookupPreservesAnOrderOutsideTheSnapshotAndEnforcesScope() throws Exception {
        String customer = customer();
        String old = order(customer, "a", "老订单");
        String otherShop = order(customer, "b", "别家商品");
        String foreign = order(customer(), "a", "别人商品");
        jdbc.update("UPDATE mall_order SET created_at = TIMESTAMPADD(DAY, -1, CURRENT_TIMESTAMP) WHERE number = ?", old);
        for (int i = 0; i < 40; i++) order(customer, "a", "新订单");
        when(policies.requireEnabled("a")).thenReturn(new AssistantAgentClient.PolicyScope("a", id()));
        jdbc.update("INSERT IGNORE INTO shop_assistant_settings(shop_id, enabled) VALUES ('a', TRUE)");
        jdbc.update("UPDATE shop_assistant_settings SET enabled = TRUE WHERE shop_id = 'a'");
        var thread = assistant.create(customer, id(), "a");
        String request = id();
        when(agent.chat(any())).thenAnswer(invocation -> {
            AssistantAgentClient.Chat chat = invocation.getArgument(0);
            if (!chat.requestId().equals(request)) {
                assertThat(chat.previousOrderNumber()).isEqualTo(old);
                return reply(new AssistantAgentClient.Handoff("a", old), old);
            }
            assertThat(chat.orders()).hasSize(40).noneMatch(order -> order.number().equals(old));
            String url = "/internal/mall-tools/orders";
            mvc.perform(get(url)).andExpect(status().isUnauthorized());
            mvc.perform(get(url).header("Authorization", "Bearer incorrect")).andExpect(status().isUnauthorized());
            mvc.perform(get(url).header("Authorization", "Bearer mall-tools-test-key")
                    .header("X-Mall-Context", chat.contextToken() + "x")).andExpect(status().isUnauthorized());
            mvc.perform(get(url).header("Authorization", "Bearer mall-tools-test-key")
                    .header("X-Mall-Context", expiredToken(customer, thread.id(), request))).andExpect(status().isUnauthorized());
            mvc.perform(get(url).header("Authorization", "Bearer mall-tools-test-key")
                    .header("X-Mall-Context", chat.contextToken()).param("page", "6"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.orders[0].order.number").value(old));
            for (String blocked : List.of(foreign, otherShop)) {
                mvc.perform(get(url + "/" + blocked).header("Authorization", "Bearer mall-tools-test-key")
                        .header("X-Mall-Context", chat.contextToken()))
                        .andExpect(status().isOk()).andExpect(jsonPath("$.orders").isEmpty());
            }
            mvc.perform(get(url + "/" + old.substring(0, 8) + "/eligibility")
                    .header("Authorization", "Bearer mall-tools-test-key").header("X-Mall-Context", chat.contextToken()))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.orders[0].lines[0].lineNumber").value(1))
                    .andExpect(jsonPath("$.orders[0].lines[0].eligible").value(true));
            mvc.perform(post("/internal/mall-tools/action-drafts/after-sale")
                    .header("Authorization", "Bearer mall-tools-test-key").header("X-Mall-Context", chat.contextToken())
                    .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(
                            new AssistantActionDrafts.Preparation(otherShop, 1, "refund_only", "not_received", "未收到"))))
                    .andExpect(status().isNotFound());
            return new AssistantAgentClient.Reply("找到了", List.of(new AssistantAgentClient.OrderChoice("a", "青屿文具", old, "老订单")),
                    List.of(), List.of(new AssistantAgentClient.ActionLink("order", old)), List.of(), old, null, false);
        });
        var first = assistant.send(customer, new AssistantService.Send(request, "请找较早的一笔", null, null, thread.id()));
        assertThat(first.agentMessage().payload().orderChoices()).hasSize(1);
        assertThat(first.agentMessage().payload().actionLinks()).hasSize(1);
        assertThat(first.agentMessage().orderNumber()).isEqualTo(old);
        var next = assistant.send(customer, new AssistantService.Send(id(), "找人工", null, null, thread.id()));
        assertThat(latestHandoff("a", next.handoffThread()).reference().orderNumber()).isEqualTo(old);
    }

    private String expiredToken(String customer, String thread, String request) throws Exception {
        var encoder = Base64.getUrlEncoder().withoutPadding();
        var scope = new AssistantContextToken.Scope(customer, "a", thread, request, 1);
        String payload = encoder.encodeToString(json.writeValueAsBytes(scope));
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec("assistant-context-test-key".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return payload + "." + encoder.encodeToString(mac.doFinal(("xinghe-mall-tools/v1:" + payload).getBytes(StandardCharsets.US_ASCII)));
    }

    @Test
    void refundDraftOnlyCreatesATicketAfterConfirmationAndReplaysAfterExpiry() throws Exception {
        String customer = customer();
        String other = customer();
        String order = order(customer, "a", "陶瓷马克杯");
        jdbc.update("UPDATE mall_order_line SET price_cents = 1100000000, quantity = 2 WHERE order_number = ?", order);
        var result = draftThroughChat(customer, "after-sale", new AssistantActionDrafts.Preparation(
                order, 1, "refund_only", "not_received", "物流显示已签收，实际未收到。"));
        var card = result.agentMessage().payload().actionDraft();
        assertThat(card.status()).isEqualTo("pending");
        assertThat(card.refundCents()).isEqualTo(2200000000L);
        assertThat(afterSales.customerTickets(customer, order)).isEmpty();
        String path = "/api/customer/assistant/actions/{draftId}/confirm";
        var buyer = user(customerAccounts.loadUserByUsername(customer));
        mvc.perform(post(path, card.draftId()).with(buyer)).andExpect(status().isForbidden());
        mvc.perform(post(path, card.draftId()).with(user(customerAccounts.loadUserByUsername(other))).with(csrf().asHeader()))
                .andExpect(status().isNotFound());
        String body = mvc.perform(post(path, card.draftId()).with(buyer).with(csrf().asHeader()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("confirmed"))
                .andReturn().getResponse().getContentAsString();
        String ticketId = json.readTree(body).get("resultRefId").asString();
        jdbc.update("UPDATE assistant_action_draft SET expires_at = TIMESTAMPADD(SECOND, -1, CURRENT_TIMESTAMP) WHERE id = ?", card.draftId());
        mvc.perform(post(path, card.draftId()).with(buyer).with(csrf().asHeader()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.resultRefId").value(ticketId));
        assertThat(afterSales.customerTickets(customer, order)).singleElement().satisfies(ticket -> {
            assertThat(ticket.id()).isEqualTo(ticketId);
            assertThat(ticket.type()).isEqualTo("refund_only");
            assertThat(ticket.refundCents()).isEqualTo(2200000000L);
        });
        assertThat(afterSales.merchantTicket("a", ticketId).status()).isEqualTo("pending");
        jdbc.update("UPDATE assistant_action_draft SET summary_json = JSON_REMOVE(summary_json, '$.refundSucceeded') WHERE id = ?",
                card.draftId());
        var refreshed = assistant.history(customer, result.thread().id(), null, null, null).messages().getLast().payload().actionDraft();
        assertThat(refreshed.status()).isEqualTo("confirmed");
        assertThat(refreshed.resultRefId()).isEqualTo(ticketId);
        assertThat(refreshed.refundSucceeded()).isFalse();
        assertThatThrownBy(() -> afterSales.quote(orders.forCustomer(customer, order),
                new AfterSalesService.Application(1, "not_received", "仍未收到", "refund_only")))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("409");

        var refunded = afterSales.update("a", ticketId, new AfterSalesService.Handling("accept", null));
        assertThat(refunded.status()).isEqualTo("resolved");
        assertThat(refunded.result()).isEqualTo("退款成功");
        assertThat(refunded.acceptedAt()).isNotNull();
        assertThat(refunded.closedAt()).isNotNull();
        assertThat(assistant.history(customer, result.thread().id(), null, null, null).messages().getLast()
                .payload().actionDraft().refundSucceeded()).isTrue();
        assertThatThrownBy(() -> afterSales.create(customer, order,
                new AfterSalesService.Application(1, "not_received", "仍未收到", "return_refund")))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("已退款成功");
        assertThatThrownBy(() -> afterSales.create(customer, order,
                new AfterSalesService.Application(1, "other", "再次申请", "after_sale")))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("已退款成功");

        jdbc.update("""
                INSERT INTO mall_order_line (order_number, line_number, product_id, shop_name, item_name, price_cents, quantity)
                VALUES (?, 2, ?, '青屿文具', '方格本', 1200, 1)
                """, order, id());
        doAnswer(invocation -> {
            AssistantAgentClient.Chat chat = invocation.getArgument(0);
            assertThat(chat.orders().getFirst().refundedItems()).containsExactly("陶瓷马克杯");
            assertThat(chat.orders().getFirst().eligibleItems()).containsExactly("方格本");
            mvc.perform(get("/internal/mall-tools/orders/" + order + "/eligibility")
                    .header("Authorization", "Bearer mall-tools-test-key").header("X-Mall-Context", chat.contextToken()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.orders[0].order.refundedItems[0]").value("陶瓷马克杯"))
                    .andExpect(jsonPath("$.orders[0].lines[0].refundSucceeded").value(true))
                    .andExpect(jsonPath("$.orders[0].lines[0].eligible").value(false))
                    .andExpect(jsonPath("$.orders[0].lines[1].eligible").value(true));
            return reply(null, order);
        }).when(agent).chat(any());
        assistant.send(customer, new AssistantService.Send(id(), "查售后资格", null, order));
    }

    @Test
    void returnRefundCompletesInOneApprovalAndOlderAcceptedRefundsCanStillComplete() {
        String customer = customer();
        var input = new AfterSalesService.Application(1, "quality_issue", "商品有瑕疵", "return_refund");
        var current = afterSales.create(customer, order(customer, "a", "笔记本"), input);
        assertThat(afterSales.update("a", current.id(), new AfterSalesService.Handling("accept", null)).result())
                .isEqualTo("退款成功");

        var older = afterSales.create(customer, order(customer, "a", "旧工单商品"), input);
        jdbc.update("UPDATE mall_after_sale SET status = 'accepted', accepted_at = CURRENT_TIMESTAMP WHERE id = ?", older.id());
        var closed = afterSales.update("a", older.id(), new AfterSalesService.Handling("resolve", null));
        assertThat(closed.status()).isEqualTo("resolved");
        assertThat(closed.result()).isEqualTo("退款成功");
    }

    @Test
    void cancellationDraftRechecksShippingAndCannotSubmitAfterCancellingOrExpiring() throws Exception {
        String customer = customer();
        String order = order(customer, "a", "笔筒");
        jdbc.update("UPDATE mall_order SET status = 'pending' WHERE number = ?", order);
        var input = new AssistantActionDrafts.Preparation(order, null, null, "拍错了", null);
        var beforeShipping = draftThroughChat(customer, "cancel-order", input).agentMessage().payload().actionDraft();
        var pending = draftThroughChat(customer, "cancel-order", input).agentMessage().payload().actionDraft();
        var expired = draftThroughChat(customer, "cancel-order", input).agentMessage().payload().actionDraft();
        jdbc.update("UPDATE assistant_action_draft SET expires_at = TIMESTAMPADD(SECOND, -1, CURRENT_TIMESTAMP) WHERE id = ?", expired.draftId());
        assertThatThrownBy(() -> assistant.resolveAction(customer, expired.draftId(), true))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("过期");
        assertThat(assistant.resolveAction(customer, pending.draftId(), false).status()).isEqualTo("cancelled");
        assertThatThrownBy(() -> assistant.resolveAction(customer, pending.draftId(), true))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("已取消");
        orders.ship("a", order, new OrderService.Shipping("测试物流", "TRACK-NEW"));
        assertThatThrownBy(() -> assistant.resolveAction(customer, beforeShipping.draftId(), true))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("订单状态已变化");
        assertThat(orders.forCustomer(customer, order).cancelRequest()).isNull();

        String eligible = order(customer, "a", "尺子");
        jdbc.update("UPDATE mall_order SET status = 'pending' WHERE number = ?", eligible);
        var card = draftThroughChat(customer, "cancel-order", new AssistantActionDrafts.Preparation(
                eligible, null, null, "拍错了", null)).agentMessage().payload().actionDraft();
        var confirmed = assistant.resolveAction(customer, card.draftId(), true);
        assertThat(assistant.resolveAction(customer, card.draftId(), true)).isEqualTo(confirmed);
        assertThat(orders.forMerchant("a", eligible).cancelRequest().status()).isEqualTo("pending");
    }

    private AssistantService.Sent draftThroughChat(String customer, String kind, AssistantActionDrafts.Preparation input) {
        doAnswer(invocation -> {
            AssistantAgentClient.Chat chat = invocation.getArgument(0);
            var draftRequest = post("/internal/mall-tools/action-drafts/" + kind)
                    .header("Authorization", "Bearer mall-tools-test-key").header("X-Mall-Context", chat.contextToken())
                    .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(input));
            var first = mvc.perform(draftRequest).andExpect(status().isOk()).andReturn().getResponse();
            var card = json.readValue(first.getContentAsByteArray(), AssistantActionDrafts.Card.class);
            mvc.perform(draftRequest).andExpect(status().isOk()).andExpect(jsonPath("$.draftId").value(card.draftId()));
            return new AssistantAgentClient.Reply("请核对确认卡片", List.of(), List.of(), List.of(), List.of(),
                    card.orderNumber(), null, false, false, card);
        }).when(agent).chat(any());
        return assistant.send(customer, new AssistantService.Send(id(), "帮我提交申请", null, null));
    }

    @Test
    void snapshotsOnlyOwnOrdersAndReplaysRequests() {
        String customer = customer();
        String other = customer();
        String order = order(customer, "a", "方格笔记本");
        String foreign = order(other, "b", "滤杯");
        when(agent.chat(any())).thenReturn(reply(null, order));
        assertThatThrownBy(() -> assistant.send(customer, new AssistantService.Send(id(), "查单", foreign, null)))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("404");
        var send = new AssistantService.Send(id(), "这单发出了吗", null, order);
        var first = assistant.send(customer, send);
        var replay = assistant.send(customer, send);
        assertThat(replay.agentMessage()).isEqualTo(first.agentMessage());
        assertThat(assistant.history(customer, null, null, null).messages()).hasSize(2);
        var request = org.mockito.ArgumentCaptor.forClass(AssistantAgentClient.Chat.class);
        verify(agent).chat(request.capture());
        assertThat(request.getValue().orders()).extracting(AssistantAgentClient.Order::number).containsExactly(order);
        assertThat(request.getValue().orders().getFirst().items())
                .containsExactly(new AssistantAgentClient.Item("方格笔记本", null, 1));
        assertThat(request.getValue().orders().getFirst().tracking()).isEqualTo("TRACK-TEST");
    }

    @Test
    void connectionFailurePreservesMessageAndManualHandoffKeepsOldUnread() {
        String customer = customer();
        String order = order(customer, "a", "方格笔记本");
        var existing = support.customerSend(customer, new SupportService.CustomerSend("a", null, id(), "你好", null)).thread();
        support.merchantSend("a", existing.id(), new SupportService.Send(id(), "之前的回复"));
        when(agent.chat(any())).thenThrow(new ResourceAccessException("timeout"));

        String request = id();
        var failed = assistant.send(customer, new AssistantService.Send(request, "物流怎么样", order, null));
        assertThat(failed.agentMessage().status()).isEqualTo("failed");
        assertThat(failed.agentMessage().payload().fallbackHandoff()).isTrue();
        assertThat(failed.userMessage().text()).isEqualTo("物流怎么样");

        var input = new AssistantService.Transfer(id(), "a", order, request);
        var sent = assistant.transfer(customer, input);
        assertThat(assistant.transfer(customer, input).assistantMessage()).isEqualTo(sent.assistantMessage());
        assertThat(sent.handoffThread().id()).isEqualTo(existing.id());
        assertThat(support.customerUnread(customer)).isEqualTo(1);
        var merchantHistory = support.history(new SupportService.Viewer(true, "a"), existing.id(), null, null);
        assertThat(merchantHistory.messages().getLast().reference().id()).isEqualTo(order);
        assertThatThrownBy(() -> support.history(new SupportService.Viewer(true, "b"), existing.id(), null, null))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("404");
    }

    @Test
    void manualHandoffWinsAgainstLateAgentAndConcurrentSendIsRejected() throws Exception {
        String customer = customer();
        String order = order(customer, "a", "方格笔记本");
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(agent.chat(any())).thenAnswer(call -> {
            started.countDown();
            if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Test did not release agent");
            return reply(new AssistantAgentClient.Handoff("a", order), order);
        });

        String request = id();
        try (var worker = Executors.newSingleThreadExecutor()) {
            var pending = worker.submit(() -> assistant.send(customer, new AssistantService.Send(request, "找人工", order, null)));
            try {
                assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> assistant.send(customer, new AssistantService.Send(id(), "另外一个问题", null, null)))
                        .isInstanceOf(ResponseStatusException.class).hasMessageContaining("409");
                var translated = assistant.transfer(customer, new AssistantService.Transfer(id(), "a", order, request));
                release.countDown();
                assertThat(pending.get(10, TimeUnit.SECONDS).handoffThread().id()).isEqualTo(translated.handoffThread().id());
                var history = support.history(new SupportService.Viewer(true, "a"), translated.handoffThread().id(), null, null);
                assertThat(history.messages()).hasSize(1);
            } finally { release.countDown(); }
        }
    }

    @Test
    void disabledShopDoesNotCommitAnAutomaticHandoff() {
        String customer = customer();
        String shop = "closed-" + id().substring(0, 8);
        jdbc.update("INSERT INTO platform_shop (id, name, enabled) VALUES (?, '测试店铺', TRUE)", shop);
        try {
            when(agent.chat(any())).thenAnswer(call -> {
                jdbc.update("UPDATE platform_shop SET enabled = FALSE WHERE id = ?", shop);
                return reply(new AssistantAgentClient.Handoff(shop, null), null);
            });
            var failed = assistant.send(customer, new AssistantService.Send(id(), "找人工", null, null));
            assertThat(failed.agentMessage().status()).isEqualTo("failed");
            assertThat(support.list(new SupportService.Viewer(false, customer))).isEmpty();
            assertThatThrownBy(() -> assistant.transfer(customer, new AssistantService.Transfer(id(), shop, null, null)))
                    .isInstanceOf(ResponseStatusException.class).hasMessageContaining("409");
        } finally { jdbc.update("DELETE FROM platform_shop WHERE id = ?", shop); }
    }

    @Test
    void historyFinalizesExpiredPlaceholderWithoutASecondAgentCall() {
        String customer = customer();
        var thread = assistant.reset(customer);
        String request = id();
        jdbc.update("""
                INSERT INTO assistant_message (thread_id, sender, request_id, status, body, sent_at)
                VALUES (?, 'agent', ?, 'pending', '', TIMESTAMPADD(SECOND, -50, CURRENT_TIMESTAMP))
                """, thread.id(), request);

        var history = assistant.history(customer, null, null, request);
        assertThat(history.busy()).isFalse();
        assertThat(history.messages().getFirst().status()).isEqualTo("failed");
        verifyNoInteractions(agent);
    }

    @Test
    void assistantConversationsKeepIndependentHistoryAndDeletionOnlyAffectsTheChosenThread() {
        String customer = customer();
        String other = customer();
        when(agent.chat(any())).thenReturn(reply(null, null));
        var first = assistant.send(customer, new AssistantService.Send(id(), "第一段对话", null, null)).thread();
        var second = assistant.create(customer, id());
        assertThat(assistant.create(customer, second.id())).isEqualTo(second);
        assertThat(first.agentThreadId()).isNotEqualTo(second.agentThreadId());
        assertThat(assistant.history(customer, second.id(), null, null, null).messages()).isEmpty();
        assistant.send(customer, new AssistantService.Send(id(), "第二段对话", null, null, second.id()));
        assertThat(assistant.conversations(customer)).extracting(AssistantService.ThreadSummary::title)
                .containsExactlyInAnyOrder("第一段对话", "第二段对话");
        assertThat(assistant.history(customer, first.id(), null, null, null).messages().getFirst().text())
                .isEqualTo("第一段对话");
        assertThatThrownBy(() -> assistant.delete(other, second.id()))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("404");
        assistant.delete(customer, second.id());
        assistant.delete(customer, second.id());
        assertThat(assistant.conversations(customer)).extracting(AssistantService.ThreadSummary::id).containsExactly(first.id());
        assertThat(assistant.history(customer, null, null, null).thread().id()).isEqualTo(first.id());
        assertThatThrownBy(() -> assistant.history(customer, second.id(), null, null, null))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("404");
        assertThatThrownBy(() -> assistant.send(customer, new AssistantService.Send(id(), "已删除", null, null, second.id())))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("404");
    }

    @Test
    void automaticHandoffCarriesRecentQuestionAndShopOrderSummary() {
        String customer = customer();
        String ruler = order(customer, "a", "透明直尺 15 厘米");
        order(customer, "b", "砂岩釉陶瓷马克杯");
        when(agent.chat(any())).thenAnswer(call -> {
            AssistantAgentClient.Chat chat = call.getArgument(0);
            if (chat.message().equals("人工")) {
                assertThat(chat.previousOrderNumber()).isEqualTo(ruler);
                return reply(new AssistantAgentClient.Handoff("a", ruler), null);
            }
            return reply(null, ruler);
        });
        String question = "我的尺子是什么规格的";
        var first = assistant.send(customer, new AssistantService.Send(id(), question, null, null));
        assertThat(first.agentMessage().orderNumber()).isEqualTo(ruler);
        var transferred = assistant.send(customer, new AssistantService.Send(id(), "人工", null, null));
        var message = latestHandoff("a", transferred.handoffThread());
        assertThat(message.text()).isEqualTo("""
                【智能客服转接】

                顾客咨询：我的尺子是什么规格的

                订单信息：透明直尺 15 厘米（默认单款）×1｜已发货""");
        assertThat(message.reference().orderNumber()).isEqualTo(ruler);
    }

    @Test
    void manualHandoffInfersOwnShopOrderAndNeverSharesOtherShopsQuestion() {
        String customer = customer();
        String ruler = order(customer, "a", "透明直尺 15 厘米");
        String cup = order(customer, "b", "砂岩釉陶瓷马克杯");
        when(agent.chat(any())).thenReturn(reply(null, ruler));
        var first = assistant.send(customer, new AssistantService.Send(id(), "尺子是什么规格", null, null));
        var ownInput = new AssistantService.Transfer(id(), "a", null, null);
        var own = assistant.transfer(customer, ownInput);
        assertThat(assistant.transfer(customer, ownInput).assistantMessage()).isEqualTo(own.assistantMessage());
        assertThat(latestHandoff("a", own.handoffThread()).reference().orderNumber()).isEqualTo(ruler);
        assertThat(latestHandoff("a", own.handoffThread()).text()).contains("尺子是什么规格");
        var other = assistant.transfer(customer, new AssistantService.Transfer(id(), "b", null, null, first.thread().id()));
        assertThat(latestHandoff("b", other.handoffThread()).text()).isEqualTo("【智能客服转接】");
        assertThat(latestHandoff("b", other.handoffThread()).reference()).isNull();

        when(agent.chat(any())).thenReturn(reply(null, null));
        for (var raw : List.of("帮我问问青屿 文具的尺寸", "想问订单 " + ruler, "想问订单 " + ruler.substring(0, 8))) {
            var turn = assistant.send(customer, new AssistantService.Send(id(), raw, null, null));
            var sent = assistant.transfer(customer, new AssistantService.Transfer(id(), "b", cup, null, turn.thread().id()));
            var message = latestHandoff("b", sent.handoffThread());
            assertThat(message.text()).contains("砂岩釉陶瓷马克杯").doesNotContain("顾客咨询", raw, ruler);
            assertThat(message.reference().orderNumber()).isEqualTo(cup);
        }
        var focused = assistant.send(customer, new AssistantService.Send(id(), "这单的尺寸", ruler, null));
        var changedStore = assistant.transfer(customer, new AssistantService.Transfer(id(), "b", null, null, focused.thread().id()));
        assertThat(latestHandoff("b", changedStore.handoffThread()).text()).isEqualTo("【智能客服转接】");
        assistant.reset(customer);
        var reset = assistant.transfer(customer, new AssistantService.Transfer(id(), "a", null, null));
        assertThat(latestHandoff("a", reset.handoffThread()).text()).isEqualTo("【智能客服转接】");
    }

    @Test
    void shopConversationsIsolateOneCustomersOrdersHistoryAndHandoff() {
        when(policies.requireEnabled("a")).thenReturn(new AssistantAgentClient.PolicyScope("a", id()));
        when(policies.requireEnabled("b")).thenReturn(new AssistantAgentClient.PolicyScope("b", id()));
        String customer = customer();
        String notebook = order(customer, "a", "青屿方格笔记本");
        String mug = order(customer, "b", "山岚陶瓷马克杯");
        String anotherCustomersOrder = order(customer(), "a", "其他顾客的文具");
        var platform = assistant.create(customer, id());
        var qingyu = assistant.create(customer, id(), "a");
        var shanlan = assistant.create(customer, id(), "b");
        when(agent.chat(any())).thenAnswer(invocation -> {
            AssistantAgentClient.Chat request = invocation.getArgument(0);
            var choices = request.orders().stream().map(order -> new AssistantAgentClient.OrderChoice(
                    order.shopId(), order.shopName(), order.number(), order.itemNames().getFirst())).toList();
            return new AssistantAgentClient.Reply("已查到订单", choices, List.of(), List.of(), List.of(),
                    request.selectedOrderNumber(), null, false);
        });

        assertThat(assistant.create(customer, qingyu.id(), "a")).isEqualTo(qingyu);
        assertThatThrownBy(() -> assistant.create(customer, qingyu.id(), "b"))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("409");
        assertThatThrownBy(() -> assistant.create(customer, id(), "a "))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("400");
        assertThat(assistant.conversations(customer)).extracting(AssistantService.ThreadSummary::id).containsExactly(platform.id());
        assertThat(assistant.conversations(customer, "a")).extracting(AssistantService.ThreadSummary::id).containsExactly(qingyu.id());
        assertThat(assistant.conversations(customer, "b")).extracting(AssistantService.ThreadSummary::id).containsExactly(shanlan.id());

        var qingyuFirst = assistant.send(customer, new AssistantService.Send(id(), "想问笔记本", null, notebook, qingyu.id()));
        var shanlanFirst = assistant.send(customer, new AssistantService.Send(id(), "想问马克杯", null, mug, shanlan.id()));
        var qingyuAgain = assistant.send(customer, new AssistantService.Send(id(), "核对笔记本规格", null, notebook, qingyu.id()));
        var total = assistant.send(customer, new AssistantService.Send(id(), "我的订单", null, null));

        assertThat(total.thread().id()).isEqualTo(platform.id());
        assertThat(total.agentMessage().payload().orderChoices()).extracting(AssistantAgentClient.OrderChoice::orderNumber)
                .containsExactlyInAnyOrder(notebook, mug);
        assertThat(qingyuFirst.agentMessage().payload().orderChoices()).extracting(AssistantAgentClient.OrderChoice::orderNumber)
                .containsExactly(notebook);
        assertThat(shanlanFirst.agentMessage().payload().orderChoices()).extracting(AssistantAgentClient.OrderChoice::orderNumber)
                .containsExactly(mug);

        var requests = org.mockito.ArgumentCaptor.forClass(AssistantAgentClient.Chat.class);
        verify(agent, times(4)).chat(requests.capture());
        var all = requests.getAllValues();
        assertThat(all).extracting(AssistantAgentClient.Chat::shopId).containsExactly("a", "b", "a", null);
        assertThat(all.get(1).history()).isEmpty();
        assertThat(all.get(2).history()).containsExactly(new AssistantAgentClient.HistoryTurn("想问笔记本", "已查到订单"));
        assertThat(all.get(2).previousOrderNumber()).isEqualTo(notebook);
        assertThat(all.get(2).enabledShops()).containsExactly(new AssistantAgentClient.Shop("a", "青屿文具"));
        assertThat(all.get(3).history()).isEmpty();
        assertThat(assistant.history(customer, shanlan.id(), null, null, null).messages()).extracting(AssistantService.Message::text)
                .containsExactly("想问马克杯", "已查到订单");

        assertThatThrownBy(() -> assistant.send(customer, new AssistantService.Send(id(), "查其他店的订单", mug, null, qingyu.id())))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("404");
        assertThatThrownBy(() -> assistant.send(customer, new AssistantService.Send(id(), "查其他顾客的订单", null, anotherCustomersOrder, qingyu.id())))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("404");
        assertThatThrownBy(() -> assistant.transfer(customer, new AssistantService.Transfer(id(), "b", null, null, qingyu.id())))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("404");
        assertThatThrownBy(() -> assistant.transfer(customer, new AssistantService.Transfer(id(), null, mug, null, qingyu.id())))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("404");
        assertThatThrownBy(() -> assistant.transfer(customer, new AssistantService.Transfer(
                id(), null, null, shanlanFirst.userMessage().requestId(), qingyu.id())))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("404");

        var manual = new AssistantService.Transfer(id(), null, null, qingyuAgain.userMessage().requestId(), qingyu.id());
        var transferred = assistant.transfer(customer, manual);
        assertThat(assistant.transfer(customer, manual).assistantMessage()).isEqualTo(transferred.assistantMessage());
        var handoff = latestHandoff("a", transferred.handoffThread());
        assertThat(handoff.text()).contains("核对笔记本规格", "青屿方格笔记本").doesNotContain("马克杯");
        assertThat(handoff.reference().orderNumber()).isEqualTo(notebook);
        assertThatThrownBy(() -> latestHandoff("b", transferred.handoffThread()))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("404");

        doReturn(new AssistantAgentClient.Reply("请核对", List.of(
                new AssistantAgentClient.OrderChoice("a", "青屿文具", mug, "店铺不匹配")),
                List.of(new AssistantAgentClient.Shop("a", "青屿文具")),
                List.of(new AssistantAgentClient.ActionLink("order", notebook)), List.of(), notebook,
                new AssistantAgentClient.Handoff("a", notebook), false)).when(agent).chat(any());
        var unsafe = assistant.send(customer, new AssistantService.Send(id(), "核对关联", null, mug, shanlan.id()));
        assertThat(unsafe.handoffThread()).isNull();
        assertThat(unsafe.agentMessage().orderNumber()).isNull();
        assertThat(unsafe.agentMessage().payload().orderChoices()).isEmpty();
        assertThat(unsafe.agentMessage().payload().shopChoices()).isEmpty();
        assertThat(unsafe.agentMessage().payload().actionLinks()).isEmpty();

        when(agent.chat(any())).thenReturn(reply(new AssistantAgentClient.Handoff("b", mug), mug));
        var automatic = assistant.send(customer, new AssistantService.Send(id(), "核对马克杯，转人工", null, mug, shanlan.id()));
        assertThat(latestHandoff("b", automatic.handoffThread()).reference().orderNumber()).isEqualTo(mug);
        assertThatThrownBy(() -> latestHandoff("a", automatic.handoffThread()))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("404");
    }

    @Test
    void shopHandoffWithoutOriginStopsAnInFlightTurn() throws Exception {
        when(policies.requireEnabled("a")).thenReturn(new AssistantAgentClient.PolicyScope("a", id()));
        String customer = customer();
        String order = order(customer, "a", "青屿方格笔记本");
        var thread = assistant.create(customer, id(), "a");
        var started = new CountDownLatch(1);
        var respond = new CountDownLatch(1);
        when(agent.chat(any())).thenAnswer(invocation -> {
            started.countDown();
            if (!respond.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Agent test timed out");
            return reply(new AssistantAgentClient.Handoff("a", order), order);
        });

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var turn = new AssistantService.Send(id(), "核对笔记本规格", null, order, thread.id());
            var response = executor.submit(() -> assistant.send(customer, turn));
            AssistantService.Transferred transfer;
            try {
                assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                transfer = assistant.transfer(customer, new AssistantService.Transfer(id(), null, null, null, thread.id()));
            } finally {
                respond.countDown();
            }
            var sent = response.get(5, TimeUnit.SECONDS);
            assertThat(sent.agentMessage().status()).isEqualTo("failed");
            assertThat(sent.agentMessage().text()).isEqualTo("已转人工客服。");
            assertThat(sent.handoffThread().id()).isEqualTo(transfer.handoffThread().id());
            var merchant = new SupportService.Viewer(true, "a");
            assertThat(support.history(merchant, transfer.handoffThread().id(), null, null).messages()).hasSize(1);
        }
    }

    @Test
    void automaticHandoffUsesTheCurrentSpecificRequestAndLimitsTheMessageLength() {
        String customer = customer();
        String order = order(customer, "a", "青屿 A5 硬壳点阵笔记本");
        jdbc.update("UPDATE mall_order_line SET variant_name = '160 页' WHERE order_number = ?", order);
        for (int line = 2; line <= 3; line++) {
            jdbc.update("""
                    INSERT INTO mall_order_line (order_number, line_number, product_id, shop_name, item_name, price_cents, quantity)
                    VALUES (?, ?, ?, '青屿文具', ?, 3990, 1)
                    """, order, line, id(), line == 2 ? "莫兰迪色按动中性笔 5 支装" : "透明直尺 15 厘米");
        }
        when(agent.chat(any())).thenReturn(reply(null, order));
        assistant.send(customer, new AssistantService.Send(id(), "上一个问题", null, null));
        when(agent.chat(any())).thenReturn(reply(new AssistantAgentClient.Handoff("a", order), order));
        String question = "我想确认笔记本规格，转人工。" + "请核对".repeat(160);
        var sent = assistant.send(customer, new AssistantService.Send(id(), question, null, null));
        var message = latestHandoff("a", sent.handoffThread());
        assertThat(message.text()).contains("顾客咨询：我想确认笔记本规格，转人工。", "…",
                "青屿 A5 硬壳点阵笔记本（160 页）×1、莫兰迪色按动中性笔 5 支装（默认单款）×1 等 3 件｜已发货")
                .doesNotContain("上一个问题");
        assertThat(message.text().codePointCount(0, message.text().length())).isEqualTo(500);
        assertThat(message.reference().orderNumber()).isEqualTo(order);
    }

    @Test
    void streamCompletesAndPersistsShopScopedTurn() throws Exception {
        when(policies.requireEnabled("a")).thenReturn(new AssistantAgentClient.PolicyScope("a", id()));
        String customer = customer();
        String order = order(customer, "a", "青屿方格笔记本");
        var thread = assistant.create(customer, id(), "a");
        var finished = new CountDownLatch(1);
        var tokens = new java.util.concurrent.CopyOnWriteArrayList<String>();
        when(agent.streamChat(any(), any(), any())).thenAnswer(invocation -> {
            java.util.function.Consumer<String> onToken = invocation.getArgument(1);
            java.util.function.Consumer<String> onStatus = invocation.getArgument(2);
            onStatus.accept("正在查询订单与物流信息…");
            onToken.accept("订单");
            onToken.accept("已发货");
            tokens.add("streamed");
            return new AssistantAgentClient.Reply("订单已发货", List.of(), List.of(), List.of(), List.of(), order, null, false);
        });

        var emitter = assistant.sendStream(customer, new AssistantService.Send(id(), "发货了吗", null, order, thread.id()));
        emitter.onCompletion(finished::countDown);
        for (int attempt = 0; attempt < 40; attempt++) {
            var page = assistant.history(customer, thread.id(), null, null, null);
            if (page.messages().size() == 2 && "completed".equals(page.messages().getLast().status())) break;
            Thread.sleep(50);
        }
        var page = assistant.history(customer, thread.id(), null, null, null);
        assertThat(tokens).containsExactly("streamed");
        assertThat(page.messages()).extracting(AssistantService.Message::text).containsExactly("发货了吗", "订单已发货");
        assertThat(page.messages().getLast().orderNumber()).isEqualTo(order);
    }

    private SupportService.Message latestHandoff(String shop, SupportService.ThreadView thread) {
        return support.history(new SupportService.Viewer(true, shop), thread.id(), null, null).messages().getLast();
    }

    private String customer() {
        String id = id();
        jdbc.update("INSERT INTO customer_account (id, username, nickname, password_hash) VALUES (?, ?, '测试顾客', 'test')", id, id);
        return id;
    }

    private String order(String customer, String shop, String item) {
        String number = id();
        jdbc.update("""
                INSERT INTO mall_order (number, customer_id, shop_id, request_id, status, total_cents, recipient, phone,
                    address, carrier, tracking, shipped_at)
                VALUES (?, ?, ?, ?, 'shipped', 3990, '隐私测试', '13000000000', '隐私地址', '测试物流', 'TRACK-TEST', CURRENT_TIMESTAMP)
                """, number, customer, shop, id());
        jdbc.update("""
                INSERT INTO mall_order_line (order_number, line_number, product_id, shop_name, item_name, price_cents, quantity)
                VALUES (?, 1, ?, ?, ?, 3990, 1)
                """, number, id(), shop.equals("a") ? "青屿文具" : "山岚杂货", item);
        return number;
    }

    private static AssistantAgentClient.Reply reply(AssistantAgentClient.Handoff handoff, String order) {
        return new AssistantAgentClient.Reply("已发货", List.of(), List.of(), List.of(), List.of(), order, handoff, false);
    }

    private static String id() { return UUID.randomUUID().toString(); }
}
