package com.commerceai.order;

import com.commerceai.product.PublicCatalogChanged;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

@Repository
public class DigitalOrderStore {
    private static final String ORDERS = """
            SELECT o.*, q.label AS payment_qr_label, i.shop_name, i.product_id, i.variant_id, i.item_name, i.variant_name, i.quantity
            FROM mall_order o JOIN mall_order_line i ON i.order_number = o.number AND i.line_number = 1
            LEFT JOIN shop_payment_qr q ON q.id = o.payment_qr_id AND q.shop_id = o.shop_id
            WHERE o.order_type = 'digital'
            """;
    private static final TypeReference<Map<String, String>> INPUTS = new TypeReference<>() {};
    private final JdbcTemplate jdbc;
    private final JsonMapper json;
    private final ApplicationEventPublisher events;

    public DigitalOrderStore(JdbcTemplate jdbc, JsonMapper json, ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.json = json;
        this.events = events;
    }

    Row lock(String shop, String number) {
        return orders("AND o.shop_id = ? AND o.number = ? FOR UPDATE OF o", shop, number).stream()
                .findFirst().orElseThrow(DigitalOrders::notFound);
    }

    Row lockByNumber(String number) {
        return orders("AND o.number = ? FOR UPDATE OF o", number).stream().findFirst().orElseThrow(DigitalOrders::notFound);
    }

    List<Row> orders(String scope, Object... args) {
        return jdbc.query(ORDERS + " " + scope, this::map, args);
    }

    Optional<PublicOrderLookupView> guestProgress(String number, String phone, String shop) {
        String sql = """
                SELECT o.number, o.status, i.item_name, i.variant_name, i.quantity, o.total_cents,
                       o.created_at, o.buyer_marked_paid_at, o.confirmed_paid_at, o.delivered_at,
                       (o.status = 'delivered' AND o.delivery_kind = 'card_secret'
                        AND o.guest_query_token_hash IS NOT NULL AND o.delivery_secret IS NOT NULL) AS can_view_secret
                FROM mall_order o JOIN mall_order_line i ON i.order_number = o.number AND i.line_number = 1
                WHERE o.order_type = 'digital' AND o.customer_id IS NULL AND o.number = ? AND o.buyer_phone = ?
                """;
        if (shop != null) sql += " AND o.shop_id = ?";
        // Bind directly so JDBC template parameter tracing cannot log the buyer's lookup inputs.
        return jdbc.query(sql, statement -> {
            statement.setString(1, number);
            statement.setString(2, phone);
            if (shop != null) statement.setString(3, shop);
        }, (row, index) -> new PublicOrderLookupView(row.getString("number"),
                row.getString("status"), row.getString("item_name"), row.getString("variant_name"),
                row.getInt("quantity"), row.getLong("total_cents"), instant(row, "created_at"),
                instant(row, "buyer_marked_paid_at"), instant(row, "confirmed_paid_at"),
                instant(row, "delivered_at"), row.getBoolean("can_view_secret"))).stream().findFirst();
    }

    private Row map(ResultSet row, int index) throws SQLException {
        return new Row(row.getString("number"), row.getString("shop_id"), row.getString("shop_name"),
                row.getString("customer_id"), row.getString("guest_query_token_hash"), row.getString("status"),
                row.getString("product_id"), row.getString("variant_id"), row.getString("item_name"),
                row.getString("variant_name"), row.getInt("quantity"), row.getLong("total_cents"),
                row.getString("buyer_phone"), row.getString("payment_channel"),
                json.readValue(row.getString("buyer_inputs_json"), INPUTS),
                json.readValue(row.getString("digital_snapshot"), Snapshot.class),
                row.getString("delivery_mode"), row.getString("delivery_kind"), row.getString("delivery_secret"),
                row.getString("delivery_note"), instant(row, "created_at"), instant(row, "buyer_marked_paid_at"),
                instant(row, "confirmed_paid_at"), instant(row, "delivered_at"), row.getString("delivery_verified_by"),
                row.getString("delivery_verification_note"), row.getString("upstream_app_id"),
                row.getString("upstream_request_no"), row.getString("upstream_trade_no"),
                row.getObject("upstream_cost_cents", Long.class), row.getString("upstream_status"),
                row.getString("upstream_error"), instant(row, "upstream_next_check_at"), row.getString("upstream_resolved_by"),
                instant(row, "upstream_resolved_at"), row.getString("upstream_resolution_note"),
                row.getString("payment_qr_id"), row.getString("payment_qr_label"), row.getString("legacy_qr_url"),
                instant(row, "merchant_viewed_at"), instant(row, "closed_at"), row.getString("close_kind"),
                row.getString("cancel_reason"), row.getString("refund_previous_status"), row.getString("stock_reserve_source"));
    }

