package com.commerceai.order;

import com.commerceai.product.DigitalProductFields;
import com.commerceai.upstream.AiviphaoClient;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
class MonitorUpstream {
    private static final String BINDING = "SHA2(CAST(JSON_ARRAY(v.upstream_code, v.upstream_race, v.upstream_sku_json) AS CHAR), 256)";
    private static final String BOUND = """
            FROM product_variant v JOIN product p ON p.id = v.product_id
            LEFT JOIN monitor_inventory i ON i.shop_id = p.tenant_id AND i.variant_id = v.id AND i.binding = """ + BINDING + """

            WHERE p.tenant_id = ? AND p.product_type = 'digital' AND v.delivery_mode IN ('upstream_api', 'local_then_upstream')
              AND v.upstream_code IS NOT NULL AND v.upstream_code <> ''
            """;
    private final JdbcTemplate jdbc;
    private final AiviphaoClient upstream;
    private final DigitalOrderStore orders;
    private final ReentrantLock running = new ReentrantLock();

    MonitorUpstream(JdbcTemplate jdbc, AiviphaoClient upstream, DigitalOrderStore orders) {
        this.jdbc = jdbc;
        this.upstream = upstream;
        this.orders = orders;
    }

    boolean enabled(String shop) { return upstream.availableFor(shop); }

    boolean inspect(String shop, boolean updateStoreStock) {
        orders.recalculateAutomaticStock(shop);
        if (!enabled(shop) || !running.tryLock()) return false;
        try {
            checkConnection(shop);
            checkInventory(shop, updateStoreStock, true);
            return true;
        } finally {
            running.unlock();
        }
    }

    SyncResult syncStockForShop(String shop) {
        orders.recalculateAutomaticStock(shop);
        if (!enabled(shop)) return new SyncResult(0, 0);
        if (!running.tryLock()) throw DigitalOrders.conflict("库存正在检查，请稍后重试");
        try {
            return checkInventory(shop, true, false);
        } finally {
            running.unlock();
        }
    }

    private void checkConnection(String shop) {
        long start = System.nanoTime();
        Long currentBalance;
        try {
            currentBalance = upstream.connect().balanceCents();
        } catch (AiviphaoClient.Failure failure) {
            currentBalance = null;
        }
        jdbc.update("""
                INSERT INTO monitor_run (shop_id, connect_checked_at, connect_ok, connect_ms, balance_cents, balance_checked_at)
                VALUES (?, CURRENT_TIMESTAMP(6), ?, ?, ?, IF(? IS NULL, NULL, CURRENT_TIMESTAMP(6))) AS sample
                ON DUPLICATE KEY UPDATE connect_checked_at = sample.connect_checked_at, connect_ok = sample.connect_ok,
                    connect_ms = sample.connect_ms, balance_cents = COALESCE(sample.balance_cents, monitor_run.balance_cents),
                    balance_checked_at = COALESCE(sample.balance_checked_at, monitor_run.balance_checked_at)
                """, shop, currentBalance != null, (int) Duration.ofNanos(System.nanoTime() - start).toMillis(),
                currentBalance, currentBalance);
    }

    private SyncResult checkInventory(String shop, boolean updateStoreStock, boolean bounded) {
        var variants = jdbc.query("SELECT p.id, v.id, v.upstream_code, v.upstream_race, v.upstream_sku_json, " + BINDING
                + " AS binding, v.delivery_mode, v.upstream_binding_version " + BOUND
                + " ORDER BY i.checked_at, p.published DESC, v.id" + (bounded ? " LIMIT 24" : ""),
                (row, index) -> new Variant(row.getString(1), row.getString(2), row.getString(3), row.getString(4),
                        row.getString(5), row.getString(6), row.getString(7), row.getLong(8)), shop);
        long deadline = System.nanoTime() + Duration.ofSeconds(25).toNanos();
        int synced = 0;
        int failed = 0;
        for (Variant variant : variants) {
            if (Thread.currentThread().isInterrupted() || (bounded && System.nanoTime() >= deadline)) break;
            Instant sampledAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
            Integer count = inventoryCount(variant);
            recordInventory(shop, variant, count);
            boolean writeBack = updateStoreStock;
            if (count != null && (!writeBack || orders.syncUpstreamStock(shop, variant.product(), variant.id(),
                    variant.code(), variant.race(), variant.sku(), count, sampledAt, variant.bindingVersion()))) synced++;
            else failed++;
        }
        return new SyncResult(synced, failed);
    }

    private Integer inventoryCount(Variant variant) {
        try {
            var data = upstream.inventory(variant.code(), variant.race(), DigitalProductFields.sku(variant.sku()));
            String count = data.path("count").asString("");
            if (!count.matches("[0-9]{1,10}")) return null;
            return (int) Math.min(Long.parseLong(count), 999_999);
        } catch (AiviphaoClient.Failure failure) {
            return failure.emptyInventory() ? 0 : null;
        }
    }

    private void recordInventory(String shop, Variant variant, Integer count) {
        jdbc.update("""
                INSERT INTO monitor_inventory (shop_id, variant_id, binding, checked_at, successful_at, stock, ok)
                VALUES (?, ?, ?, CURRENT_TIMESTAMP(6), IF(? IS NULL, NULL, CURRENT_TIMESTAMP(6)), ?, ?) AS sample
                ON DUPLICATE KEY UPDATE checked_at = sample.checked_at, ok = sample.ok,
                    successful_at = IF(monitor_inventory.binding = sample.binding,
                        COALESCE(sample.successful_at, monitor_inventory.successful_at), sample.successful_at),
                    stock = IF(monitor_inventory.binding = sample.binding, COALESCE(sample.stock, monitor_inventory.stock), sample.stock),
                    binding = sample.binding
                """, shop, variant.id(), variant.binding(), count, count, count != null);
    }

    List<Inventory> inventory(String shop) {
        return jdbc.query("""
                SELECT v.id, p.id, p.name, v.name, i.stock, i.checked_at IS NOT NULL,
                    i.ok AND i.checked_at >= TIMESTAMPADD(MINUTE, -15, CURRENT_TIMESTAMP(6)) AS fresh
                """ + BOUND + " AND p.published = TRUE ORDER BY p.name, v.position, v.id", (row, index) ->
                new Inventory(row.getString(1), row.getString(2), row.getString(3) + " / " + row.getString(4),
                        row.getObject(5, Integer.class), row.getBoolean(6), row.getBoolean(7)), shop);
    }

    Connection connection(String shop) {
        return jdbc.query("""
                SELECT connect_checked_at, connect_ok, connect_ms, balance_cents, balance_checked_at
                FROM monitor_run WHERE shop_id = ?
                """, (row, index) -> new Connection(row.getTimestamp(1) == null ? null : row.getTimestamp(1).toInstant(),
                row.getObject(2, Boolean.class), row.getObject(3, Integer.class), row.getObject(4, Long.class),
                row.getTimestamp(5) == null ? null : row.getTimestamp(5).toInstant()), shop).stream().findFirst()
                .orElseGet(() -> new Connection(null, null, null, null, null));
    }

    record Connection(Instant checkedAt, Boolean ok, Integer durationMs, Long balanceCents, Instant balanceCheckedAt) {}
    record Inventory(String variant, String product, String name, Integer count, boolean checked, boolean fresh) {}
    record SyncResult(int synced, int failed) {}
    private record Variant(String product, String id, String code, String race, String sku, String binding, String mode,
                           long bindingVersion) {}
}
