package com.commerceai.order;

import com.commerceai.product.PublicCatalogChanged;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

@Repository
class DigitalOrderStore {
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

    DigitalOrderStore(JdbcTemplate jdbc, JsonMapper json, ApplicationEventPublisher events) {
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
                row.getString("cancel_reason"), row.getString("refund_previous_status"));
    }

    private static Instant instant(ResultSet row, String column) throws SQLException {
        var value = row.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    void reduceStock(String shop, String product, String variant, int quantity) {
        jdbc.update("""
                UPDATE product SET stock = stock - ?,
                    updated_at = GREATEST(CURRENT_TIMESTAMP(6), TIMESTAMPADD(MICROSECOND, 1, updated_at))
                WHERE tenant_id = ? AND id = ?
                """, quantity, shop, product);
        jdbc.update("UPDATE product_variant SET stock = stock - ? WHERE product_id = ? AND id = ?", quantity, product, variant);
        events.publishEvent(new PublicCatalogChanged(shop));
    }

    void cancel(Row order, String kind, String reason) {
        jdbc.update("""
                UPDATE mall_order SET status = 'cancelled', closed_at = CURRENT_TIMESTAMP(6), close_kind = ?,
                    cancel_reason = ?, upstream_next_check_at = NULL, refund_previous_status = NULL, refund_started_at = NULL
                WHERE number = ?
                """, kind, reason, order.number());
        if (!lockProduct(order.shop(), order.product())) return;
        var variants = jdbc.query("""
                SELECT upstream_stock_snapshot FROM product_variant WHERE product_id = ? AND id = ?
                """, (row, index) -> new StockSnapshot(row.getObject(1, Integer.class)), order.product(), order.variant());
        if (variants.isEmpty()) return;
        Integer snapshot = variants.getFirst().upstreamCount();
        if (snapshot == null) {
            jdbc.update("UPDATE product_variant SET stock = stock + ? WHERE product_id = ? AND id = ?",
                    order.quantity(), order.product(), order.variant());
        } else {
            int available = Math.max(0, snapshot - reservedUnits(order.shop(), order.product(), order.variant()));
            jdbc.update("UPDATE product_variant SET stock = LEAST(stock + ?, ?) WHERE product_id = ? AND id = ?",
                    order.quantity(), available, order.product(), order.variant());
        }
        updateProductStock(order.shop(), order.product());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    boolean syncUpstreamStock(String shop, String product, String variant, String code, String race, String sku, int count) {
        if (!lockProduct(shop, product)) return false;
        int available = Math.max(0, count - reservedUnits(shop, product, variant));
        int updated = jdbc.update("""
                UPDATE product_variant SET stock = ?, upstream_stock_snapshot = ?
                WHERE product_id = ? AND id = ? AND delivery_mode = 'upstream_api'
                  AND upstream_code = ? AND upstream_race <=> ? AND upstream_sku_json <=> ?
                """, available, count, product, variant, code, race, sku);
        if (updated == 0) return false;
        updateProductStock(shop, product);
        return true;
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

    private record StockSnapshot(Integer upstreamCount) {}

    record Snapshot(String usageGuide, String upstreamCode, String upstreamRace, Map<String, String> sku,
                    List<com.commerceai.product.DigitalProductFields.BuyerField> fields) {}

    record Row(String number, String shop, String shopName, String customer, String tokenHash, String status,
               String product, String variant, String item, String variantName, int quantity, long totalCents,
               String phone, String channel, Map<String, String> inputs, Snapshot snapshot, String mode, String kind,
               String secret, String note, Instant createdAt, Instant markedAt, Instant confirmedAt, Instant deliveredAt,
               String verifiedBy, String verificationNote, String upstreamAccount, String requestNo, String tradeNo,
               Long cost, String upstreamStatus, String upstreamError, Instant nextCheckAt, String resolvedBy,
               Instant resolvedAt, String resolutionNote, String paymentQrId, String paymentQrLabel, String legacyQrUrl,
               Instant merchantViewedAt, Instant closedAt, String closeKind, String cancelReason, String refundPreviousStatus) {}
}