    private static Instant instant(ResultSet row, String column) throws SQLException {
        var value = row.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    void reduceStock(String shop, String product, String variant, String orderNumber, int quantity) {
        var current = jdbc.query("SELECT delivery_mode, upstream_code, upstream_race, upstream_sku_json FROM product_variant WHERE product_id = ? AND id = ?",
                (row, index) -> new ReservationVariant(row.getString(1), row.getString(2), row.getString(3), row.getString(4)), product, variant)
                .stream().findFirst().orElseThrow(DigitalOrders::notFound);
        String source;
        String key;
        if ("manual".equals(current.mode())) {
            source = "manual"; key = null;
        } else {
            int local = 0;
            if ("local_pool".equals(current.mode()) || "local_then_upstream".equals(current.mode())) {
                int exclusive = jdbc.queryForObject("SELECT COUNT(*) FROM local_card_key WHERE shop_id = ? AND product_id = ? AND variant_id = ? AND status = 'available'", Integer.class, shop, product, variant);
                int shared = jdbc.queryForObject("SELECT COUNT(*) FROM local_card_key WHERE shop_id = ? AND product_id = ? AND variant_id IS NULL AND status = 'available'", Integer.class, shop, product);
                local = exclusive + shared;
            }
            if (local >= quantity) {
                source = "local";
                key = "local-exclusive:" + variant;
                reserveLocalCards(shop, product, variant, orderNumber, quantity);
            } else if ("local_then_upstream".equals(current.mode()) || "upstream_api".equals(current.mode())) {
                if (current.code() == null || current.code().isBlank()) throw DigitalOrders.conflict("上游库存未核验，请稍后重试");
                source = "upstream";
                key = "upstream:" + jdbc.queryForObject("SELECT SHA2(CAST(JSON_ARRAY(?, ?, ?, ?) AS CHAR), 256)", String.class,
                        shop, current.code(), current.race(), current.sku());
                var sample = jdbc.query("SELECT upstream_stock_snapshot, upstream_stock_checked_at, upstream_stock_version FROM product_variant WHERE product_id = ? AND id = ? FOR UPDATE",
                        (row, index) -> new UpstreamSample(row.getObject(1, Integer.class), row.getTimestamp(2) == null ? null : row.getTimestamp(2).toInstant(), row.getLong(3)), product, variant)
                        .stream().findFirst().orElseThrow(DigitalOrders::notFound);
                if (sample.stock() == null || sample.checkedAt() == null || sample.checkedAt().isBefore(Instant.now().minusSeconds(900)))
                    throw DigitalOrders.conflict("上游库存核验已过期，请稍后重试");
                Long active = jdbc.queryForObject("""
                        SELECT COALESCE(SUM(i.quantity),0) FROM mall_order o JOIN mall_order_line i ON i.order_number = o.number AND i.line_number = 1
                        WHERE o.shop_id = ? AND o.order_type = 'digital' AND o.stock_reserve_source = 'upstream'
                          AND o.stock_reserve_binding_key IN (?, CONCAT('legacy-both:upstream:', ?))
                          AND o.stock_reserve_state IN ('reserved','consumed_upstream')
                          AND (o.stock_reserve_state = 'consumed_upstream' AND COALESCE(o.stock_reserve_snapshot_stock,0) - ? < i.quantity
                            OR o.stock_reserve_state = 'reserved' AND (o.status IN ('unpaid','paid_pending_confirm','fulfill_failed','refund_pending','fulfilling','reconcile_required')
                              OR (o.status = 'delivering' AND o.upstream_trade_no IS NULL)))
                        """, Long.class, shop, key.substring("upstream:".length()), key.substring("upstream:".length()), sample.stock());
                if ((long) sample.stock() - (active == null ? 0L : active) < quantity)
                    throw DigitalOrders.conflict("上游可售库存不足，请调整数量");
            } else throw DigitalOrders.conflict("本地库存不足，请调整购买数量");
        }
        var snapshot = source.equals("upstream") ? jdbc.query("SELECT upstream_stock_version, upstream_stock_snapshot FROM product_variant WHERE product_id = ? AND id = ?",
                (row, index) -> new UpstreamSample(row.getObject(2, Integer.class), null, row.getLong(1)), product, variant).getFirst() : null;
        jdbc.update("UPDATE mall_order SET stock_reserve_source = ?, stock_reserve_state = 'reserved', stock_reserve_binding_key = ?, stock_reserve_snapshot_version = ?, stock_reserve_snapshot_stock = ? WHERE number = ?",
                source, source.equals("upstream") ? key : source.equals("local") ? key : null,
                snapshot == null ? null : snapshot.version(), snapshot == null ? null : snapshot.stock(), orderNumber);
        if (source.equals("manual")) jdbc.update("UPDATE product_variant SET stock = stock - ? WHERE product_id = ? AND id = ? AND stock >= ?", quantity, product, variant, quantity);
        recalculateProductStock(shop, product);
    }

    private void reserveLocalCards(String shop, String product, String variant, String order, int quantity) {
        var exclusive = jdbc.query("""
                SELECT id FROM local_card_key WHERE shop_id = ? AND product_id = ? AND variant_id = ? AND status = 'available'
                ORDER BY created_at, id LIMIT ? FOR UPDATE
                """, (row, index) -> row.getString(1), shop, product, variant, quantity);
        int remaining = quantity - exclusive.size();
        var shared = remaining == 0 ? List.<String>of() : jdbc.query("""
                SELECT id FROM local_card_key WHERE shop_id = ? AND product_id = ? AND variant_id IS NULL AND status = 'available'
                ORDER BY created_at, id LIMIT ? FOR UPDATE
                """, (row, index) -> row.getString(1), shop, product, remaining);
        if (exclusive.size() + shared.size() < quantity) throw DigitalOrders.conflict("本地库存刚刚发生变化，请重试");
        for (String id : java.util.stream.Stream.concat(exclusive.stream(), shared.stream()).toList())
            jdbc.update("UPDATE local_card_key SET status = 'reserved', order_number = ? WHERE id = ? AND status = 'available'", order, id);
    }

    private record ReservationVariant(String mode, String code, String race, String sku) {}
    private record UpstreamSample(Integer stock, Instant checkedAt, long version) {}
    private record SampleTime(Instant value) {}

    void cancel(Row order, String kind, String reason) {
        jdbc.update("""
                UPDATE mall_order SET status = 'cancelled', closed_at = CURRENT_TIMESTAMP(6), close_kind = ?,
                    cancel_reason = ?, upstream_next_check_at = NULL, refund_previous_status = NULL, refund_started_at = NULL
                WHERE number = ?
                """, kind, reason, order.number());
        if (!lockProduct(order.shop(), order.product())) return;
        jdbc.update("UPDATE mall_order SET stock_reserve_state = 'released' WHERE number = ? AND stock_reserve_state IN ('reserved','consumed_upstream')", order.number());
        jdbc.update("UPDATE local_card_key SET status = 'available', order_number = NULL WHERE order_number = ? AND status = 'reserved'", order.number());
        if ("manual".equals(order.mode()) && "manual".equals(order.reserveSource()))
            jdbc.update("UPDATE product_variant SET stock = stock + ? WHERE product_id = ? AND id = ?",
                    order.quantity(), order.product(), order.variant());
        recalculateProductStock(order.shop(), order.product());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    boolean syncUpstreamStock(String shop, String product, String variant, String code, String race, String sku, int count, Instant sampledAt) {
        if (!lockProduct(shop, product)) return false;
        Instant currentSample = jdbc.query("SELECT upstream_stock_checked_at FROM product_variant WHERE product_id = ? AND id = ? AND upstream_code = ? AND upstream_race <=> ? AND upstream_sku_json <=> ? FOR UPDATE",
                (row, index) -> new SampleTime(row.getTimestamp(1) == null ? null : row.getTimestamp(1).toInstant()), product, variant, code, race, sku)
                .stream().findFirst().map(SampleTime::value).orElse(null);
        if (currentSample != null && !currentSample.isBefore(sampledAt)) return false;
        int updated = jdbc.update("""
                UPDATE product_variant SET upstream_stock_snapshot = ?, upstream_stock_checked_at = ?, upstream_stock_version = upstream_stock_version + 1
                WHERE product_id = ? AND delivery_mode IN ('upstream_api','local_then_upstream')
                  AND upstream_code = ? AND upstream_race <=> ? AND upstream_sku_json <=> ?
                  AND (upstream_stock_checked_at IS NULL OR upstream_stock_checked_at < ?)
                """, count, sampledAt, product, code, race, sku, sampledAt);
        if (updated == 0) return false;
        recalculateProductStock(shop, product);
        return true;
    }

    boolean syncUpstreamStock(String shop, String product, String variant, String code, String race, String sku, int count) {
        return syncUpstreamStock(shop, product, variant, code, race, sku, count, Instant.now());
    }

    private static final String ACTIVE_RESERVATION = """
            AND (o.status IN ('unpaid','paid_pending_confirm','fulfill_failed','refund_pending','fulfilling','reconcile_required')
              OR (o.status = 'delivering' AND (o.delivery_mode <> 'upstream_api' OR o.upstream_trade_no IS NULL)))
            """;

    private void recalculateProductStock(String shop, String product) {
        var variants = jdbc.query("""
                SELECT id, delivery_mode, delivery_kind, upstream_code, upstream_race, upstream_sku_json,
                       upstream_stock_snapshot, upstream_stock_checked_at, upstream_stock_version, stock FROM product_variant WHERE product_id = ? ORDER BY id
                """, (row, index) -> new StockVariant(row.getString(1), row.getString(2), row.getString(3),
                row.getString(4), row.getString(5), row.getString(6), row.getObject(7, Integer.class),
                row.getTimestamp(8) == null ? null : row.getTimestamp(8).toInstant(), row.getLong(9), row.getInt(10)), product);
        int sharedAvailable = jdbc.queryForObject("SELECT COUNT(*) FROM local_card_key WHERE shop_id = ? AND product_id = ? AND variant_id IS NULL AND status = 'available'", Integer.class, shop, product);
        int sharedNet = Math.max(0, sharedAvailable - legacyLocalSharedReserved(shop, product));
        var upstreamPools = new java.util.HashMap<String, Integer>();
        var freshest = new java.util.HashMap<String, StockVariant>();
        for (StockVariant v : variants) if (v.code() != null && !v.code().isBlank() && v.snapshot() != null) {
            String key = shop + "|" + v.code() + "|" + Objects.toString(v.race(), "") + "|" + Objects.toString(v.sku(), "");
            freshest.merge(key, v, (left, right) -> left.checkedAt() == null || right.checkedAt() != null && right.checkedAt().isAfter(left.checkedAt()) ? right : left);
        }
        int exclusiveTotal = 0;
        int manualTotal = 0;
        for (StockVariant v : variants) {
            if ("manual".equals(v.mode())) { manualTotal = Math.addExact(manualTotal, v.stock()); continue; }
            boolean localMode = "local_pool".equals(v.mode()) || "local_then_upstream".equals(v.mode());
            int exclusiveNet = 0;
            if (localMode) {
                int avail = jdbc.queryForObject("SELECT COUNT(*) FROM local_card_key WHERE shop_id = ? AND product_id = ? AND variant_id = ? AND status = 'available'", Integer.class, shop, product, v.id());
                exclusiveNet = Math.max(0, avail - legacyLocalReserved(shop, product, v.id()));
                exclusiveTotal = Math.addExact(exclusiveTotal, exclusiveNet);
            }
            int localNet = localMode ? Math.addExact(exclusiveNet, sharedNet) : 0;
            int upstreamNet = 0;
            if (v.code() != null && !v.code().isBlank() && v.snapshot() != null
                    && ("upstream_api".equals(v.mode()) || "local_then_upstream".equals(v.mode()))) {
                String key = shop + "|" + v.code() + "|" + Objects.toString(v.race(), "") + "|" + Objects.toString(v.sku(), "");
                String dbKey = jdbc.queryForObject("SELECT SHA2(CAST(JSON_ARRAY(?, ?, ?, ?) AS CHAR), 256)", String.class,
                        shop, v.code(), v.race(), v.sku());
                StockVariant latest = freshest.get(key);
                int poolCount = latest == null ? v.snapshot() : latest.snapshot();
                int net = Math.max(0, poolCount - reservedUpstream(shop, product, dbKey, poolCount));
                upstreamNet = net;
                upstreamPools.put(key, net);
            }
            int stock = switch (v.mode()) {
                case "local_pool" -> localNet;
                case "upstream_api" -> upstreamNet;
                case "local_then_upstream" -> Math.max(localNet, upstreamNet);
                default -> v.stock();
            };
            jdbc.update("UPDATE product_variant SET stock = ? WHERE product_id = ? AND id = ?", stock, product, v.id());
        }
        int productStock = Math.addExact(Math.addExact(exclusiveTotal, sharedNet), manualTotal);
        for (int n : upstreamPools.values()) productStock = Math.addExact(productStock, n);
        jdbc.update("UPDATE product SET stock = ?, updated_at = GREATEST(CURRENT_TIMESTAMP(6), TIMESTAMPADD(MICROSECOND, 1, updated_at)) WHERE tenant_id = ? AND id = ?",
                productStock, shop, product);
        events.publishEvent(new PublicCatalogChanged(shop));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    void recalculateAutomaticStock(String shop) {
        var products = jdbc.queryForList("""
                SELECT DISTINCT p.id FROM product p JOIN product_variant v ON v.product_id = p.id
                WHERE p.tenant_id = ? AND p.product_type = 'digital'
                  AND v.delivery_mode IN ('local_pool','local_then_upstream','upstream_api') ORDER BY p.id
                """, String.class, shop);
        for (String product : products) {
            if (lockProduct(shop, product)) recalculateProductStock(shop, product);
        }
    }

    public void recalculateProduct(String shop, String product) {
        if (lockProduct(shop, product)) recalculateProductStock(shop, product);
    }

    private int reservedUpstream(String shop, String product, String binding, int snapshotStock) {
        Integer count = jdbc.queryForObject("""
                SELECT COALESCE(SUM(i.quantity),0) FROM mall_order o JOIN mall_order_line i ON i.order_number = o.number AND i.line_number = 1
                WHERE o.shop_id = ? AND o.order_type = 'digital' AND i.product_id = ?
                  AND o.stock_reserve_source = 'upstream'
                  AND o.stock_reserve_binding_key IN (?, CONCAT('legacy-both:upstream:', ?))
                  AND ((o.stock_reserve_state = 'reserved' AND (o.status IN ('unpaid','paid_pending_confirm','fulfill_failed','refund_pending','fulfilling','reconcile_required')
                         OR (o.status = 'delivering' AND o.upstream_trade_no IS NULL)))
                    OR (o.stock_reserve_state = 'consumed_upstream' AND
                        COALESCE(o.stock_reserve_snapshot_stock,0) - ? < i.quantity))
                """, Integer.class, shop, product, "upstream:" + binding, binding, snapshotStock);
        return count == null ? 0 : count;
    }

    private int legacyLocalReserved(String shop, String product, String variant) {
        Integer count = jdbc.queryForObject("""
                SELECT COALESCE(SUM(i.quantity),0) FROM mall_order o JOIN mall_order_line i ON i.order_number = o.number AND i.line_number = 1
                WHERE o.shop_id = ? AND o.order_type = 'digital' AND i.product_id = ? AND i.variant_id = ?
                  AND o.stock_reserve_state = 'reserved'
                  AND (o.stock_reserve_source = 'local' AND o.stock_reserve_binding_key = CONCAT('local-legacy:exclusive:', ?)
                    OR o.stock_reserve_source = 'upstream' AND o.stock_reserve_binding_key LIKE 'legacy-both:upstream:%')
                """ + ACTIVE_RESERVATION, Integer.class, shop, product, variant, variant);
        return count == null ? 0 : count;
    }

    private int legacyLocalSharedReserved(String shop, String product) {
        Integer count = jdbc.queryForObject("""
                SELECT COALESCE(SUM(i.quantity),0) FROM mall_order o JOIN mall_order_line i ON i.order_number = o.number AND i.line_number = 1
                WHERE o.shop_id = ? AND o.order_type = 'digital' AND i.product_id = ? AND o.stock_reserve_state = 'reserved'
                  AND (o.stock_reserve_source = 'local' AND o.stock_reserve_binding_key LIKE 'local-legacy:%'
                    OR o.stock_reserve_source = 'upstream' AND o.stock_reserve_binding_key LIKE 'legacy-both:upstream:%')
                """ + ACTIVE_RESERVATION, Integer.class, shop, product);
        return count == null ? 0 : count;
    }

    private int reservedUnits(String shop, String product, String variant) {
        return jdbc.queryForObject("""
                SELECT COALESCE(SUM(i.quantity), 0)
                FROM mall_order o JOIN mall_order_line i ON i.order_number = o.number AND i.line_number = 1
                WHERE o.shop_id = ? AND o.order_type = 'digital' AND i.product_id = ? AND i.variant_id = ?
                  AND (o.status IN ('unpaid', 'paid_pending_confirm', 'fulfill_failed', 'refund_pending', 'fulfilling', 'reconcile_required')
                    OR (o.status = 'delivering' AND (o.delivery_mode <> 'upstream_api' OR o.upstream_trade_no IS NULL)))
                """, Integer.class, shop, product, variant);
    }

    private boolean lockProduct(String shop, String product) {
        return !jdbc.queryForList("SELECT id FROM product WHERE tenant_id = ? AND id = ? FOR UPDATE", shop, product).isEmpty();
    }

    private void updateProductStock(String shop, String product) {
        jdbc.update("""
                UPDATE product p SET p.stock = (SELECT COALESCE(SUM(v.stock), 0) FROM product_variant v WHERE v.product_id = p.id),
                    p.updated_at = GREATEST(CURRENT_TIMESTAMP(6), TIMESTAMPADD(MICROSECOND, 1, p.updated_at))
                WHERE p.tenant_id = ? AND p.id = ?
                """, shop, product);
        events.publishEvent(new PublicCatalogChanged(shop));
    }

    private record StockVariant(String id, String mode, String kind, String code, String race, String sku,
                                Integer snapshot, Instant checkedAt, long version, int stock) {}

    record Snapshot(String usageGuide, String upstreamCode, String upstreamRace, Map<String, String> sku,
                    List<com.commerceai.product.DigitalProductFields.BuyerField> fields) {}

    record Row(String number, String shop, String shopName, String customer, String tokenHash, String status,
               String product, String variant, String item, String variantName, int quantity, long totalCents,
               String phone, String channel, Map<String, String> inputs, Snapshot snapshot, String mode, String kind,
               String secret, String note, Instant createdAt, Instant markedAt, Instant confirmedAt, Instant deliveredAt,
               String verifiedBy, String verificationNote, String upstreamAccount, String requestNo, String tradeNo,
               Long cost, String upstreamStatus, String upstreamError, Instant nextCheckAt, String resolvedBy,
               Instant resolvedAt, String resolutionNote, String paymentQrId, String paymentQrLabel, String legacyQrUrl,
               Instant merchantViewedAt, Instant closedAt, String closeKind, String cancelReason, String refundPreviousStatus,
               String reserveSource) {}
}
