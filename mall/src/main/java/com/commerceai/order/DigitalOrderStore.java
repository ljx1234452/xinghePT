package com.commerceai.order;

import com.commerceai.product.PublicCatalogChanged;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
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
                row.getString("payment_qr_id"), row.getString("payment_qr_label"), row.getString("legacy_qr_url"));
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

    void cancel(Row order) {
        jdbc.update("UPDATE mall_order SET status = 'cancelled', closed_at = CURRENT_TIMESTAMP(6) WHERE number = ?", order.number());
        jdbc.queryForList("SELECT id FROM product WHERE tenant_id = ? AND id = ? FOR UPDATE", order.shop(), order.product());
        // The SKU may have been removed from the catalog after the order was placed.
        int restored = jdbc.update("UPDATE product_variant SET stock = stock + ? WHERE product_id = ? AND id = ?",
                order.quantity(), order.product(), order.variant());
        if (restored == 1) {
            jdbc.update("""
                    UPDATE product SET stock = stock + ?,
                        updated_at = GREATEST(CURRENT_TIMESTAMP(6), TIMESTAMPADD(MICROSECOND, 1, updated_at))
                    WHERE tenant_id = ? AND id = ?
                    """, order.quantity(), order.shop(), order.product());
            events.publishEvent(new PublicCatalogChanged(order.shop()));
        }
    }

    record Snapshot(String usageGuide, String upstreamCode, String upstreamRace, Map<String, String> sku,
                    List<com.commerceai.product.DigitalProductFields.BuyerField> fields) {}

    record Row(String number, String shop, String shopName, String customer, String tokenHash, String status,
               String product, String variant, String item, String variantName, int quantity, long totalCents,
               String phone, String channel, Map<String, String> inputs, Snapshot snapshot, String mode, String kind,
               String secret, String note, Instant createdAt, Instant markedAt, Instant confirmedAt, Instant deliveredAt,
               String verifiedBy, String verificationNote, String upstreamAccount, String requestNo, String tradeNo,
               Long cost, String upstreamStatus, String upstreamError, Instant nextCheckAt, String resolvedBy,
               Instant resolvedAt, String resolutionNote, String paymentQrId, String paymentQrLabel, String legacyQrUrl) {}
}
