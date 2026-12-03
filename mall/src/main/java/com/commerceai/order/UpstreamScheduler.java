package com.commerceai.order;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
class UpstreamScheduler {
    private static final Logger LOG = LoggerFactory.getLogger(UpstreamScheduler.class);
    private final JdbcTemplate jdbc;
    private final DigitalOrders orders;
    private final DigitalFulfillment fulfillment;
    private final MonitorNotifications notify;
    private final org.springframework.transaction.support.TransactionTemplate transactions;

    UpstreamScheduler(JdbcTemplate jdbc, DigitalOrders orders, DigitalFulfillment fulfillment, MonitorNotifications notify,
                      org.springframework.transaction.support.TransactionTemplate transactions) {
        this.jdbc = jdbc;
        this.orders = orders;
        this.fulfillment = fulfillment;
        this.notify = notify;
        this.transactions = transactions;
    }

    @Scheduled(fixedDelay = 30_000, initialDelay = 15_000)
    void reconcile() {
        var due = jdbc.query("""
                SELECT shop_id, number,
                       upstream_attempt_started_at < TIMESTAMPADD(MINUTE, -30, CURRENT_TIMESTAMP(6))
                           AND upstream_alerted_at IS NULL AS late
                FROM mall_order WHERE order_type = 'digital' AND delivery_mode = 'upstream_api'
                  AND status IN ('fulfilling', 'reconcile_required', 'delivering') AND upstream_request_no IS NOT NULL
                  AND upstream_next_check_at <= CURRENT_TIMESTAMP(6)
                ORDER BY upstream_next_check_at LIMIT 12
                """, (row, index) -> new Due(row.getString(1), row.getString(2), row.getBoolean(3)));
        for (var item : due) {
            try {
                var result = fulfillment.reconcile(item.shop(), item.number(), false);
                if (item.late() && !"delivered".equals(result.status()) && !"fulfill_failed".equals(result.status())) {
                    transactions.executeWithoutResult(transaction -> {
                        if (jdbc.update("""
                                UPDATE mall_order SET upstream_alerted_at = CURRENT_TIMESTAMP(6)
                                WHERE shop_id = ? AND number = ? AND upstream_alerted_at IS NULL
                                  AND status IN ('fulfilling', 'reconcile_required', 'delivering')
                                """, item.shop(), item.number()) == 1) {
                            notify.enqueue(item.shop(), "星河商城采购待核对", "请检查订单 " + item.number() + " 的原采购记录。",
                                    "digital/orders/" + item.number(), "red");
                        }
                    });
                }
            } catch (RuntimeException error) {
                LOG.warn("Digital reconciliation failed for order {}", item.number());
            }
        }
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 30_000)
    void expireUnpaid() {
        var due = jdbc.query("""
                SELECT shop_id, number FROM mall_order WHERE order_type = 'digital' AND status = 'unpaid'
                  AND created_at <= TIMESTAMPADD(MINUTE, -30, CURRENT_TIMESTAMP(6))
                ORDER BY created_at LIMIT 50
                """, (row, index) -> new Due(row.getString(1), row.getString(2), false));
        for (var item : due) {
            try {
                orders.expire(item.shop(), item.number());
            } catch (RuntimeException error) {
                LOG.warn("Digital expiry failed for order {}", item.number());
            }
        }
    }

    private record Due(String shop, String number, boolean late) {}
}
