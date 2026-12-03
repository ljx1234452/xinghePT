package com.commerceai.product;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 商家后台商品多维检索 MyBatis Mapper。
 * <p>
 * 关键查询语义：
 * - 所有 SQL 强制携带 {@code tenant_id = #{tenantId}} 多租户过滤条件；
 * - 支持按店内商品编号（{@code product_no}）精确匹配，或基于大小写敏感正则（由上层仅折叠 ASCII 字母大小写）匹配商品名称与 ID；
 * - 价格区间筛选同时兼容多款式商品（任一款式命中区间）与单款商品（主表价格命中区间）；
 * - 列表查询仅返回 {@code OCTET_LENGTH(p.image_url) > 0} 布尔标记，避免分页传输大体积内联 Base64 原图。
 */
@Mapper
public interface MerchantProductQueryMapper {
    String BASE_FILTER = """
            FROM product p
            WHERE p.tenant_id = #{tenantId}
            <choose>
                <when test="filter.noMatch">AND FALSE</when>
                <when test="filter.productNo != null">AND p.product_no = #{filter.productNo}</when>
                <when test="filter.namePattern != null">
                    AND (REGEXP_LIKE(p.name, #{filter.namePattern}, 'c')
                         OR REGEXP_LIKE(p.id, #{filter.idPattern}, 'c'))
                </when>
            </choose>
            <choose>
                <when test="filter.stock == 'in'">AND p.stock > 0</when>
                <when test="filter.stock == 'out'">AND p.stock = 0</when>
            </choose>
            <if test="filter.minPriceCents != null or filter.maxPriceCents != null">
                AND (
                    EXISTS (SELECT 1 FROM product_variant v WHERE v.product_id = p.id
                        <if test="filter.minPriceCents != null">AND v.price_cents &gt;= #{filter.minPriceCents}</if>
                        <if test="filter.maxPriceCents != null">AND v.price_cents &lt;= #{filter.maxPriceCents}</if>
                    )
                    OR (
                        NOT EXISTS (SELECT 1 FROM product_variant v WHERE v.product_id = p.id)
                        <if test="filter.minPriceCents != null">AND p.price_cents &gt;= #{filter.minPriceCents}</if>
                        <if test="filter.maxPriceCents != null">AND p.price_cents &lt;= #{filter.maxPriceCents}</if>
                    )
                )
            </if>
            """;

    @Select("""
            <script>
            SELECT COUNT(*) AS all_count,
                   COUNT(CASE WHEN p.published = TRUE THEN 1 END) AS published_count,
                   COUNT(CASE WHEN p.published = FALSE THEN 1 END) AS unpublished_count
            """ + BASE_FILTER + "</script>")
    StatusCounts countMatching(@Param("tenantId") String tenantId, @Param("filter") Filter filter);

    @Select("SELECT COUNT(*) FROM product WHERE tenant_id = #{tenantId}")
    long countStore(@Param("tenantId") String tenantId);

    @Select("""
            <script>
            SELECT p.id, p.name, p.price_cents, p.stock, p.published,
                   OCTET_LENGTH(p.image_url) > 0 AS has_cover, p.updated_at,
                   COALESCE((SELECT MAX(v.price_cents) FROM product_variant v WHERE v.product_id = p.id), p.price_cents)
                       AS max_price_cents,
                   (SELECT COUNT(*) FROM product_variant v WHERE v.product_id = p.id) AS variant_count,
                   (SELECT COUNT(*) FROM product_variant v WHERE v.product_id = p.id AND v.stock = 0)
                       AS out_of_stock_variant_count,
                   p.product_no
            """ + BASE_FILTER + """
            <if test="published != null">AND p.published = #{published}</if>
            ORDER BY
            <choose>
                <when test="sort == 'displayOrder'">p.sort_order ASC, p.product_no ASC</when>
                <when test="sort == 'updatedAsc'">p.updated_at ASC</when>
                <when test="sort == 'stockAsc'">p.stock ASC</when>
                <when test="sort == 'stockDesc'">p.stock DESC</when>
                <when test="sort == 'nameAsc'">p.name COLLATE utf8mb4_zh_0900_as_cs ASC</when>
                <when test="sort == 'nameDesc'">p.name COLLATE utf8mb4_zh_0900_as_cs DESC</when>
                <when test="sort == 'priceAsc'">p.price_cents ASC</when>
                <when test="sort == 'priceDesc'">max_price_cents DESC</when>
                <when test="sort == 'productNoAsc'">p.product_no ASC</when>
                <when test="sort == 'productNoDesc'">p.product_no DESC</when>
                <otherwise>p.updated_at DESC</otherwise>
            </choose>
            , p.id ASC
            LIMIT #{pageSize} OFFSET #{offset}
            </script>
            """)
    List<PageRow> findPage(@Param("tenantId") String tenantId, @Param("filter") Filter filter,
                           @Param("published") Boolean published, @Param("sort") String sort,
                           @Param("pageSize") int pageSize, @Param("offset") long offset);

    @Select("SELECT image_url FROM product WHERE tenant_id = #{tenantId} AND id = #{id}")
    Optional<String> findCover(@Param("tenantId") String tenantId, @Param("id") String id);

    @Select("""
            SELECT id, name, stock, published, updated_at
            FROM product WHERE tenant_id = #{tenantId} AND published = TRUE AND stock = 0
            ORDER BY id ASC
            """)
    List<OutOfStockRow> findOutOfStock(@Param("tenantId") String tenantId);

    record Filter(String namePattern, String idPattern, Long productNo, String stock, boolean noMatch,
                  Integer minPriceCents, Integer maxPriceCents) {}

    record StatusCounts(long all, long published, long unpublished) {}

    record PageRow(String id, String name, int priceCents, int stock, boolean published, boolean hasCover,
                   Instant updatedAt, int maxPriceCents, int variantCount, int outOfStockVariantCount, long productNo) {}


    record OutOfStockRow(String id, String name, int stock, boolean published, Instant updatedAt) {}
}
