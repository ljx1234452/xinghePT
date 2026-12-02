package com.commerceai.order;

import com.commerceai.product.DigitalProductFields;
import com.commerceai.upstream.AiviphaoClient;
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
    private final AiviphaoClient upstream;
    private final DigitalShopSettings settings;
    private final MerchantNotifyService notify;
    private final DigitalOrderStore store;

    UpstreamScheduler(JdbcTemplate jdbc, DigitalOrders orders, DigitalFulfillment fulfillment, AiviphaoClient upstream,
                      DigitalShopSettings settings, MerchantNotifyService notify, DigitalOrderStore store) {
        this.jdbc = jdbc;
        this.orders = orders;
        this.fulfillment = fulfillment;
        this.upstream = upstream;
        this.settings = settings;
        this.notify = notify;
        this.store = store;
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
                if (item.late() && !"delivered".equals(result.status()) && !"fulfill_failed".equals(result.status())
                        && jdbc.update("""
                                UPDATE mall_order SET upstream_alerted_at = CURRENT_TIMESTAMP(6)
                                WHERE number = ? AND upstream_alerted_at IS NULL
                                  AND status IN ('fulfilling', 'reconcile_required', 'delivering')
                                """, item.number()) == 1) {
                    notify.sendAsync(item.shop(), "星河商城采购待核对", "请检查订单 " + item.number() + " 的原采购记录。");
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

    @Scheduled(cron = "0 0 9 * * ?", zone = "Asia/Shanghai")
    void balance() {
        String shop = upstream.shopId();
        if (!upstream.availableFor(shop)) return;
        try {
            var balance = upstream.connect();
            if (balance.balanceCents() < settings.get(shop).lowBalanceThresholdCents()) {
                notify.sendAsync(shop, "星河商城上游余额偏低", "剩余余额 ¥" + java.math.BigDecimal.valueOf(balance.balanceCents(), 2));
            }
        } catch (AiviphaoClient.Failure error) {
            LOG.warn("Upstream balance check failed for shop {}", shop);
        }
    }

    @Scheduled(fixedDelay = 300_000, initialDelay = 60_000)
    void syncStock() {
        String shop = upstream.shopId();
        if (!upstream.availableFor(shop)) return;
        syncStockForShop(shop);
    }

    SyncResult syncStockForShop(String shop) {
        if (!upstream.availableFor(shop)) return new SyncResult(0, 0);
        var variants = jdbc.query("""
                SELECT v.product_id, v.id, v.upstream_code, v.upstream_race, v.upstream_sku_json
                FROM product_variant v JOIN product p ON p.id = v.product_id
                WHERE p.tenant_id = ? AND p.product_type = 'digital'
                  AND v.delivery_mode = 'upstream_api'
                  AND v.upstream_code IS NOT NULL AND v.upstream_code <> ''
                """, (row, index) -> new BoundVariant(row.getString(1), row.getString(2), row.getString(3),
                row.getString(4), row.getString(5)), shop);
        int synced = 0;
        int failed = 0;
        for (var variant : variants) {
            try {
                var data = upstream.inventory(variant.code(), variant.race(), DigitalProductFields.sku(variant.skuJson()));
                int count = data.path("count").asInt(-1);
                if (count < 0) {
                    failed++;
                    continue;
                }
                if (store.syncUpstreamStock(shop, variant.productId(), variant.variantId(), variant.code(),
                        variant.race(), variant.skuJson(), Math.clamp(count, 0, 999_999))) synced++;
                else failed++;
            } catch (RuntimeException error) {
                failed++;
                LOG.warn("Upstream stock sync failed for variant {}: {}", variant.variantId(), error.getMessage());
            }
        }
        return new SyncResult(synced, failed);
    }

    private record Due(String shop, String number, boolean late) {}
    private record BoundVariant(String productId, String variantId, String code, String race, String skuJson) {}
    record SyncResult(int synced, int failed) {}
}
