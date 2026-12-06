package com.commerceai.product;

import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 商品与多规格款式核心写操作及前台目录查询 MyBatis Mapper。
 * <p>
 * 关键并发与数据一致性设计：
 * - 单调递增版本号 {@link #NEXT_VERSION}：每次写操作将 {@code updated_at} 推进为 {@code GREATEST(CURRENT_TIMESTAMP(6), updated_at + 1us)}，
 *   确保同微秒内的连续写入也能产生严格递增的乐观锁版本戳；
 * - 店铺级商品序号分配：{@link #advanceProductNumber} 与 {@link #allocatedProductNumber} 基于 {@code product_number_sequence} 行锁，
 *   为每个租户（{@code tenantId}）独立分配从 1 开始连续递增的 {@code product_no}；
 * - 兼容未携带 {@code variants} 字段的旧版局部更新：若数据库已存在款式行且请求未传 {@code variants}，保留原聚合售价与总库存不被覆盖；
 * - {@link #pendingOrderQuantities} 聚合新旧订单明细表（{@code mall_order_item} 与 {@code mall_order_line}）中待付款订单占用的库存。
 */
@Mapper
public interface ProductMapper {
    String NEXT_VERSION = "GREATEST(CURRENT_TIMESTAMP(6), TIMESTAMPADD(MICROSECOND, 1, updated_at))";
    String UPDATE_FIELDS = """
            UPDATE product
            SET name = #{product.name},
                <choose>
                    <when test="product.variants == null">
                        price_cents = CASE WHEN EXISTS (SELECT 1 FROM product_variant WHERE product_id = #{product.id})
                            THEN price_cents ELSE #{product.priceCents} END,
                        stock = CASE WHEN EXISTS (SELECT 1 FROM product_variant WHERE product_id = #{product.id})
                            THEN stock ELSE #{product.stock} END,
                    </when>
                    <otherwise>
                        price_cents = #{product.priceCents}, stock = #{product.stock},
                    </otherwise>
                </choose>
                published = #{product.published}, image_url = #{product.imageUrl},
                description = #{product.description}, product_type = #{product.productType},
                category_name = #{product.categoryName}, warranty_tag = #{product.warrantyTag},
                usage_guide = #{product.usageGuide}, delivery_mode = #{product.deliveryMode}, updated_at =
            """ + NEXT_VERSION + " WHERE tenant_id = #{tenantId} AND id = #{product.id}";
    String UPDATE_PUBLICATION = "UPDATE product SET published = #{published}, updated_at = "
            + NEXT_VERSION + " WHERE tenant_id = #{tenantId} AND id = #{id}";

    @Insert("""
            INSERT INTO product_number_sequence (tenant_id, next_product_no) VALUES (#{tenantId}, 2)
            ON DUPLICATE KEY UPDATE next_product_no = next_product_no + 1
            """)
    void advanceProductNumber(@Param("tenantId") String tenantId);

    @Select("""
            SELECT next_product_no - 1 FROM product_number_sequence WHERE tenant_id = #{tenantId} FOR UPDATE
            """)
    long allocatedProductNumber(@Param("tenantId") String tenantId);

    @Insert("""
            INSERT INTO product (id, tenant_id, product_no, sort_order, name, price_cents, stock, published, image_url,
                                 description, updated_at, product_type, category_name, warranty_tag, usage_guide,
                                 delivery_mode)
            VALUES (#{product.id}, #{tenantId}, #{product.productNo}, #{product.productNo}, #{product.name},
                    #{product.priceCents}, #{product.stock}, #{product.published}, #{product.imageUrl},
                    #{product.description}, #{product.updatedAt}, #{product.productType}, #{product.categoryName},
                    #{product.warrantyTag}, #{product.usageGuide}, #{product.deliveryMode})
            """)
    void insert(@Param("tenantId") String tenantId, @Param("product") Product product);

    String PRODUCT_COLUMNS = "id, name, price_cents, stock, published, image_url, description, updated_at, product_no,"
            + " product_type, category_name, warranty_tag, usage_guide, delivery_mode";

    @Select("SELECT " + PRODUCT_COLUMNS + " " + """
             FROM product
            WHERE tenant_id = #{tenantId}
            ORDER BY sort_order ASC, product_no ASC, updated_at DESC, id DESC
            """)
    List<Product> findByTenant(@Param("tenantId") String tenantId);

    @Select("""
            SELECT p.id, p.name, p.price_cents, p.stock, p.published, p.image_url, p.description, p.updated_at,
                   COALESCE((SELECT MAX(v.price_cents) FROM product_variant v WHERE v.product_id = p.id), p.price_cents)
                       AS max_price_cents, p.product_type, p.category_name, p.warranty_tag, TRUE AS payment_available, (p.stock > 0) AS sellable
            FROM product p
            WHERE p.tenant_id = #{tenantId} AND p.published = TRUE
            ORDER BY p.sort_order ASC, p.product_no ASC, p.updated_at DESC, p.id DESC
            """)
    List<PublicCatalogProduct> findPublishedByTenant(@Param("tenantId") String tenantId);

    @Update("UPDATE product SET sort_order = #{sortOrder} WHERE tenant_id = #{tenantId} AND id = #{id}")
    int updateSortOrder(@Param("tenantId") String tenantId, @Param("id") String id, @Param("sortOrder") int sortOrder);

    @Select("SELECT " + PRODUCT_COLUMNS + " " + """
             FROM product
            WHERE tenant_id = #{tenantId} AND id = #{id} AND published = TRUE
            """)
    Optional<Product> findPublishedProduct(@Param("tenantId") String tenantId, @Param("id") String id);

    @Select("SELECT " + PRODUCT_COLUMNS + " FROM product WHERE tenant_id = #{tenantId} AND id = #{id}")
    Optional<Product> findProduct(@Param("tenantId") String tenantId, @Param("id") String id);

    @Update("<script>" + UPDATE_FIELDS + "</script>")
    int update(@Param("tenantId") String tenantId, @Param("product") Product product);

    @Update("<script>" + UPDATE_FIELDS + " AND updated_at = #{version}</script>")
    int updateIfCurrent(@Param("tenantId") String tenantId, @Param("product") Product product,
                        @Param("version") Instant version);

    @Update(UPDATE_PUBLICATION)
    int updatePublished(@Param("tenantId") String tenantId, @Param("id") String id,
                        @Param("published") boolean published);

    @Update(UPDATE_PUBLICATION + " AND updated_at = #{version}")
    int updatePublishedIfCurrent(@Param("tenantId") String tenantId, @Param("id") String id,
                                 @Param("published") boolean published, @Param("version") Instant version);

    @Update(UPDATE_PUBLICATION + """
             AND published <> #{published} AND updated_at = #{version}
             AND (#{onlyOutOfStock} = FALSE OR stock = 0)
            """)
    int updateBatchPublication(@Param("tenantId") String tenantId, @Param("id") String id,
                               @Param("published") boolean published, @Param("version") Instant version,
                               @Param("onlyOutOfStock") boolean onlyOutOfStock);

    String SELECT_WRITE_STATE = """
            SELECT published, stock, updated_at, price_cents, product_no FROM product
            WHERE tenant_id = #{tenantId} AND id = #{id}
            """;

    @Select(SELECT_WRITE_STATE)
    Optional<WriteState> findWriteState(@Param("tenantId") String tenantId, @Param("id") String id);

    @Select(SELECT_WRITE_STATE + " FOR UPDATE")
    Optional<WriteState> lockWriteState(@Param("tenantId") String tenantId, @Param("id") String id);

    @Select("""
            SELECT v.id, v.name, v.price_cents, v.stock, v.image_url, v.warranty_tag, v.badge_text,
                   v.delivery_mode, v.delivery_kind, v.upstream_code, v.upstream_race, v.upstream_sku_json, v.buyer_fields_json
            FROM product_variant v JOIN product p ON p.id = v.product_id
            WHERE p.tenant_id = #{tenantId} AND p.id = #{productId}
            ORDER BY v.position, v.id
            """)
    List<ProductVariant> findVariants(@Param("tenantId") String tenantId, @Param("productId") String productId);

    @Select("""
            SELECT v.id FROM product_variant v JOIN product p ON p.id = v.product_id
            WHERE p.tenant_id = #{tenantId} AND p.id = #{productId}
            FOR UPDATE
            """)
    List<String> findVariantIdsForUpdate(@Param("tenantId") String tenantId, @Param("productId") String productId);

    @Select("""
            SELECT COALESCE(i.variant_id, '') AS variant_id, SUM(i.quantity) AS quantity
            FROM (
                SELECT order_number, product_id, variant_id, quantity FROM mall_order_item WHERE product_id = #{productId}
                UNION ALL
                SELECT order_number, product_id, variant_id, quantity FROM mall_order_line WHERE product_id = #{productId}
            ) i JOIN mall_order o ON o.number = i.order_number
            WHERE i.product_id = #{productId} AND o.shop_id = #{tenantId}
              AND (o.status = 'pending' OR (o.order_type = 'digital' AND o.status IN ('unpaid', 'paid_pending_confirm')))
            GROUP BY i.variant_id
            """)
    List<PendingQuantity> pendingOrderQuantities(@Param("tenantId") String tenantId, @Param("productId") String productId);

    record PendingQuantity(String variantId, long quantity) {}

    @Delete("""
            DELETE v FROM product_variant v JOIN product p ON p.id = v.product_id
            WHERE p.tenant_id = #{tenantId} AND p.id = #{productId}
            """)
    void deleteVariants(@Param("tenantId") String tenantId, @Param("productId") String productId);

    @Delete("DELETE v FROM product_variant v JOIN product p ON p.id = v.product_id WHERE p.tenant_id = #{tenantId} AND p.id = #{productId} AND v.id = #{variantId}")
    void deleteVariant(@Param("tenantId") String tenantId, @Param("productId") String productId, @Param("variantId") String variantId);

    @Update("""
            UPDATE product_variant SET name = #{variant.name}, price_cents = #{variant.priceCents}, stock = #{variant.stock},
                image_url = #{variant.imageUrl}, position = #{position}, warranty_tag = #{variant.warrantyTag},
                badge_text = #{variant.badgeText}, delivery_mode = #{variant.deliveryMode}, delivery_kind = #{variant.deliveryKind},
                upstream_code = #{variant.upstreamCode}, upstream_race = #{variant.upstreamRace},
                upstream_sku_json = #{variant.upstreamSkuJson}, buyer_fields_json = #{variant.buyerFieldsJson}
            WHERE product_id = #{productId} AND id = #{variant.id}
            """)
    void updateVariant(@Param("productId") String productId, @Param("variant") ProductVariant variant,
                       @Param("position") int position);

    @Update("UPDATE product_variant SET upstream_stock_snapshot = NULL, upstream_stock_checked_at = NULL, upstream_stock_version = upstream_stock_version + 1, upstream_binding_version = upstream_binding_version + 1 WHERE product_id = #{productId} AND id = #{variantId}")
    void invalidateUpstreamBinding(@Param("productId") String productId, @Param("variantId") String variantId);

    @Select("SELECT EXISTS (SELECT 1 FROM local_card_key WHERE shop_id = #{tenantId} AND product_id = #{productId} AND variant_id = #{variantId} AND status = 'available')")
    boolean hasUnsoldExclusiveCards(@Param("tenantId") String tenantId, @Param("productId") String productId, @Param("variantId") String variantId);

    @Select("""
            SELECT EXISTS (SELECT 1 FROM mall_order o JOIN mall_order_line i ON i.order_number = o.number
                WHERE o.shop_id = #{tenantId} AND o.order_type = 'digital' AND i.product_id = #{productId} AND i.variant_id = #{variantId}
                  AND (o.status IN ('unpaid','paid_pending_confirm','fulfill_failed','refund_pending','fulfilling','reconcile_required')
                    OR (o.status = 'delivering' AND (o.delivery_mode <> 'upstream_api' OR o.upstream_trade_no IS NULL))))
            """)
    boolean hasActiveDigitalOrders(@Param("tenantId") String tenantId, @Param("productId") String productId, @Param("variantId") String variantId);

    @Insert("""
            INSERT INTO product_variant (id, product_id, name, price_cents, stock, image_url, position,
                    warranty_tag, badge_text, delivery_mode, delivery_kind, upstream_code, upstream_race, upstream_sku_json, buyer_fields_json)
            SELECT #{variant.id}, id, #{variant.name}, #{variant.priceCents}, #{variant.stock}, #{variant.imageUrl}, #{position},
                   #{variant.warrantyTag}, #{variant.badgeText}, #{variant.deliveryMode}, #{variant.deliveryKind},
                   #{variant.upstreamCode}, #{variant.upstreamRace}, #{variant.upstreamSkuJson}, #{variant.buyerFieldsJson}
            FROM product WHERE tenant_id = #{tenantId} AND id = #{productId}
            """)
    void insertVariant(@Param("tenantId") String tenantId, @Param("productId") String productId,
                       @Param("variant") ProductVariant variant, @Param("position") int position);

    record WriteState(boolean published, int stock, Instant updatedAt, int priceCents, long productNo) {}
}
