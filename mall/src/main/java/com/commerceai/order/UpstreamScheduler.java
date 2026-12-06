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
    UpstreamScheduler(JdbcTemplate jdbc, DigitalOrders orders, DigitalFulfillment fulfillment) {
        this.jdbc = jdbc;
        this.orders = orders;
        this.fulfillment = fulfillment;
    }

    @Scheduled(fixedDelay = 30_000, initialDelay = 15_000)
    void reconcile() {
        var due = jdbc.query("""
                SELECT shop_id, number
                FROM mall_order WHERE order_type = 'digital' AND delivery_mode = 'upstream_api'
                  AND status IN ('fulfilling', 'reconcile_required', 'delivering') AND upstream_request_no IS NOT NULL
                  AND upstream_next_check_at <= CURRENT_TIMESTAMP(6)
                ORDER BY upstream_next_check_at LIMIT 12
                """, (row, index) -> new Due(row.getString(1), row.getString(2)));
        for (var item : due) {
            try {
                fulfillment.reconcile(item.shop(), item.number(), false);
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
                """, (row, index) -> new Due(row.getString(1), row.getString(2)));
        for (var item : due) {
            try {
                orders.expire(item.shop(), item.number());
            } catch (RuntimeException error) {
                LOG.warn("Digital expiry failed for order {}", item.number());
            }
        }
    }

    private record Due(String shop, String number) {}
}
