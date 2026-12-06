package com.commerceai.order;

import jakarta.annotation.PreDestroy;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Service
class MonitorNotifications {
    private static final int MAX_ATTEMPTS = 5;
    private final JdbcTemplate jdbc;
    private final MerchantNotifyService notify;
    private final boolean enabled;
    private final AtomicBoolean working = new AtomicBoolean();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(Thread.ofVirtual().name("monitor-notify").factory());

    MonitorNotifications(JdbcTemplate jdbc, MerchantNotifyService notify,
                         @Value("${xinghe.monitor.webhook-enabled:true}") boolean enabled) {
        this.jdbc = jdbc;
        this.notify = notify;
        this.enabled = enabled;
    }

    boolean enabled() { return enabled; }

    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
    void paymentMarked(MerchantNotifyService.PaymentMarked event) {
        enqueue(event.shop(), "星河商城待核款", event.description() + "\n订单：" + event.number(),
                "digital/orders/" + event.number(), "blue");
    }

    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
    void orderAlert(MerchantNotifyService.OrderAlert event) {
        enqueue(event.shop(), event.title(), event.text() + "\n订单：" + event.number(), "digital/orders/" + event.number(), "red");
    }

    void enqueue(String shop, String title, String text, String route, String color) {
        enqueue(shop, title, text, route, color, null);
    }

    void enqueue(String shop, String title, String text, String route, String color, String category) {
        jdbc.update("""
                INSERT INTO monitor_notification (shop_id, title, detail, route, color, alert_category) VALUES (?, ?, ?, ?, ?, ?)
                """, shop, title, text, route, color, category);
    }

    void enqueueException(String shop, String number, boolean escalation, String key) {
        jdbc.update("""
                INSERT INTO monitor_notification (shop_id, title, detail, route, color, event_key)
                VALUES (?, ?, ?, ?, 'red', ?)
                ON DUPLICATE KEY UPDATE event_key = monitor_notification.event_key
                """, shop, escalation ? "已付款待交付异常尚未认领" : "已付款订单需要处理",
                "请在商家后台查看并处理订单 " + number, "digital/orders/" + number, key);
    }

    List<Delivery> recent(String shop) {
        return jdbc.query("""
                SELECT id, title, status, attempts, created_at FROM monitor_notification WHERE shop_id = ?
                ORDER BY (status = 'failed') DESC, id DESC LIMIT 20
                """, (row, index) -> new Delivery(row.getLong(1), row.getString(2), row.getString(3), row.getInt(4),
                row.getTimestamp(5).toInstant()), shop);
    }

    boolean retry(String shop, long id) {
        return jdbc.update("""
                UPDATE monitor_notification SET status = 'pending', attempts = 0, next_at = CURRENT_TIMESTAMP(6)
                WHERE shop_id = ? AND id = ? AND status IN ('failed', 'waiting_config')
                """, shop, id) == 1;
    }

    @Scheduled(initialDelay = 5_000, fixedDelay = 10_000)
    void schedule() {
        if (!enabled || !working.compareAndSet(false, true)) return;
        worker.execute(() -> {
            try {
                sendDue();
            } catch (RuntimeException error) {
                org.slf4j.LoggerFactory.getLogger(MonitorNotifications.class).warn("Monitor notification queue could not be processed");
            } finally {
                working.set(false);
            }
        });
    }

    void sendDue() {
        List<Message> due = jdbc.query("""
                SELECT n.id, n.shop_id, n.title, n.detail, n.route, n.color, n.attempts, n.event_key
                FROM monitor_notification n JOIN platform_shop s ON s.id = n.shop_id
                WHERE (s.enabled = TRUE OR n.event_key LIKE 'fulfillment:%') AND n.status IN ('pending', 'sending', 'waiting_config') AND n.next_at <= CURRENT_TIMESTAMP(6)
                  AND NOT EXISTS (SELECT 1 FROM monitor_notification earlier
                    WHERE earlier.shop_id = n.shop_id AND earlier.alert_category = n.alert_category AND earlier.id < n.id
                      AND earlier.status IN ('pending', 'sending', 'waiting_config'))
                ORDER BY n.next_at, n.id LIMIT 8
                """, (row, index) -> new Message(row.getLong(1), row.getString(2), row.getString(3), row.getString(4),
                row.getString(5), row.getString(6), row.getInt(7), row.getString(8)));
        for (Message message : due) {
            if (Thread.currentThread().isInterrupted()) return;
            String token = UUID.randomUUID().toString();
            if (jdbc.update("""
                    UPDATE monitor_notification SET status = 'sending', claim_token = ?,
                        next_at = TIMESTAMPADD(SECOND, 45, CURRENT_TIMESTAMP(6))
                    WHERE id = ? AND status IN ('pending', 'sending', 'waiting_config') AND next_at <= CURRENT_TIMESTAMP(6)
                    """, token, message.id()) == 0) continue;

            var result = message.eventKey() != null && message.eventKey().startsWith("fulfillment:escalation:")
                    ? notify.deliver(message.shop(), message.title(), message.detail(), message.route(), message.color(), true)
                    : notify.deliver(message.shop(), message.title(), message.detail(), message.route(), message.color());
            int attempts = message.attempts() + 1;
            switch (result) {
                case SENT -> jdbc.update("""
                        UPDATE monitor_notification SET status = 'sent', sent_at = CURRENT_TIMESTAMP(6), attempts = ?, claim_token = NULL
                        WHERE id = ? AND claim_token = ?
                        """, attempts, message.id(), token);
                case UNCONFIGURED -> defer(message.id(), token, "waiting_config", message.attempts(), 300);
                case FAILED -> defer(message.id(), token, attempts >= MAX_ATTEMPTS ? "failed" : "pending", attempts,
                        30 * (1 << Math.min(attempts - 1, MAX_ATTEMPTS - 1)));
            }
            if (result != MerchantNotifyService.Result.UNCONFIGURED && !pace()) return;
        }
    }

    private void defer(long id, String token, String status, int attempts, int delaySeconds) {
        jdbc.update("""
                UPDATE monitor_notification SET status = ?, attempts = ?, claim_token = NULL,
                    next_at = TIMESTAMPADD(SECOND, ?, CURRENT_TIMESTAMP(6)) WHERE id = ? AND claim_token = ?
                """, status, attempts, delaySeconds, id, token);
    }

    private static boolean pace() {
        try {
            Thread.sleep(250);
            return true;
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    @PreDestroy
    void stop() { worker.shutdownNow(); }

    record Delivery(long id, String title, String status, int attempts, Instant createdAt) {}
    private record Message(long id, String shop, String title, String detail, String route, String color, int attempts, String eventKey) {}
}
