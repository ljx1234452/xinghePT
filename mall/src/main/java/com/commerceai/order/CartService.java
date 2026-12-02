package com.commerceai.order;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * 顾客购物车领域服务，同时提供顾客级数据库悲观锁原语（{@link #lockCustomer}）。
 *
 * <p>核心设计：
 * <ul>
 *   <li>实时目录左连接核算（{@link #COLUMNS} + {@link #CATALOG}）：购物车不冗余静态价格，每次读取或变更均实时关联店铺开关、商品上下架、
 *       多规格增删与库存余量，计算精确的不可售原因（{@code unavailable}）。</li>
 *   <li>加购幂等（{@code customer_cart_add_request}）：携带 {@code requestId} 的重复加购请求按原快照核对商品与增量后直接重放最新报价，避免重试多加数量。</li>
 *   <li>顾客级串行化锁（{@link #lockCustomer}）：被购物车、下单、智能客服会话及人工客服统一复用，通过锁定 {@code customer_account} 行消除同一顾客并发写竞态。</li>
 * </ul>
 */
@Service
public class CartService {
    // 实时关联店铺、商品及规格表投影出单价、库存与多级不可用原因，空串表示当前可正常结算
    private static final String COLUMNS = """
            SELECT i.id, i.shop_id, i.product_id, i.variant_key, i.quantity,
                COALESCE(s.name, i.shop_id) AS shop_name, COALESCE(p.name, '商品已不可用') AS item_name,
                COALESCE(v.name, '') AS variant_name, COALESCE(NULLIF(v.image_url, ''), p.image_url, '') AS image,
                COALESCE(v.price_cents, p.price_cents, 0) AS price, COALESCE(v.stock, p.stock, 0) AS stock,
                CASE
                    WHEN COALESCE(s.enabled, FALSE) = FALSE THEN '店铺暂不可用'
                    WHEN COALESCE(p.published, FALSE) = FALSE THEN '商品已下架或不可用'
                    WHEN i.variant_key <> '' AND v.id IS NULL THEN '该款式已不可用'
                    WHEN i.variant_key = '' AND EXISTS (SELECT 1 FROM product_variant pv WHERE pv.product_id = p.id) THEN '请重新选择款式'
                    WHEN COALESCE(v.stock, p.stock, 0) = 0 THEN '暂时缺货'
                    WHEN COALESCE(v.stock, p.stock, 0) < i.quantity THEN '库存不足，请调整数量'
                    ELSE ''
                END AS unavailable
            """;
    private static final String CATALOG = """
             LEFT JOIN platform_shop s ON s.id = i.shop_id
             LEFT JOIN product p ON p.id = i.product_id AND p.tenant_id = i.shop_id AND p.product_type = 'physical'
             LEFT JOIN product_variant v ON v.id = i.variant_key AND v.product_id = p.id
            """;
    private final JdbcTemplate jdbc;

    public CartService(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    List<Row> list(String customer) {
        return jdbc.query(COLUMNS + " FROM customer_cart_item i " + CATALOG + " WHERE i.customer_id = ? ORDER BY shop_name, i.shop_id, item_name, i.id",
                CartService::row, customer);
    }

    /**
     * 商品加入购物车：锁定顾客账户后先检查 {@code requestId} 幂等表，再合并同商品同规格（无规格用空串 {@code ""} 作为唯一键列）的既有数量，
     * 通过虚拟派生表 {@link #quote} 校验合并后总数不超库存且商品在售，最后原子更新购物车并记录幂等请求。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Row add(String customer, Add input) {
        requireQuantity(input.quantity());
        String product = OrderService.uuid(input.productId(), "商品编号无效。");
        String variant = input.variantId() == null ? "" : OrderService.uuid(input.variantId(), "款式编号无效。");
        String request = input.requestId() == null ? null : OrderService.uuid(input.requestId(), "加购请求编号无效。");
        lockCustomer(customer);
        if (request != null) {
            var prior = jdbc.query("SELECT * FROM customer_cart_add_request WHERE customer_id = ? AND request_id = ?",
                    (row, index) -> new Added(pick(row, index), row.getInt("added_quantity")), customer, request);
            if (!prior.isEmpty()) {
                Added result = prior.getFirst();
                Pick saved = result.pick();
                if (!Objects.equals(input.shopId(), saved.shopId()) || !product.equals(saved.productId())
                        || !variant.equals(saved.variantKey()) || input.quantity() != result.addedQuantity()) {
                    throw conflict("加购请求已使用，请重新确认商品。");
                }
                return quote(saved);
            }
        }
        var existing = jdbc.query("""
                SELECT id, shop_id, product_id, variant_key, quantity FROM customer_cart_item
                WHERE customer_id = ? AND product_id = ? AND variant_key = ?
                """, CartService::pick, customer, product, variant);
        Pick old = existing.isEmpty() ? null : existing.getFirst();
        String id = old == null ? UUID.randomUUID().toString() : old.id();
        long total = (long) input.quantity() + (old == null ? 0 : old.quantity());
        if (total > Integer.MAX_VALUE) throw conflict("购物车数量超出可售范围。");
        Row quote = quote(new Pick(id, input.shopId(), product, variant, (int) total));
        if (!quote.unavailable().isEmpty()) throw conflict(quote.unavailable() + "。");
        jdbc.update("""
                INSERT INTO customer_cart_item (id, customer_id, shop_id, product_id, variant_key, quantity)
                VALUES (?, ?, ?, ?, ?, ?) AS requested ON DUPLICATE KEY UPDATE quantity = requested.quantity
                """, id, customer, input.shopId(), product, variant, total);
        if (request != null) {
            jdbc.update("""
                    INSERT INTO customer_cart_add_request (customer_id, request_id, id, shop_id, product_id, variant_key, added_quantity, quantity)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """, customer, request, id, input.shopId(), product, variant, input.quantity(), total);
        }
        return quote;
    }

    /** 更新购物车条目数量：仅在调高数量（{@code quantity > old.quantity()}）时拦截不可售/库存不足，允许顾客在库存缩水后主动调低数量。 */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Row update(String customer, String id, int quantity) {
        requireQuantity(quantity);
        lockCustomer(customer);
        Pick old = jdbc.query("SELECT * FROM customer_cart_item WHERE customer_id = ? AND id = ?", CartService::pick, customer, id)
                .stream().findFirst().orElseThrow(CartService::notFound);
        Row quote = quote(new Pick(id, old.shopId(), old.productId(), old.variantKey(), quantity));
        if (!quote.unavailable().isEmpty() && quantity > old.quantity()) throw conflict(quote.unavailable() + "。");
        jdbc.update("UPDATE customer_cart_item SET quantity = ? WHERE customer_id = ? AND id = ?", quantity, customer, id);
        return quote;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void remove(String customer, String id) {
        lockCustomer(customer);
        if (delete(customer, id) != 1) throw notFound();
    }

    /** 对 {@code customer_account} 主键加 {@code FOR UPDATE} 行级排他锁，串行化同一顾客的加购、结算及客服会话并发写操作。 */
    void lockCustomer(String customer) {
        if (jdbc.query("SELECT id FROM customer_account WHERE id = ? FOR UPDATE", (row, index) -> row.getString(1), customer).isEmpty()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
    }

    List<Pick> picks(String customer, String shop) {
        return jdbc.query("SELECT * FROM customer_cart_item WHERE customer_id = ? AND shop_id = ?", CartService::pick, customer, shop);
    }

    int delete(String customer, String id) {
        return jdbc.update("DELETE FROM customer_cart_item WHERE customer_id = ? AND id = ?", customer, id);
    }

    private Row quote(Pick pick) {
        return jdbc.query(COLUMNS + " FROM (SELECT ? AS id, ? AS shop_id, ? AS product_id, ? AS variant_key, ? AS quantity) i " + CATALOG,
                CartService::row, pick.id(), pick.shopId(), pick.productId(), pick.variantKey(), pick.quantity()).getFirst();
    }

    private static Row row(ResultSet row, int index) throws SQLException {
        String variant = row.getString("variant_key");
        return new Row(row.getString("id"), row.getString("shop_id"), row.getString("shop_name"), row.getString("product_id"),
                variant.isEmpty() ? null : variant, row.getString("item_name"), row.getString("variant_name"), row.getString("image"),
                row.getInt("price"), row.getInt("stock"), row.getInt("quantity"), row.getString("unavailable"));
    }

    private static Pick pick(ResultSet row, int index) throws SQLException {
        return new Pick(row.getString("id"), row.getString("shop_id"), row.getString("product_id"), row.getString("variant_key"), row.getInt("quantity"));
    }

    private static void requireQuantity(int quantity) {
        if (quantity < 1) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请输入有效的购买数量。");
    }

    private static ResponseStatusException conflict(String message) { return new ResponseStatusException(HttpStatus.CONFLICT, message); }
    private static ResponseStatusException notFound() { return new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到该购物车商品。"); }

    record Add(String shopId, String productId, String variantId, int quantity, String requestId) {}
    private record Added(Pick pick, int addedQuantity) {}
    record Pick(String id, String shopId, String productId, String variantKey, int quantity) {
        String variantId() { return variantKey.isEmpty() ? null : variantKey; }
    }
    record Row(String id, String shopId, String shopName, String productId, String variantId, String itemName,
               String variantName, String image, int price, int stock, int quantity, String unavailable) {}
}
