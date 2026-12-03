package com.commerceai.product;

import com.commerceai.platform.PlatformService;
import com.commerceai.platform.PlatformService.PublicShop;
import com.commerceai.security.MerchantIdentity;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * 商家商品写操作与前台公开商城目录 REST 控制器。
 * <p>
 * 涵盖两类接口：
 * 1. 商家端商品管理（{@code /api/merchant/products/**}）：支持创建、编辑、单品上下架与批量上下架，
 *    可选通过 {@code X-Product-Version} 请求头携带微秒级时间戳实现乐观锁并发控制；
 * 2. 前台公开目录（{@code /api/shops/**}）：先由 {@link PlatformService#requirePublicShop} 校验店铺处于营业状态，
 *    再优先经由 {@link PublicCatalogCache}（Redis 世代缓存）读取已上架商品列表与详情。
 */
@RestController
public class ProductController {
    private static final String PRODUCT_VERSION = "X-Product-Version";
    private final ProductService products;
    private final PlatformService platform;
    private final Optional<PublicCatalogCache> catalogCache;

    ProductController(ProductService products, PlatformService platform, Optional<PublicCatalogCache> catalogCache) {
        this.products = products;
        this.platform = platform;
        this.catalogCache = catalogCache;
    }

    @PostMapping("/api/merchant/products")
    @ResponseStatus(HttpStatus.CREATED)
    public Product create(HttpServletRequest http, @Valid @RequestBody CreateProductRequest request) {
        return products.create(tenant(http), request);
    }

    @GetMapping("/api/merchant/products")
    public List<Product> merchantProducts(HttpServletRequest http) {
        return products.listForMerchant(tenant(http));
    }

    @PutMapping("/api/merchant/products/{id}")
    public Product update(HttpServletRequest http, @PathVariable String id,
                          @RequestHeader(name = PRODUCT_VERSION, required = false) String version,
                          @Valid @RequestBody CreateProductRequest request) {
        String tenantId = tenant(http);
        return version == null ? products.update(tenantId, id, request) : products.update(tenantId, id, request, version);
    }

    @PutMapping("/api/merchant/products/{id}/publication")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void setPublished(HttpServletRequest http, @PathVariable String id,
                             @RequestHeader(name = PRODUCT_VERSION, required = false) String version,
                             @Valid @RequestBody PublicationRequest request) {
        String tenantId = tenant(http);
        if (version == null) products.setPublished(tenantId, id, request.published());
        else products.setPublished(tenantId, id, request.published(), version);
    }

    @PostMapping("/api/merchant/products/publication/batch")
    public ProductPublicationBatch.Result setPublishedBatch(HttpServletRequest http,
                                                            @Valid @RequestBody ProductPublicationBatch.Request request) {
        return products.setPublishedBatch(tenant(http), request);
    }

    @PutMapping("/api/merchant/products/sort-order")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void updateSortOrder(HttpServletRequest http, @Valid @RequestBody SortOrderRequest request) {
        products.updateSortOrder(tenant(http), request.productIds());
    }

    @GetMapping("/api/shops")
    public List<PublicShop> shops() {
        return platform.publicShops();
    }

    @GetMapping("/api/shops/{shopId}/products")
    public ShopCatalog shopProducts(@PathVariable String shopId) {
        PublicShop shop = platform.requirePublicShop(shopId);
        Supplier<List<PublicCatalogProduct>> load = () -> products.listForShop(shop.id());
        return new ShopCatalog(shop.name(), catalogCache.map(cache -> cache.list(shop.id(), load)).orElseGet(load));
    }

    @GetMapping("/api/shops/{shopId}/products/{id}")
    public PublicProductDetail shopProduct(@PathVariable String shopId, @PathVariable String id) {
        PublicShop shop = platform.requirePublicShop(shopId);
        Supplier<PublicProductDetail> load = () -> PublicProductDetail.from(products.getForShop(shop.id(), id));
        return catalogCache.map(cache -> cache.product(shop.id(), id, load)).orElseGet(load);
    }

    private static String tenant(HttpServletRequest http) {
        return MerchantIdentity.require(http).tenantId();
    }

    public record ShopCatalog(String shopName, List<PublicCatalogProduct> products) {}

    public record PublicationRequest(@NotNull(message = "请选择上架状态") Boolean published) {}

    public record SortOrderRequest(
            @NotNull(message = "请提供商品排序列表")
            @Size(min = 1, max = 500, message = "排序商品数量超出限制")
            List<@NotBlank(message = "商品 ID 不能为空") String> productIds
    ) {}
}
