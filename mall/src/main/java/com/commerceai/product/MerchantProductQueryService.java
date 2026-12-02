package com.commerceai.product;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriUtils;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Set;

/**
 * 商家后台商品检索与详情组装服务。
 * <p>
 * 分页与详情读取运行在 {@link Isolation#REPEATABLE_READ} 只读事务下，保证状态统计计数（{@code counts}）、
 * 店铺总商品数（{@code storeTotal}）与当前页列表（或主表与款式子表）在同一一致性读快照内对齐。
 */
@Service
public class MerchantProductQueryService {
    private static final Set<String> SORTS = Set.of("updatedDesc", "updatedAsc", "stockAsc", "stockDesc",
            "nameAsc", "nameDesc", "priceAsc", "priceDesc", "productNoAsc", "productNoDesc");
    private static final Set<String> STOCKS = Set.of("all", "in", "out");
    private static final int MAX_PRICE_CENTS = 999_999_999;
    private static final long MAX_PRODUCT_NO = 4_294_967_295L;
    private final MerchantProductQueryMapper mapper;
    private final ProductMapper productMapper;

    public MerchantProductQueryService(MerchantProductQueryMapper mapper, ProductMapper productMapper) {
        this.mapper = mapper;
        this.productMapper = productMapper;
    }

    /**
     * 多条件分页检索店铺商品：统计各上下架状态数量，并在请求页码超出总页数时自动钳制到末页（{@code effectivePage}）。
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ProductPage page(String tenantId, String query, String status, String stock, String sort, int page,
                            int pageSize, Integer minPriceCents, Integer maxPriceCents) {
        Boolean published = switch (status) {
            case "all" -> null;
            case "published" -> true;
            case "unpublished" -> false;
            default -> throw invalidQuery("商品状态无效");
        };
        if (!STOCKS.contains(stock) || !SORTS.contains(sort) || page < 1 || (pageSize != 20 && pageSize != 50)) {
            throw invalidQuery("商品筛选、排序或分页参数无效");
        }

        if (invalidBound(minPriceCents) || invalidBound(maxPriceCents)
                || (minPriceCents != null && maxPriceCents != null && minPriceCents > maxPriceCents)) {
            throw invalidQuery("价格区间无效，请检查最低和最高售价");
        }

        var filter = filterFor(query, stock, minPriceCents, maxPriceCents);
        var counts = mapper.countMatching(tenantId, filter);
        long total = published == null ? counts.all() : (published ? counts.published() : counts.unpublished());
        long storeTotal = filter.namePattern() == null && filter.productNo() == null && !filter.noMatch() && "all".equals(stock)
                && minPriceCents == null && maxPriceCents == null
                ? counts.all() : mapper.countStore(tenantId);
        int effectivePage = (int) Math.min(page, total == 0 ? 1L : 1 + (total - 1) / pageSize);
        long offset = (long) (effectivePage - 1) * pageSize;
        List<PageItem> items = total == 0 ? List.of() : mapper.findPage(tenantId, filter, published, sort, pageSize, offset)
                .stream().map(row -> new PageItem(row.id(), row.productNo(), row.name(), row.priceCents(), row.stock(), row.published(),
                        coverUrl(row), row.updatedAt(), row.updatedAt().toString(), row.maxPriceCents(), row.variantCount(),
                        row.outOfStockVariantCount())).toList();
        return new ProductPage(items, total, counts, storeTotal, effectivePage, pageSize);
    }

    /** 查询商家商品编辑详情及完整款式列表，并对历史异常封面做容错降级。 */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Detail detail(String tenantId, String id) {
        var product = productMapper.findProduct(tenantId, id).orElseThrow(MerchantProductQueryService::notFound);
        List<ProductVariant> variants = productMapper.findVariants(tenantId, id).stream()
                .map(variant -> variant.withImage(MerchantProductThumbnail.normalizedCover(variant.imageUrl())))
                .toList();
        int maxPriceCents = variants.stream().mapToInt(ProductVariant::priceCents).max().orElse(product.priceCents());
        int outOfStockVariantCount = (int) variants.stream().filter(variant -> variant.stock() == 0).count();
        return new Detail(product.id(), product.productNo(), product.name(), product.priceCents(), product.stock(), product.published(),
                MerchantProductThumbnail.normalizedCover(product.imageUrl()), product.description(), product.updatedAt(),
                product.updatedAt().toString(), maxPriceCents, variants.size(), outOfStockVariantCount, variants,
                product.productType(), product.categoryName(), product.warrantyTag(), product.usageGuide(), product.deliveryMode());
    }

