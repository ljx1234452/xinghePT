package com.commerceai.order;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Service
class FulfillmentExceptionQueue {
    private static final Map<String, String> BUYER_PROGRESS = Map.of(
            "checking", "商家正在核实订单",
            "arranging_delivery", "商家正在安排交付",
            "checking_refund", "商家正在核对退款进度");
    private static final String DETECTED_AT = """
            CASE o.status
                WHEN 'paid_pending_confirm' THEN CURRENT_TIMESTAMP(6)
                WHEN 'fulfill_failed' THEN CURRENT_TIMESTAMP(6)
                WHEN 'reconcile_required' THEN CURRENT_TIMESTAMP(6)
                WHEN 'fulfilling' THEN TIMESTAMPADD(MINUTE, 2, COALESCE(o.upstream_attempt_started_at, o.confirmed_paid_at, o.created_at))
                WHEN 'delivering' THEN TIMESTAMPADD(MINUTE, 30, COALESCE(o.manual_delivery_started_at, o.confirmed_paid_at, o.created_at))
                WHEN 'refund_pending' THEN TIMESTAMPADD(MINUTE, 30, COALESCE(o.refund_started_at, o.confirmed_paid_at, o.created_at))
            END
            """;
    private static final String PAYMENT_CONFIRMED = """
            (o.confirmed_paid_at IS NOT NULL OR o.status IN ('fulfilling', 'reconcile_required', 'fulfill_failed', 'delivering')
              OR (o.status = 'refund_pending' AND o.refund_previous_status IN ('fulfill_failed', 'delivering'))
              OR EXISTS (SELECT 1 FROM payment_receipt r WHERE r.order_number = o.number AND r.outcome = 'confirmed'))
            """;
    private final JdbcTemplate jdbc;
    private final DigitalOrderStore store;
    private final MonitorNotifications notifications;
    private final TransactionTemplate tx;
    private final boolean scheduled;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("fulfillment-exceptions").factory());

    FulfillmentExceptionQueue(JdbcTemplate jdbc, DigitalOrderStore store, MonitorNotifications notifications,
                              PlatformTransactionManager transactions,
                              @Value("${xinghe.fulfillment-exceptions.scheduled-enabled:true}") boolean scheduled) {
        this.jdbc = jdbc;
        this.store = store;
        this.notifications = notifications;
        this.scheduled = scheduled;
        tx = new TransactionTemplate(transactions);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    @PostConstruct
    void start() {
        if (scheduled) worker.scheduleAtFixedRate(this::scanAll, 1, 30, TimeUnit.SECONDS);
    }

    private void scanAll() {
        try {
            scan(null);
        } catch (RuntimeException error) {
            LoggerFactory.getLogger(FulfillmentExceptionQueue.class).warn("Fulfillment exception scan failed ({})",
                    error.getClass().getSimpleName());
        }
    }

    @PreDestroy
    void stop() { worker.shutdownNow(); }

    boolean confirmedPayment(String number) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT %s FROM mall_order o WHERE o.number = ?
                """.formatted(PAYMENT_CONFIRMED), Boolean.class, number));
    }

    void scan(String shop) {
        String caseScope = shop == null ? "" : " AND c.shop_id = ?";
        String orderScope = shop == null ? "" : " AND o.shop_id = ?";
        var args = shop == null ? new Object[0] : new Object[]{shop};
        var due = jdbc.query("""
                SELECT c.shop_id, c.order_number
                FROM fulfillment_exception_case c JOIN mall_order o ON o.number = c.order_number
                WHERE c.status = 'open' AND c.escalated_at IS NULL AND c.escalation_due_at <= CURRENT_TIMESTAMP(6)
                  AND o.status NOT IN ('delivered', 'cancelled')
                """ + caseScope + " ORDER BY c.escalation_due_at, c.order_number", FulfillmentExceptionQueue::candidate, args);
        due.forEach(this::process);

        var terminal = jdbc.query("""
                SELECT c.shop_id, c.order_number
                FROM fulfillment_exception_case c JOIN mall_order o ON o.number = c.order_number
                WHERE c.status IN ('open', 'claimed') AND (
                    o.status = 'delivered' OR (o.status = 'cancelled' AND o.close_kind = 'refunded'
                        AND EXISTS (SELECT 1 FROM payment_receipt r WHERE r.order_number = o.number
                          AND r.extra_payment = FALSE AND r.outcome = 'refunded' AND r.refunded_at IS NOT NULL
                          AND NULLIF(TRIM(r.refund_reference), '') IS NOT NULL))
                )
                """ + caseScope, FulfillmentExceptionQueue::candidate, args);
        terminal.forEach(this::process);

        var undiscovered = jdbc.query("""
                SELECT o.shop_id, o.number
                FROM mall_order o LEFT JOIN fulfillment_exception_case c ON c.order_number = o.number
                WHERE o.order_type = 'digital' AND c.order_number IS NULL
                  AND o.status IN ('paid_pending_confirm', 'fulfill_failed', 'reconcile_required', 'fulfilling', 'delivering', 'refund_pending')
                  AND %s AND (%s) <= CURRENT_TIMESTAMP(6)
                """.formatted(PAYMENT_CONFIRMED, DETECTED_AT) + orderScope + " ORDER BY o.created_at, o.number",
                FulfillmentExceptionQueue::candidate, args);
        undiscovered.forEach(this::process);
    }

    private static Candidate candidate(java.sql.ResultSet row, int index) throws java.sql.SQLException {
        return new Candidate(row.getString(1), row.getString(2));
    }

    private void process(Candidate candidate) {
        tx.executeWithoutResult(ignored -> {
            var orders = jdbc.query("""
                    SELECT status, close_kind FROM mall_order WHERE shop_id = ? AND number = ? AND order_type = 'digital' FOR UPDATE SKIP LOCKED
                    """, (row, index) -> new OrderState(row.getString(1), row.getString(2)), candidate.shop(), candidate.number());
            if (orders.isEmpty()) return;
            var order = orders.getFirst();
            if ("delivered".equals(order.status())) {
                resolveLocked(candidate.shop(), candidate.number(), "delivered", null);
            } else if ("cancelled".equals(order.status())) {
                if (!"refunded".equals(order.closeKind())) return;
                var references = jdbc.queryForList("""
                        SELECT r.refund_reference
                        FROM payment_receipt r JOIN mall_order o ON o.number = r.order_number
                        WHERE r.order_number = ? AND r.channel = o.payment_channel AND r.extra_payment = FALSE
                          AND r.outcome = 'refunded' AND r.refunded_at IS NOT NULL
                          AND NULLIF(TRIM(r.refund_reference), '') IS NOT NULL
                        """, String.class, candidate.number());
                if (references.size() == 1) resolveLocked(candidate.shop(), candidate.number(), "refunded", references.getFirst());
            } else {
                detectLocked(candidate.shop(), candidate.number());
                escalateLocked(candidate.shop(), candidate.number());
            }
        });
    }

    void detectLocked(DigitalOrderStore.Row order) {
        detectLocked(order.shop(), order.number());
    }

    private void detectLocked(String shop, String number) {
        var detection = jdbc.query("""
                SELECT o.status, %s AS detectable_at FROM mall_order o
                WHERE o.number = ? AND %s
                HAVING detectable_at <= CURRENT_TIMESTAMP(6)
                """.formatted(DETECTED_AT, PAYMENT_CONFIRMED),
                (row, index) -> new Detection(row.getString(1), row.getTimestamp(2)), number);
        if (detection.isEmpty()) return;
        var detected = detection.getFirst();
        String initialKey = "fulfillment:initial:" + number;
        int inserted = jdbc.update("""
                INSERT INTO fulfillment_exception_case
                    (order_number, shop_id, exception_kind, status, first_detected_at, last_detected_at, escalation_due_at,
                     initial_notify_event_key, escalation_notify_event_key)
                SELECT ?, ?, ?, 'open', ?, CURRENT_TIMESTAMP(6), TIMESTAMPADD(MINUTE, 5, ?), ?, ?
                WHERE NOT EXISTS (SELECT 1 FROM fulfillment_exception_case WHERE order_number = ?)
                """, number, shop, detected.kind(), detected.at(), detected.at(),
                initialKey, "fulfillment:escalation:" + number, number);
        if (inserted == 1) {
            notifications.enqueueException(shop, number, false, initialKey);
        } else {
            jdbc.update("""
                    UPDATE fulfillment_exception_case SET exception_kind = ?, last_detected_at = CURRENT_TIMESTAMP(6)
                    WHERE order_number = ? AND status IN ('open', 'claimed')
                    """, detected.kind(), number);
        }
    }

    void resolveLocked(DigitalOrderStore.Row order, String kind, String reference) {
        resolveLocked(order.shop(), order.number(), kind, reference);
    }

    private void resolveLocked(String shop, String number, String kind, String reference) {
        jdbc.update("""
                UPDATE fulfillment_exception_case
                SET status = 'resolved', resolved_at = CURRENT_TIMESTAMP(6), resolution_kind = ?, resolution_ref = ?
                WHERE shop_id = ? AND order_number = ? AND status IN ('open', 'claimed')
                """, kind, reference, shop, number);
    }

    private void escalateLocked(String shop, String number) {
        int changed = jdbc.update("""
                UPDATE fulfillment_exception_case SET escalated_at = CURRENT_TIMESTAMP(6), escalation_level = 1
                WHERE order_number = ? AND status = 'open' AND escalated_at IS NULL AND escalation_due_at <= CURRENT_TIMESTAMP(6)
                """, number);
        if (changed == 1) notifications.enqueueException(shop, number, true,
                "fulfillment:escalation:" + number);
    }

    Case claim(String shop, String number, String operator, Claim input) {
        return tx.execute(ignored -> {
            var order = store.lock(shop, number);
            if ("delivered".equals(order.status()) || "cancelled".equals(order.status()))
                throw DigitalOrders.conflict("订单已结束，无法认领");
            var current = find(shop, number);
            if (current == null || "resolved".equals(current.status())) throw DigitalOrders.notFound();
            if ("claimed".equals(current.status())) {
                if (operator.equals(current.claimedBy())) return current;
                throw DigitalOrders.conflict("该异常订单已由其他商家人员认领");
            }
            if (input == null || input.buyerProgressCode() == null || !BUYER_PROGRESS.containsKey(input.buyerProgressCode())
                    || input.nextReplyAt() == null || !input.nextReplyAt().isAfter(Instant.now())) {
                throw DigitalShopSettings.bad("请选择买家进度并填写未来答复时间");
            }
            escalateLocked(shop, number);
            jdbc.update("""
                    UPDATE fulfillment_exception_case SET status = 'claimed', claimed_by = ?, claimed_at = CURRENT_TIMESTAMP(6),
                        buyer_progress_code = ?, next_reply_at = ?
                    WHERE shop_id = ? AND order_number = ? AND status = 'open'
                    """, operator, input.buyerProgressCode(), Timestamp.from(input.nextReplyAt()), shop, number);
            return find(shop, number);
        });
    }

    Case find(String shop, String number) {
        return jdbc.query("""
                SELECT exception_kind, status, claimed_by, buyer_progress_code, next_reply_at, escalation_due_at
                FROM fulfillment_exception_case WHERE shop_id = ? AND order_number = ?
                """, (row, index) -> new Case(row.getString(1), row.getString(2), row.getString(3),
                row.getString(4), instant(row.getTimestamp(5)), instant(row.getTimestamp(6))),
                shop, number).stream().findFirst().orElse(null);
    }

    static String buyerProgress(String code) {
        return code == null ? null : BUYER_PROGRESS.get(code);
    }

    private static Instant instant(Timestamp value) { return value == null ? null : value.toInstant(); }

    record Claim(String buyerProgressCode, Instant nextReplyAt) {}
    record Case(String kind, String status, String claimedBy, String buyerProgressCode, Instant nextReplyAt, Instant escalationDueAt) {}
    private record OrderState(String status, String closeKind) {}
    private record Candidate(String shop, String number) {}
    private record Detection(String kind, Timestamp at) {}
}
