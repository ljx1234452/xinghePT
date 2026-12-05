package com.commerceai.order;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import static com.commerceai.order.DigitalOrders.conflict;
import static com.commerceai.order.DigitalShopSettings.bad;

@Service
class LocalCardInventory {
    private final JdbcTemplate jdbc;
    private final DigitalOrderStore stock;

    LocalCardInventory(JdbcTemplate jdbc, DigitalOrderStore stock) {
        this.jdbc = jdbc;
        this.stock = stock;
    }

    List<Entry> list(String shop, String product) {
        return jdbc.query("""
                SELECT id, product_id, variant_id, status, order_number, created_at, sold_at
                FROM local_card_key WHERE shop_id = ? AND (? IS NULL OR product_id = ?)
                ORDER BY created_at DESC LIMIT 500
                """, (row, index) -> new Entry(row.getString(1), row.getString(2), row.getString(3), row.getString(4),
                        row.getString(5), row.getTimestamp(6).toInstant(), row.getTimestamp(7) == null ? null : row.getTimestamp(7).toInstant()),
                shop, product, product);
    }

    @Transactional
    int add(String shop, Import request) {
        String product = DigitalOrders.uuid(request.productId(), "商品编号");
        String variant = request.variantId() == null || request.variantId().isBlank() ? null
                : DigitalOrders.uuid(request.variantId(), "规格编号");
        var selected = jdbc.queryForList("SELECT id FROM product WHERE tenant_id = ? AND id = ? AND product_type = 'digital' FOR UPDATE",
                shop, product);
        if (selected.isEmpty()) throw DigitalOrders.notFound();
        if (variant != null && !Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM product_variant WHERE product_id = ? AND id = ? AND delivery_kind = 'card_secret')
                """, Boolean.class, product, variant))) throw bad("请选择支持卡密交付的规格");
        String text = DigitalShopSettings.text(request.cards(), 250_000, "卡密列表");
        var cards = Arrays.stream(text.split("\\R")).map(String::strip).filter(value -> !value.isEmpty()).toList();
        if (cards.isEmpty() || cards.size() > 500) throw bad("每次导入 1 至 500 条卡密");
        if (cards.stream().anyMatch(value -> value.length() > 2000)) throw bad("每条卡密最多 2000 字符");
        if (cards.stream().distinct().count() != cards.size()) throw bad("导入列表中存在重复卡密");
        try {
            jdbc.batchUpdate("""
                    INSERT INTO local_card_key (id, shop_id, product_id, variant_id, secret_text) VALUES (?, ?, ?, ?, ?)
                    """, cards.stream().map(value -> new Object[]{UUID.randomUUID().toString(), shop, product, variant, value}).toList());
        } catch (DuplicateKeyException error) {
            throw conflict("卡密已在本店导入，请核对后重试");
        }
        stock.recalculateProduct(shop, product);
        return cards.size();
    }

    @Transactional
    void delete(String shop, String id) {
        var target = jdbc.query("SELECT product_id FROM local_card_key WHERE id = ? AND shop_id = ?",
                (row, index) -> row.getString(1), id, shop).stream().findFirst().orElseThrow(DigitalOrders::notFound);
        jdbc.queryForList("SELECT id FROM product WHERE tenant_id = ? AND id = ? FOR UPDATE", shop, target);
        if (jdbc.update("DELETE FROM local_card_key WHERE id = ? AND shop_id = ? AND status = 'available'", id, shop) != 0) {
            stock.recalculateProduct(shop, target);
            return;
        }
        Boolean exists = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM local_card_key WHERE id = ? AND shop_id = ?)",
                Boolean.class, id, shop);
        if (Boolean.TRUE.equals(exists)) throw conflict("该卡密不可删除");
        throw DigitalOrders.notFound();
    }

    record Entry(String id, String productId, String variantId, String status, String orderNumber, Instant createdAt, Instant soldAt) {}
    record Import(String productId, String variantId, String cards) {
        @Override public String toString() { return "CardImport[productId=" + productId + "]"; }
    }
}