    /** 读取商品封面并实时渲染为 PNG 缩略图字节数组。 */
    public byte[] thumbnail(String tenantId, String id) {
        String cover = mapper.findCover(tenantId, id).orElseThrow(MerchantProductQueryService::notFound);
        return MerchantProductThumbnail.png(cover).orElseThrow(MerchantProductQueryService::notFound);
    }

    /** 查询当前店铺内所有已上架但总库存归零的商品，供商家一键批量下架前预览。 */
    public List<OutOfStockItem> outOfStock(String tenantId) {
        return mapper.findOutOfStock(tenantId).stream()
                .map(row -> new OutOfStockItem(row.id(), row.name(), row.stock(), row.published(), row.updatedAt().toString()))
                .toList();
    }

    private static boolean invalidBound(Integer priceCents) {
        return priceCents != null && (priceCents < 0 || priceCents > MAX_PRICE_CENTS);
    }

    /** 解析搜索词：纯数字走 {@code product_no} 精确匹配，其余文本转义正则元字符并仅对 ASCII 字母做大小写不敏感匹配。 */
    private static MerchantProductQueryMapper.Filter filterFor(String rawQuery, String stock,
                                                               Integer minPriceCents, Integer maxPriceCents) {
        String query = trimQuery(rawQuery);
        boolean noMatch = query.codePointCount(0, query.length()) > 80;
        if (!query.isEmpty() && !noMatch && query.chars().allMatch(value -> value >= '0' && value <= '9')) {
            Long number = parseProductNo(query);
            return new MerchantProductQueryMapper.Filter(null, null, number, stock, number == null,
                    minPriceCents, maxPriceCents);
        }
        String pattern = query.isEmpty() || noMatch ? null : asciiInsensitiveLiteral(query);
        String idPattern = pattern == null ? null : "\\A" + pattern + "\\z";
        return new MerchantProductQueryMapper.Filter(pattern, idPattern, null, stock, noMatch, minPriceCents, maxPriceCents);
    }

    private static Long parseProductNo(String query) {
        try {
            long number = Long.parseLong(query);
            return number >= 1 && number <= MAX_PRODUCT_NO ? number : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static String trimQuery(String query) {
        int start = 0;
        int end = query.length();
        while (start < end && querySpace(query.charAt(start))) start++;
        while (start < end && querySpace(query.charAt(end - 1))) end--;
        return query.substring(start, end);
    }

    private static boolean querySpace(char value) {
        return Character.isSpaceChar(value) || value == '\ufeff' || (value >= '\t' && value <= '\r');
    }

    // The case-sensitive MySQL match folds only ASCII letters by construction. User punctuation stays literal.
    private static String asciiInsensitiveLiteral(String query) {
        StringBuilder result = new StringBuilder();
        query.codePoints().forEach(letter -> {
            if ((letter >= 'A' && letter <= 'Z') || (letter >= 'a' && letter <= 'z')) {
                char ascii = (char) letter;
                result.append('[').append(Character.toUpperCase(ascii)).append(Character.toLowerCase(ascii)).append(']');
            } else {
                if ("\\^$.|?*+()[]{}".indexOf(letter) >= 0) result.append('\\');
                result.appendCodePoint(letter);
            }
        });
        return result.toString();
    }

    private static String coverUrl(MerchantProductQueryMapper.PageRow row) {
        return row.hasCover() ? "/api/merchant/products/" + UriUtils.encodePathSegment(row.id(), StandardCharsets.UTF_8) + "/cover" : "";
    }

    private static ResponseStatusException invalidQuery(String reason) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, reason);
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到这件商品");
    }

    public record ProductPage(List<PageItem> items, long total, MerchantProductQueryMapper.StatusCounts counts,
                              long storeTotal, int page, int pageSize) {}

    public record PageItem(String id, long productNo, String name, int priceCents, int stock, boolean published, String coverUrl,
                           Instant updatedAt, String version, int maxPriceCents, int variantCount,
                           int outOfStockVariantCount) {}

    public record Detail(String id, long productNo, String name, int priceCents, int stock, boolean published, String imageUrl,
                         String description, Instant updatedAt, String version, int maxPriceCents, int variantCount,
                         int outOfStockVariantCount, List<ProductVariant> variants, String productType, String categoryName,
                         String warrantyTag, String usageGuide, String deliveryMode) {}

    public record OutOfStockItem(String id, String name, int stock, boolean published, String version) {}
}
