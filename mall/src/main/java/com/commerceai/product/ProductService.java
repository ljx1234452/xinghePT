package com.commerceai.product;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;
import com.commerceai.order.DigitalOrderStore;
import com.commerceai.order.FixedPaymentQr;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * 商品领域核心写读服务。
 * <p>
 * 负责维护多租户（{@code tenantId}）边界下的商品与多规格款式（{@link ProductVariant}）不变量：
 * 1. 定价与库存聚合：单款商品直接使用主表价格与库存；多款式商品的主表 {@code priceCents} 恒等于款式最低价、{@code stock} 恒等于各款式库存之和（且不溢出 {@code Integer.MAX_VALUE}）；
 * 2. 店内序号分配：新增商品时锁住租户计数行分配连续 {@code product_no}；
 * 3. 行锁与乐观锁协同：编辑商品在 {@code READ_COMMITTED} 事务中先以 {@code FOR UPDATE} 锁定商品及既有款式，再核对客户端传入的微秒级 {@code updated_at} 版本号；
 * 4. 待付款订单库存保护（{@link #preservePendingOrderStock}）：存在 {@code pending} 订单占用的商品或款式禁止删除对应款式或切换单款/多款销售模式，并确保回补后库存不会整型溢出；
 * 5. 缓存一致性：任何影响公开上架状态的写入均发布 {@link PublicCatalogChanged} 事件，由监听器在事务提交后失效 Redis 目录缓存。
 */
@Service
public class ProductService {
    private static final Logger LOG = LoggerFactory.getLogger(ProductService.class);
    private static final Instant MYSQL_MIN_TIMESTAMP = Instant.parse("1970-01-01T00:00:01Z");
    private static final Instant MYSQL_MAX_TIMESTAMP = Instant.parse("2038-01-19T03:14:07.999999Z");

    private static final Set<String> DELIVERY_MODES = Set.of("local_then_upstream", "upstream_api", "local_pool", "manual");
    private static final Set<String> RECHARGE_MODES = Set.of("upstream_api", "manual");

    private final ProductMapper mapper;
    private final ApplicationEventPublisher events;
    private final DigitalOrderStore stock;
    private final FixedPaymentQr paymentQr;

    @Autowired
    public ProductService(ProductMapper mapper, ApplicationEventPublisher events, DigitalOrderStore stock, FixedPaymentQr paymentQr) {
        this.mapper = mapper;
        this.events = events;
        this.stock = stock;
        this.paymentQr = paymentQr;
    }

    public ProductService(ProductMapper mapper, ApplicationEventPublisher events) {
        this(mapper, events, null, null);
    }

    /**
     * 创建新商品：校验款式不含既有 ID，持租户序号表行锁分配店内连续 {@code product_no}，
     * 写入商品与款式后，若立即上架则发布 {@link PublicCatalogChanged} 失效公开目录缓存。
     */
    @Transactional
    public Product create(String tenantId, CreateProductRequest request) {
        if (request.variants() != null && request.variants().stream().anyMatch(variant -> variant.id() != null)) {
            throw badRequest("新增商品不可使用已有款式 ID");
        }
        Product product = fromRequest(UUID.randomUUID().toString(), request, null, List.of());
        validateDigitalProduct(product, product.variants());
        // UPSERT 在整个商品与款式写入期间持有当前店铺序号行锁，保证店铺内编号连续无冲突
        // The upsert holds the shop's counter row lock through the product and variant writes.
        mapper.advanceProductNumber(tenantId);
        product = product.withProductNo(mapper.allocatedProductNumber(tenantId));
        mapper.insert(tenantId, product);
        if (product.variants() != null) insertVariants(tenantId, product.id(), product.variants());
        if (stock != null && "digital".equals(product.productType()) && product.variants() != null && !product.variants().isEmpty())
            stock.recalculateProduct(tenantId, product.id());
        if (product.published() && "digital".equals(product.productType())) requireSellableVariant(tenantId, product.id());
        if (product.published()) events.publishEvent(new PublicCatalogChanged(tenantId));
        return product;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Product update(String tenantId, String id, CreateProductRequest request) {
        return updateProduct(tenantId, id, request, null);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Product update(String tenantId, String id, CreateProductRequest request, String version) {
        return updateProduct(tenantId, id, request, parseVersion(version));
    }

    /**
     * 编辑商品核心流程：加行锁读取当前写状态 -> 校验乐观锁版本 -> 核实款式归属权与待付款订单库存预留约束 ->
     * 更新商品主表并重建款式集合 -> 若更新前后任一状态为已上架则触发公开目录缓存失效。
     */
    private Product updateProduct(String tenantId, String id, CreateProductRequest request, Instant version) {
        var current = mapper.lockWriteState(tenantId, id).orElseThrow(ProductService::productNotFound);
        if (version != null && !version.equals(current.updatedAt())) throw productConflict();
        if (request.variants() != null) validateVariantOwnership(tenantId, id, request.variants());
        Product previous = mapper.findProduct(tenantId, id).orElseThrow(ProductService::productNotFound);
        List<ProductVariant> previousVariants = mapper.findVariants(tenantId, id);
        Product product = fromRequest(id, request, previous, previousVariants);
        if (request.variants() != null) {
            var nextById = new java.util.HashMap<String, ProductVariant>();
            product.variants().forEach(variant -> nextById.put(variant.id(), variant));
            for (ProductVariant old : previousVariants) {
                ProductVariant next = nextById.get(old.id());
                boolean bindingChanged = next == null || !sameUpstreamBinding(old, next);
                boolean modeChanged = next == null || !Objects.equals(old.deliveryMode(), next.deliveryMode());
                if ((bindingChanged || modeChanged) && (mapper.hasUnsoldExclusiveCards(tenantId, id, old.id())
                        || mapper.hasActiveDigitalOrders(tenantId, id, old.id())))
                    throw badRequest("该规格仍有未售专属卡密或在途订单，请先处理卡密和订单后再删除、改绑或切换发货方式");
            }
        }
        if (!product.productType().equals(previous.productType())) {
            for (ProductVariant old : previousVariants) {
                if (mapper.hasUnsoldExclusiveCards(tenantId, id, old.id()) || mapper.hasActiveDigitalOrders(tenantId, id, old.id()))
                    throw badRequest("该商品仍有未售专属卡密或在途订单，请先处理卡密和订单后再切换商品类型");
            }
        }
        if (!product.productType().equals(previous.productType()) && !mapper.pendingOrderQuantities(tenantId, id).isEmpty()) {
            throw badRequest("请先处理未完成订单，再修改商品类型");
        }
        validateDigitalProduct(product, product.variants() == null ? previousVariants : product.variants());
        if (product.published() && "digital".equals(product.productType()) && product.variants() != null) {
            var oldPrices = previousVariants.stream().collect(java.util.stream.Collectors.toMap(ProductVariant::id, ProductVariant::priceCents));
            for (var variant : product.variants()) {
                var previousPrice = oldPrices.get(variant.id());
                if (previousPrice != null && previousPrice != variant.priceCents() && !paymentAvailable(tenantId, id, variant)) {
                    throw badRequest("变价规格缺少匹配新价格的可用收款码");
                }
            }
        }
        preservePendingOrderStock(tenantId, id, product);
        int updated = version == null ? mapper.update(tenantId, product) : mapper.updateIfCurrent(tenantId, product, version);
        if (updated == 0) {
            if (version != null && mapper.findWriteState(tenantId, id).isPresent()) throw productConflict();
            throw productNotFound();
        }

        List<ProductVariant> variants = product.variants();
        if (variants == null) {
            variants = mapper.findVariants(tenantId, id);
        } else {
            var oldById = new java.util.HashMap<String, ProductVariant>();
            previousVariants.forEach(item -> oldById.put(item.id(), item));
            var retained = new HashSet<String>();
            for (int position = 0; position < variants.size(); position++) {
                ProductVariant next = variants.get(position);
                ProductVariant old = oldById.get(next.id());
                if (old == null) mapper.insertVariant(tenantId, id, next, position);
                else {
                    retained.add(next.id());
                    mapper.updateVariant(id, next, position);
                    if (!Objects.equals(old.upstreamCode(), next.upstreamCode())
                            || !Objects.equals(old.upstreamRace(), next.upstreamRace())
                            || !Objects.equals(old.upstreamSkuJson(), next.upstreamSkuJson()))
                        mapper.invalidateUpstreamBinding(id, next.id());
                }
            }
            for (ProductVariant old : previousVariants) if (!retained.contains(old.id()))
                mapper.deleteVariant(tenantId, id, old.id());
        }

        if (stock != null && "digital".equals(product.productType()) && variants != null && !variants.isEmpty())
            stock.recalculateProduct(tenantId, id);

        var state = mapper.findWriteState(tenantId, id).orElseThrow(ProductService::productNotFound);
        if (state.published() && "digital".equals(product.productType())
                && (!current.published() || !"digital".equals(previous.productType()))) requireSellableVariant(tenantId, id);
        if (current.published() || state.published()) events.publishEvent(new PublicCatalogChanged(tenantId));
        return product.withDetails(state.priceCents(), state.stock(), state.published(), state.updatedAt(), variants, state.productNo());
    }

    /** 校验编辑请求中携带 ID 的款式均属于当前租户下的目标商品，防止跨商品篡改或复用外部款式 ID。 */
    private void validateVariantOwnership(String tenantId, String productId,
                                          List<CreateProductRequest.VariantRequest> variants) {
        var requestedIds = variants.stream().map(CreateProductRequest.VariantRequest::id).filter(Objects::nonNull).toList();
        if (requestedIds.isEmpty()) return;

        var existingIds = new HashSet<>(mapper.findVariantIdsForUpdate(tenantId, productId));
        if (!existingIds.containsAll(requestedIds)) throw badRequest("提交的款式不属于该商品，请重新加载后再试");
    }

    /**
     * 校验待付款（{@code pending}）订单的库存回补安全约束：
     * 1. 被待付款订单引用的款式（或单款模式）不得被删除或切换销售模式，确保订单取消/超时时库存可原路回补；
     * 2. 新设总库存加上在途冻结数量不得超出 {@code Integer.MAX_VALUE}。
     */
    private void preservePendingOrderStock(String tenantId, String productId, Product product) {
        var pending = mapper.pendingOrderQuantities(tenantId, productId);
        if (pending.isEmpty()) return;
        var variants = product.variants();
        if (variants == null && !mapper.findVariants(tenantId, productId).isEmpty()) return;
        for (var reserved : pending) {
            boolean retained = reserved.variantId().isEmpty()
                    ? variants == null || variants.isEmpty()
                    : variants != null && variants.stream().anyMatch(variant -> variant.id().equals(reserved.variantId()));
            if (!retained) throw badRequest("该商品或款式有待发货订单，请先处理订单再删除款式或切换销售方式。");
        }
        if (product.stock() + pending.stream().mapToLong(ProductMapper.PendingQuantity::quantity).sum() > Integer.MAX_VALUE) {
            throw badRequest("请降低库存，为待发货订单可能取消时的库存回补预留空间。");
        }
    }

    private void insertVariants(String tenantId, String productId, List<ProductVariant> variants) {
        for (int position = 0; position < variants.size(); position++) {
            mapper.insertVariant(tenantId, productId, variants.get(position), position);
        }
    }

    public List<Product> listForMerchant(String tenantId) {
        return mapper.findByTenant(tenantId);
    }

    /**
     * 更新店铺商品的自定义展示顺序（同步影响 C 端店铺首页排序并失效公开目录缓存）。
     */
    @Transactional
    public void updateSortOrder(String tenantId, List<String> productIds) {
        if (productIds == null || productIds.isEmpty()) throw badRequest("请提供商品排序列表");
        List<Product> existing = mapper.findByTenant(tenantId);
        Set<String> validIds = new HashSet<>();
        for (Product product : existing) validIds.add(product.id());

        List<String> ordered = new ArrayList<>(existing.size());
        Set<String> seen = new HashSet<>();
        for (String id : productIds) {
            if (!validIds.contains(id)) throw badRequest("存在不属于当前店铺的商品 ID");
            if (!seen.add(id)) throw badRequest("商品排序列表中存在重复项");
            ordered.add(id);
        }
        for (Product product : existing) {
            if (seen.add(product.id())) ordered.add(product.id());
        }
        for (int i = 0; i < ordered.size(); i++) {
            mapper.updateSortOrder(tenantId, ordered.get(i), i + 1);
        }
        events.publishEvent(new PublicCatalogChanged(tenantId));
    }

    public List<PublicCatalogProduct> listForShop(String tenantId) {
        var products = mapper.findPublishedByTenant(tenantId);
        if (products.stream().noneMatch(product -> "digital".equals(product.productType()))) return products;
        var availability = paymentQr.catalogAvailability(tenantId);
        return products.stream().map(product -> {
            if (!"digital".equals(product.productType())) return product;
            var value = availability.get(product.id());
            return product.withAvailability(value != null && value.paymentAvailable(),
                    value != null && product.stock() > 0 && value.sellable());
        }).toList();
    }

    /** 前台商城读取已上架商品详情（使用 {@code REPEATABLE_READ} 保证商品主行与款式列表读取自同一快照）。 */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Product getForShop(String tenantId, String id) {
        Product product = mapper.findPublishedProduct(tenantId, id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "商品暂不可用"));
        return product.withDetails(product.priceCents(), product.stock(), product.published(), product.updatedAt(),
                mapper.findVariants(tenantId, id), null);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public PublicProductDetail publicDetail(String tenantId, String id) {
        var product = getForShop(tenantId, id);
        return PublicProductDetail.from(product, variant -> !"digital".equals(product.productType())
                || paymentAvailable(tenantId, id, variant));
    }

    public void setPublished(String tenantId, String id, boolean published) {
        if (published) validatePublication(tenantId, id);
        if (mapper.updatePublished(tenantId, id, published) == 0) {
            throw productNotFound();
        }
        events.publishEvent(new PublicCatalogChanged(tenantId));
    }

    /** 带乐观锁版本校验的单品上下架切换。 */
    @Transactional
    public void setPublished(String tenantId, String id, boolean published, String version) {
        if (published) validatePublication(tenantId, id);
        if (mapper.updatePublishedIfCurrent(tenantId, id, published, parseVersion(version)) == 0) {
            if (mapper.findWriteState(tenantId, id).isPresent()) throw productConflict();
            throw productNotFound();
        }
        events.publishEvent(new PublicCatalogChanged(tenantId));
    }

    /**
     * 批量上下架商品（刻意不加外层大事务）：
     * 每件商品各自独立原子更新并单独报告执行结果（{@code saved/skipped/conflict/missing/failed}），
     * 避免单件商品并发冲突导致整批操作全部回滚。
     */
    ProductPublicationBatch.Result setPublishedBatch(String tenantId, ProductPublicationBatch.Request request) {
        boolean published = request.published();
        boolean onlyOutOfStock = Boolean.TRUE.equals(request.onlyOutOfStock());
        if (published && onlyOutOfStock) {
            throw badRequest("缺货筛选仅可用于下架");
        }

        var versions = new LinkedHashMap<String, Instant>();
        for (var item : request.items()) {
            if (versions.putIfAbsent(item.id(), parseVersion(item.version())) != null) {
                throw badRequest("批量操作的商品 ID 不能重复");
            }
        }

        var items = versions.entrySet().stream()
                .map(entry -> batchOutcome(tenantId, entry.getKey(), entry.getValue(), published, onlyOutOfStock))
                .toList();
        return new ProductPublicationBatch.Result(items);
    }

    private ProductPublicationBatch.Outcome batchOutcome(String tenantId, String id, Instant version,
                                                         boolean published, boolean onlyOutOfStock) {
        // 每件商品独立提交，单条冲突或异常不会回滚同批次已成功的其他商品
        // Each item commits independently so one failed write does not undo other products.
        try {
            if (published) validatePublication(tenantId, id);
            if (mapper.updateBatchPublication(tenantId, id, published, version, onlyOutOfStock) != 0) {
                events.publishEvent(new PublicCatalogChanged(tenantId));
                return new ProductPublicationBatch.Outcome(id, "saved");
            }
            String outcome = mapper.findWriteState(tenantId, id)
                    .map(state -> state.published() == published || (onlyOutOfStock && state.stock() != 0) ? "skipped" : "conflict")
                    .orElse("missing");
            return new ProductPublicationBatch.Outcome(id, outcome);
        } catch (ResponseStatusException exception) {
            return new ProductPublicationBatch.Outcome(id, "failed");
        } catch (DataAccessException exception) {
            LOG.warn("Publication batch could not update an item", exception);
            return new ProductPublicationBatch.Outcome(id, "failed");
        }
    }

    /** 解析并校验微秒精度的乐观锁时间戳，必须在 MySQL {@code TIMESTAMP(6)} 合法取值区间内。 */
    private static Instant parseVersion(String value) {
        try {
            Instant version = Instant.parse(value);
            if (version.getNano() % 1_000 == 0 && !version.isBefore(MYSQL_MIN_TIMESTAMP)
                    && !version.isAfter(MYSQL_MAX_TIMESTAMP)) return version;
        } catch (DateTimeParseException ignored) {
            // An invalid version cannot be used for an atomic product write.
        }
        throw badRequest("商品版本格式无效，请重新加载商品");
    }

    private static ResponseStatusException badRequest(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    /** 将请求 DTO 归一化为内部商品对象：以元转分（{@code movePointRight(2)}）无损换算金额，汇总多款式最低价与总库存并校验封面图。 */
    private static Product fromRequest(String id, CreateProductRequest request, Product previous, List<ProductVariant> previousVariants) {
        if (!request.isPricingComplete()) throw badRequest("单款商品须填写售价和库存");
        String type = option(request.productType(), previous == null ? "physical" : previous.productType(),
                Set.of("physical", "digital"), "商品类型无效");
        String defaultMode = "digital".equals(type) ? "local_then_upstream" : "upstream_api";
        String mode = option(request.deliveryMode(), previous == null ? defaultMode : previous.deliveryMode(),
                DELIVERY_MODES, "发货方式无效");
        List<ProductVariant> variants = request.variants() == null ? null
                : normalizeVariants(request.variants(), previousVariants, mode, "digital".equals(type));
        boolean hasVariants = variants != null && !variants.isEmpty();
        int priceCents = hasVariants ? variants.stream().mapToInt(ProductVariant::priceCents).min().orElseThrow()
                : request.price().movePointRight(2).intValueExact();
        boolean automaticProductStock = "digital".equals(type) && !"manual".equals(mode);
        long stock = hasVariants ? variants.stream().mapToLong(ProductVariant::stock).sum()
                : (automaticProductStock ? (previous == null ? 0 : previous.stock()) : request.stock());
        if (stock > Integer.MAX_VALUE) throw badRequest("款式总库存不能超过 2,147,483,647");
        String description = request.description() == null ? "" : request.description().strip();
        return new Product(id, request.name(), priceCents, (int) stock, request.published(),
                ProductCover.normalize(request.imageUrl()), description, Instant.now().truncatedTo(ChronoUnit.MICROS),
                variants, null, type, textOr(request.categoryName(), previous == null ? "AI 会员" : previous.categoryName()),
                textOr(request.warrantyTag(), previous == null ? "" : previous.warrantyTag()),
                textOr(request.usageGuide(), previous == null ? null : previous.usageGuide()), mode);
    }

    private static List<ProductVariant> normalizeVariants(List<CreateProductRequest.VariantRequest> requests,
                                                           List<ProductVariant> previousVariants, String defaultMode, boolean digital) {
        var names = new HashSet<String>();
        var ids = new HashSet<String>();
        var variants = new ArrayList<ProductVariant>(requests.size());
        for (var request : requests) {
            if (!names.add(request.name().toLowerCase(Locale.ROOT))) throw badRequest("同一商品的款式名称不能重复");

            String id = request.id() == null ? UUID.randomUUID().toString() : request.id();
            if (!ids.add(id)) throw badRequest("同一商品的款式 ID 不能重复");

            String image;
            try {
                image = ProductCover.normalize(request.imageUrl());
            } catch (ProductCover.InvalidCoverException ignored) {
                throw badRequest("第 " + (variants.size() + 1) + " 个款式的照片须为 1 MB 以内的 JPG、PNG 或 WebP 图片");
            }
            var previous = previousVariants.stream().filter(item -> id.equals(item.id())).findFirst().orElse(null);
            String kind = option(request.deliveryKind(), previous == null ? "card_secret" : previous.deliveryKind(),
                    Set.of("card_secret", "direct_recharge"), "规格交付类型无效");
            boolean recharge = "direct_recharge".equals(kind);
            String inheritedMode = previous == null ? defaultMode : previous.deliveryMode();
            if (recharge && !RECHARGE_MODES.contains(inheritedMode)) inheritedMode = "upstream_api";
            String mode = option(request.deliveryMode(), inheritedMode, DELIVERY_MODES, "规格发货方式无效");
            if (recharge && !RECHARGE_MODES.contains(mode)) throw badRequest("直充规格请选择上游或手动发货");
            int savedStock = digital && !"manual".equals(mode)
                    ? (previous == null ? 0 : previous.stock()) : request.stock();
            variants.add(new ProductVariant(id, request.name(), request.price().movePointRight(2).intValueExact(),
                    savedStock, image, textOr(request.warrantyTag(), previous == null ? "" : previous.warrantyTag()),
                    textOr(request.badgeText(), previous == null ? "" : previous.badgeText()), mode, kind,
                    textOr(request.upstreamCode(), previous == null ? null : previous.upstreamCode()),
                    textOr(request.upstreamRace(), previous == null ? null : previous.upstreamRace()),
                    DigitalProductFields.normalizedSku(textOr(request.upstreamSkuJson(), previous == null ? null : previous.upstreamSkuJson())),
                    DigitalProductFields.normalizedFields(textOr(request.buyerFieldsJson(), previous == null ? null : previous.buyerFieldsJson()))));
        }
        return List.copyOf(variants);
    }

    private void validatePublication(String tenantId, String id) {
        Product product = mapper.findProduct(tenantId, id).orElse(null);
        if (product != null && "digital".equals(product.productType())) {
            validateDigitalVariants(mapper.findVariants(tenantId, id));
            requireSellableVariant(tenantId, id);
        }
    }

    private void requireSellableVariant(String tenantId, String id) {
        if (mapper.findVariants(tenantId, id).stream().noneMatch(variant ->
                variant.stock() > 0 && paymentAvailable(tenantId, id, variant))) {
            throw badRequest("数字商品上架至少需要一个有库存且有可用收款码的规格");
        }
    }

    private boolean paymentAvailable(String tenantId, String id, ProductVariant variant) {
        return paymentQr == null || paymentQr.hasAvailablePayment(tenantId, id, variant.id(), variant.priceCents());
    }

    private static void validateDigitalProduct(Product product, List<ProductVariant> variants) {
        if ("digital".equals(product.productType()) && product.published()) validateDigitalVariants(variants);
    }

    private static void validateDigitalVariants(List<ProductVariant> variants) {
        if (variants == null || variants.isEmpty()) throw badRequest("数字商品上架前至少配置一个规格");
        for (var variant : variants) {
            if ("upstream_api".equals(variant.deliveryMode())
                    && (variant.upstreamCode() == null || variant.upstreamCode().isBlank())) throw badRequest("上游发货规格须绑定商品");
            if ("direct_recharge".equals(variant.deliveryKind())
                    && (!RECHARGE_MODES.contains(variant.deliveryMode()) || DigitalProductFields.fields(variant.buyerFieldsJson())
                    .stream().noneMatch(DigitalProductFields.BuyerField::required))) {
                throw badRequest("直充规格须设置必填接收账号，并选择上游或手动发货");
            }
        }
    }

    private static String textOr(String value, String fallback) {
        return value == null ? fallback : value.strip();
    }

    private static boolean sameUpstreamBinding(ProductVariant left, ProductVariant right) {
        return Objects.equals(left.upstreamCode(), right.upstreamCode())
                && Objects.equals(left.upstreamRace(), right.upstreamRace())
                && Objects.equals(left.upstreamSkuJson(), right.upstreamSkuJson());
    }

    private static String option(String value, String fallback, Set<String> allowed, String message) {
        String selected = textOr(value, fallback);
        if (!allowed.contains(selected)) throw badRequest(message);
        return selected;
    }

    private static ResponseStatusException productNotFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到这件商品");
    }

    private static ResponseStatusException productConflict() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "商品已更新，请重新加载并核对最新库存与上架状态");
    }
}
