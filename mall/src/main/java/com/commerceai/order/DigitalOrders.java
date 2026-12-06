package com.commerceai.order;

import com.commerceai.product.DigitalProductFields;
import com.commerceai.upstream.AiviphaoClient;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;
import static com.commerceai.order.DigitalShopSettings.bad;

@Service
class DigitalOrders {
    private static final Pattern ORDER_NUMBER =
            Pattern.compile("[0-9A-Fa-f]{8}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{12}");
    private static final java.time.format.DateTimeFormatter PAYMENT_TIME = java.time.format.DateTimeFormatter
            .ofPattern("yyyy-MM-dd HH:mm:ss").withZone(PaymentReceipts.RECEIPT_ZONE);

    private static final Set<String> VIEWED_STATUSES =
            Set.of("paid_pending_confirm", "fulfilling", "reconcile_required", "delivering", "fulfill_failed", "refund_pending");
    private static final Set<String> RESOLVED_PURCHASE_STATES = Set.of("rejected", "not_charged", "refunded");

    private final DigitalOrderStore store;
    private final JdbcTemplate jdbc;
    private final DigitalShopSettings settings;
    private final CartService cart;
    private final FixedPaymentQr paymentQr;
    private final PaymentReceipts receipts;
    private final FulfillmentExceptionQueue exceptions;
    private final JsonMapper json;
    private final ApplicationEventPublisher events;
    private final AiviphaoClient upstream;
    private final UpstreamProbeSlots probeSlots;
    private final TransactionTemplate placeTx;
    private static final Semaphore PROBE_SLOTS = new Semaphore(4);
    private static final ConcurrentHashMap<String, ProbeFlight> PROBES = new ConcurrentHashMap<>();

    DigitalOrders(DigitalOrderStore store, JdbcTemplate jdbc, DigitalShopSettings settings, CartService cart, JsonMapper json,
                  ApplicationEventPublisher events, FixedPaymentQr paymentQr, PaymentReceipts receipts,
                  AiviphaoClient upstream, UpstreamProbeSlots probeSlots, PlatformTransactionManager transactions, FulfillmentExceptionQueue exceptions) {
        this.store = store;
        this.jdbc = jdbc;
        this.settings = settings;
        this.cart = cart;
        this.json = json;
        this.events = events;
        this.paymentQr = paymentQr;
        this.receipts = receipts;
        this.exceptions = exceptions;
        this.upstream = upstream;
        this.probeSlots = probeSlots;
        this.placeTx = new TransactionTemplate(transactions);
        this.placeTx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    BuyerView place(String customer, Place input) {
        String request = uuid(input.requestId(), "订单请求编号");
        String product = uuid(input.productId(), "商品编号");
        String variant = uuid(input.variantId(), "规格编号");
        String shop = DigitalShopSettings.text(input.shopId(), 32, "店铺编号");
        String phone = DigitalShopSettings.text(input.phone(), 11, "手机号");
        if (!phone.matches("1[0-9]{10}")) throw bad("请输入 11 位手机号");
        if (input.quantity() < 1 || input.quantity() > 100) throw bad("请核对购买数量");
        DigitalShopSettings.channel(input.paymentChannel());
        String guestHash = customer == null ? tokenHash(input.guestQueryToken()) : null;
        if (customer == null && guestHash == null) throw bad("游客查单凭证格式无效");
        var existing = findReplay(customer, shop, request, guestHash);
        if (existing.isPresent()) {
            validateReplay(customer, input, existing.get(), shop, product, variant, phone, input.paymentChannel());
            return buyerView(existing.get());
        }
        DigitalOrderStore.ProbeEvidence evidence;
        try {
            evidence = probeForOrder(input, shop);
        } catch (ResponseStatusException error) {
            var committed = findReplay(customer, shop, request, guestHash);
            if (committed.isEmpty()) throw error;
            validateReplay(customer, input, committed.get(), shop, product, variant, phone, input.paymentChannel());
            return buyerView(committed.get());
        }
        return placeTx.execute(status -> placeInTransaction(customer, input, evidence));
    }

    private Optional<DigitalOrderStore.Row> findReplay(String customer, String shop, String request, String guestHash) {
        var orders = customer == null
                ? store.orders("AND o.shop_id = ? AND o.guest_query_token_hash = ? AND o.request_id = ?", shop, guestHash, request)
                : store.orders("AND o.customer_id = ? AND o.request_id = ?", customer, request);
        return orders.stream().findFirst();
    }

    private BuyerView placeInTransaction(String customer, Place input, DigitalOrderStore.ProbeEvidence evidence) {
        String request = uuid(input.requestId(), "订单请求编号");
        String productId = uuid(input.productId(), "商品编号");
        String variantId = uuid(input.variantId(), "规格编号");
        String shopId = DigitalShopSettings.text(input.shopId(), 32, "店铺编号");
        String phone = DigitalShopSettings.text(input.phone(), 11, "手机号");
        if (!phone.matches("1[0-9]{10}")) throw bad("请输入 11 位手机号");
        if (input.quantity() < 1 || input.quantity() > 100) throw bad("请核对购买数量");
        String channel = DigitalShopSettings.channel(input.paymentChannel());
        String guestHash = customer == null ? tokenHash(input.guestQueryToken()) : null;
        if (customer == null && guestHash == null) throw bad("游客查单凭证格式无效");
        if (customer != null) cart.lockCustomer(customer);

        var shop = jdbc.query("""
                SELECT name, enabled FROM platform_shop WHERE id = ? FOR UPDATE
                """, (row, index) -> new PlaceShop(row.getString(1), row.getBoolean(2)), shopId)
                .stream().findFirst().orElseThrow(DigitalOrders::notFound);
        var previous = customer == null
                ? store.orders("AND o.shop_id = ? AND o.guest_query_token_hash = ? AND o.request_id = ? FOR UPDATE OF o", shopId, guestHash, request)
                : store.orders("AND o.customer_id = ? AND o.request_id = ?", customer, request);
        if (!previous.isEmpty()) {
            var existing = previous.getFirst();
            validateReplay(customer, input, existing, shopId, productId, variantId, phone, channel);
            return buyerView(existing);
        }

        if (!shop.enabled()) throw notFound();
        boolean fixed = paymentQr.configured(shopId);
        if (fixed && input.quantity() != 1) throw bad("定额支付每笔限购一件");
        var product = jdbc.query("""
                SELECT name, stock, usage_guide FROM product
                WHERE tenant_id = ? AND id = ? AND published = TRUE AND product_type = 'digital' FOR UPDATE
                """, (row, index) -> new CatalogProduct(row.getString(1), row.getInt(2), row.getString(3)), shopId, productId)
                .stream().findFirst().orElseThrow(DigitalOrders::notFound);
        var variant = jdbc.query("""
                SELECT name, stock, price_cents, delivery_mode, delivery_kind, upstream_code, upstream_race,
                       upstream_sku_json, buyer_fields_json
                FROM product_variant WHERE product_id = ? AND id = ? FOR UPDATE
                """, (row, index) -> new CatalogVariant(row.getString(1), row.getInt(2), row.getInt(3),
                        row.getString(4), row.getString(5), row.getString(6), row.getString(7), row.getString(8), row.getString(9)),
                productId, variantId).stream().findFirst().orElseThrow(DigitalOrders::notFound);
        if (Set.of("local_then_upstream", "local_pool", "upstream_api").contains(variant.mode())) {
            store.recalculateProduct(shopId, productId);
            product = jdbc.query("""
                    SELECT name, stock, usage_guide FROM product WHERE tenant_id = ? AND id = ? AND published = TRUE AND product_type = 'digital' FOR UPDATE
                    """, (row, index) -> new CatalogProduct(row.getString(1), row.getInt(2), row.getString(3)), shopId, productId)
                    .stream().findFirst().orElseThrow(DigitalOrders::notFound);
            variant = jdbc.query("""
                    SELECT name, stock, price_cents, delivery_mode, delivery_kind, upstream_code, upstream_race,
                           upstream_sku_json, buyer_fields_json FROM product_variant WHERE product_id = ? AND id = ? FOR UPDATE
                    """, (row, index) -> new CatalogVariant(row.getString(1), row.getInt(2), row.getInt(3),
                    row.getString(4), row.getString(5), row.getString(6), row.getString(7), row.getString(8), row.getString(9)), productId, variantId)
                    .stream().findFirst().orElseThrow(DigitalOrders::notFound);
        }
        int quantity = input.quantity();
        if (variant.stock() < quantity || product.stock() < quantity) throw conflict("可售库存不足，请调整数量");
        if (input.confirmedPrice() != null && input.confirmedPrice() != variant.price())
            throw conflict("商品价格已变化，请刷新后重新确认");
        if ("direct_recharge".equals(variant.kind()) && quantity != 1) throw bad("每笔直充订单只能使用一个接收账号");
        long total = (long) variant.price() * quantity;
        String qrId = fixed ? paymentQr.pick(shopId, channel, productId, variantId, total, null, true) : null;
        String legacyQr = fixed ? null : paymentQr.legacyImage(shopId, channel);
        if (fixed ? qrId == null : legacyQr == null) throw conflict("该规格暂无可用的付款方式，请联系店主");
        var fields = DigitalProductFields.fields(variant.buyerFields());
        var buyersInput = inputs(input.buyerInputs(), fields);
        var snapshot = new DigitalOrderStore.Snapshot(product.usageGuide(), variant.code(), variant.race(),
                DigitalProductFields.sku(variant.sku()), fields);
        String number = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO mall_order (number, customer_id, shop_id, request_id, status, order_type, total_cents, phone,
                    buyer_phone, guest_query_token_hash, payment_channel, buyer_inputs_json, delivery_mode, delivery_kind, digital_snapshot,
                    legacy_qr_url)
                VALUES (?, ?, ?, ?, 'unpaid', 'digital', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, number, customer, shopId, request, total, phone, phone, guestHash, channel,
                json.writeValueAsString(buyersInput), variant.mode(), variant.kind(), json.writeValueAsString(snapshot), legacyQr);
        if (fixed) paymentQr.assign(number, qrId);
        jdbc.update("""
                INSERT INTO mall_order_line (order_number, line_number, product_id, variant_id, shop_name,
                    item_name, variant_name, price_cents, quantity) VALUES (?, 1, ?, ?, ?, ?, ?, ?, ?)
                """, number, productId, variantId, shop.name(), product.name(), variant.name(), variant.price(), quantity);
        store.reduceStock(shopId, productId, variantId, number, quantity, evidence);
        return buyerView(store.lock(shopId, number));
    }

    private static void validateReplay(String customer, Place input, DigitalOrderStore.Row existing,
                                       String shopId, String productId, String variantId, String phone, String channel) {
        if (customer == null && existing.customer() != null) throw conflict("订单请求已处理，请刷新订单状态");
        var inputs = inputs(input.buyerInputs(), existing.snapshot().fields());
        if (!existing.shop().equals(shopId) || !existing.product().equals(productId) || !existing.variant().equals(variantId)
                || !existing.phone().equals(phone) || existing.quantity() != input.quantity() || !existing.channel().equals(channel)
                || (input.confirmedPrice() != null && (long) input.confirmedPrice() * input.quantity() != existing.totalCents())
                || !existing.inputs().equals(inputs)) throw conflict("订单请求内容已变化，请重新提交");
    }

    private DigitalOrderStore.ProbeEvidence probeForOrder(Place input, String shop) {
        String product = uuid(input.productId(), "商品编号");
        String variant = uuid(input.variantId(), "规格编号");
        var target = jdbc.query("""
                SELECT v.delivery_mode, v.upstream_code, v.upstream_race, v.upstream_sku_json, v.upstream_binding_version, v.price_cents
                FROM product p JOIN product_variant v ON v.product_id = p.id
                JOIN platform_shop s ON s.id = p.tenant_id AND s.enabled = TRUE
                WHERE p.tenant_id = ? AND p.id = ? AND v.id = ? AND p.published = TRUE AND p.product_type = 'digital'
                """, (row, index) -> new ProbeTarget(row.getString(1), row.getString(2), row.getString(3), row.getString(4), row.getLong(5), row.getInt(6)),
                shop, product, variant).stream().findFirst().orElseThrow(DigitalOrders::notFound);
        if (input.confirmedPrice() != null && input.confirmedPrice() != target.price())
            throw conflict("商品价格已变化，请刷新后重新确认");
        if (paymentQr.configured(shop) && input.quantity() != 1) throw bad("定额支付每笔限购一件");
        if (!paymentQr.hasAvailablePayment(shop, product, variant, (long) target.price() * input.quantity(), input.paymentChannel()))
            throw conflict("该规格暂无可用的付款方式，请联系店主");
        String mode = target.mode();
        if (!Set.of("upstream_api", "local_then_upstream", "local_pool").contains(mode)) return null;
        int local = 0;
        if ("local_pool".equals(mode) || "local_then_upstream".equals(mode)) {
            local = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM local_card_key WHERE shop_id = ? AND product_id = ?
                      AND (variant_id = ? OR variant_id IS NULL) AND status = 'available'
                    """, Integer.class, shop, product, variant);
        }
        if ("local_pool".equals(mode)) {
            if (local < input.quantity()) throw conflict("本地库存不足，请调整购买数量");
            return null;
        }
        if ("local_then_upstream".equals(mode) && local >= input.quantity()) return null;
        if (target.code() == null || target.code().isBlank() || !upstream.availableFor(shop))
            throw conflict("上游库存暂不可用，请稍后重试");
        String race = target.race();
        Map<String, String> sku = DigitalProductFields.sku(target.sku());
        String skuKey = json.writeValueAsString(sku);
        String probeKey = upstream.account() + "|" + target.code() + "|" + Objects.toString(race, "") + "|" + skuKey;
        ProbeValue probe = singleFlightInventory(probeKey, target.code(), race, sku);
        var evidence = probe.count() == 0
                ? store.syncOrderNoStock(shop, product, variant, target.code(), race, target.sku(), target.bindingVersion(), probe.sampledAt())
                : store.syncOrderProbe(shop, product, variant, target.code(), race, target.sku(), target.bindingVersion(), probe.count(), probe.sampledAt());
        if (evidence == null)
            throw conflict("商品上游绑定已变化，请刷新后重试");
        if (probe.count() < input.quantity()) throw conflict("上游库存不足，请调整数量");
        return evidence;
    }

    private ProbeValue singleFlightInventory(String key, String code, String race, Map<String, String> sku) {
        if (PROBES.size() >= 64 && !PROBES.containsKey(key)) throw conflict("上游库存核验繁忙，请稍后重试");
        ProbeFlight fresh = new ProbeFlight();
        ProbeFlight flight = PROBES.putIfAbsent(key, fresh);
        boolean owner = flight == null;
        if (owner) flight = fresh;
        if (!owner && flight.waiters.incrementAndGet() > 8) {
            flight.waiters.decrementAndGet();
            throw conflict("同一商品库存核验请求过多，请稍后重试");
        }
        if (owner) {
            try {
                if (!PROBE_SLOTS.tryAcquire(100, TimeUnit.MILLISECONDS)) throw conflict("上游库存核验繁忙，请稍后重试");
                UpstreamProbeSlots.Lease lease = null;
                try {
                    lease = probeSlots.acquire();
                    if (lease == null) throw conflict("上游库存核验繁忙，请稍后重试");
                    Instant sampledAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
                    flight.startedAt = sampledAt;
                    var response = upstream.inventoryForOrder(code, race, sku, Duration.ofSeconds(3));
                    String value = response.path("count").asString("");
                    if (!value.matches("[0-9]{1,10}")) throw conflict("上游库存暂不可确认，请稍后重试");
                    flight.result.complete(new ProbeValue((int) Math.min(Long.parseLong(value), 999_999), sampledAt));
                } finally {
                    probeSlots.release(lease);
                    PROBE_SLOTS.release();
                }
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                flight.result.completeExceptionally(error);
            } catch (AiviphaoClient.Failure error) {
                if (error.emptyInventory()) flight.result.complete(new ProbeValue(0, flight.startedAt));
                else flight.result.completeExceptionally(error);
            } catch (RuntimeException error) { flight.result.completeExceptionally(error); }
            finally { PROBES.remove(key, flight); }
        }
        try { return flight.result.get(3, TimeUnit.SECONDS); }
        catch (Exception error) { throw conflict("上游库存核验失败或超时，请稍后重试"); }
        finally { if (!owner) flight.waiters.decrementAndGet(); }
    }

    private static final class ProbeFlight {
        final CompletableFuture<ProbeValue> result = new CompletableFuture<>();
        final AtomicInteger waiters = new AtomicInteger();
        volatile Instant startedAt;
    }
    private record ProbeValue(int count, Instant sampledAt) {}
    private record ProbeTarget(String mode, String code, String race, String sku, long bindingVersion, int price) {}

    @Transactional(isolation = Isolation.READ_COMMITTED)
    void claim(String customer, String number, String token) {
        var order = store.lockByNumber(number);
        String supplied = tokenHash(token);
        if (supplied == null || order.tokenHash() == null
                || !MessageDigest.isEqual(supplied.getBytes(StandardCharsets.US_ASCII), order.tokenHash().getBytes(StandardCharsets.US_ASCII)))
            throw notFound();
        if (customer.equals(order.customer())) return;
        if (order.customer() != null) throw notFound();
        String requestId = jdbc.queryForObject("SELECT request_id FROM mall_order WHERE number = ?", String.class, number);
        if (!jdbc.queryForList("SELECT number FROM mall_order WHERE customer_id = ? AND request_id = ? AND number <> ? FOR UPDATE",
                customer, requestId, number).isEmpty()) throw conflict("该订单与已有订单请求编号冲突，请联系人工处理");
        int changed = jdbc.update("UPDATE mall_order SET customer_id = ? WHERE number = ? AND order_type = 'digital' AND customer_id IS NULL",
                customer, number);
        if (changed != 1) throw notFound();
    }

    DigitalShopSettings.PublicInfo paymentAvailability(String shop, String product, String variant) {
        var settingsForShop = settings.get(shop);
        boolean fixed = paymentQr.configured(shop);
        var price = jdbc.queryForList("""
                SELECT v.price_cents FROM product p JOIN product_variant v ON v.product_id = p.id
                WHERE p.tenant_id = ? AND p.id = ? AND v.id = ? AND p.published = TRUE AND p.product_type = 'digital'
                    AND p.stock > 0 AND v.stock > 0
                """, Long.class, shop, product, variant).stream().findFirst().orElse(null);
        boolean wechat = price != null && paymentQr.hasAvailablePayment(shop, product, variant, price, "wechat_qr");
        boolean alipay = price != null && paymentQr.hasAvailablePayment(shop, product, variant, price, "alipay_qr");
        return new DigitalShopSettings.PublicInfo(wechat, alipay, null, null, settingsForShop.paymentNotice(), settingsForShop.contactWechat(), fixed);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    BuyerView switchQr(String number, String customer, String token, SwitchPayment input) {
        var order = store.lockByNumber(number);
        authorize(order, customer, token);
        if (!"unpaid".equals(order.status()) || order.paymentQrId() == null) throw conflict("此订单无法换码，请联系店主");
        if (!paymentDeadline(order).isAfter(Instant.now())) throw conflict("付款时间已到，请刷新订单状态");
        if (!input.noDebit()) throw bad("请先确认账单没有扣款");
        if (!order.paymentQrId().equals(input.qrId())) return buyerView(order);
        if (paymentQr.debitReported(number)) throw conflict("请先联系店主核对扣款");
        String replacement = paymentQr.pick(order.shop(), order.channel(), order.product(), order.variant(),
                order.totalCents(), number, true);
        if (replacement == null) throw conflict("暂时没有同金额备用码，请联系店主");
        paymentQr.assign(number, replacement);
        return buyerView(store.lock(order.shop(), number));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    void reportQr(String number, String customer, String token, PaymentIssue input) {
        var order = store.lockByNumber(number);
        authorize(order, customer, token);
        paymentQr.report(order, input.qrId(), input.reason());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    BuyerView markPaid(String number, String customer, String token) {
        var order = store.lockByNumber(number);
        authorize(order, customer, token);
        if ("cancelled".equals(order.status())) throw conflict("订单已取消，请联系店主核对付款");
        if ("unpaid".equals(order.status())) {
            jdbc.update("""
                    UPDATE mall_order SET status = 'paid_pending_confirm', buyer_marked_paid_at = CURRENT_TIMESTAMP(6)
                    WHERE number = ?
                    """, number);
            order = store.lock(order.shop(), number);
            String description = order.item() + " / " + order.variantName() + " × " + order.quantity()
                    + "\n应付金额：" + java.math.BigDecimal.valueOf(order.totalCents(), 2).toPlainString()
                    + " 元\n买家手机号：" + order.phone().replaceFirst("(\\d{3})\\d{4}(\\d{4})", "$1****$2")
                    + "\n渠道：" + ("alipay_qr".equals(order.channel()) ? "支付宝" : "微信")
                    + "\n收款码：" + Objects.toString(order.paymentQrLabel(), "旧版收款码")
                    + "\n买家报付款时间（北京时间）：" + PAYMENT_TIME.format(order.markedAt())
                    + "\n请在支付宝账单核对实际到账，打开商城登记。";
            events.publishEvent(new MerchantNotifyService.PaymentMarked(order.shop(), number, description));
        }
        return buyerView(order);
    }

    BuyerView buyer(String number, String customer, String token) {
        var order = store.orders("AND o.number = ?", number).stream().findFirst().orElseThrow(DigitalOrders::notFound);
        authorize(order, customer, token);
        return buyerView(order);
    }

    List<BuyerView> customerOrders(String customer) {
        return store.orders("AND o.customer_id = ? ORDER BY o.created_at DESC LIMIT 100", customer)
                .stream().map(this::buyerSummary).toList();
    }

    List<MerchantView> merchantOrders(String shop) {
        return store.orders("AND o.shop_id = ? ORDER BY (c.status IN ('open', 'claimed')) DESC, (o.status = 'paid_pending_confirm') DESC, o.created_at DESC LIMIT 200", shop)
                .stream().map(order -> merchantView(order, false)).toList();
    }

    List<MerchantView> merchantExceptions(String shop, int page) {
        if (page < 0) throw bad("页码无效");
        return store.orders("""
                AND o.shop_id = ? AND c.status IN ('open', 'claimed')
                ORDER BY c.escalation_due_at, o.number LIMIT 30 OFFSET ?
                """, shop, page * 30L).stream().map(order -> merchantView(order, false)).toList();
    }

    MerchantView merchantOrder(String shop, String number) {
        var order = receipts.findOrder(shop, number);
        if (order.merchantViewedAt() == null && VIEWED_STATUSES.contains(order.status())) {
            jdbc.update("""
                    UPDATE mall_order SET merchant_viewed_at = CURRENT_TIMESTAMP(6)
                    WHERE shop_id = ? AND number = ? AND order_type = 'digital'
                      AND merchant_viewed_at IS NULL AND status = ?
                    """, shop, number, order.status());
            order = receipts.findOrder(shop, number);
        }
        return merchantView(order, true);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    MerchantView cancel(String shop, String number) {
        var order = store.lock(shop, number);
        if ("cancelled".equals(order.status())) return merchantView(order, true);
        if ((!"unpaid".equals(order.status()) && !"paid_pending_confirm".equals(order.status()))
                || exceptions.confirmedPayment(number))
            throw conflict("当前订单已确认收款，请先核实履约及退款情况");
        store.cancel(order, "merchant_cancelled", null);
        return merchantView(store.lock(shop, number), true);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    MerchantView beginRefund(String shop, String number, BeginRefund input) {
        var order = store.lock(shop, number);
        if ("refund_pending".equals(order.status())) throw conflict("退款已在处理中，请核对原渠道结果");
        boolean manual = "delivering".equals(order.status()) && "manual".equals(order.mode());
        boolean failed = "fulfill_failed".equals(order.status()) &&
                (order.requestNo() == null || (order.upstreamStatus() != null && RESOLVED_PURCHASE_STATES.contains(order.upstreamStatus())));
        if ("delivered".equals(order.status())) throw conflict("订单已交付，请按售后处理");
        if (!"paid_pending_confirm".equals(order.status()) && !failed && !manual)
            throw conflict("当前订单无法启动退款，请先核对上游采购结果");
        if (manual && !Boolean.TRUE.equals(input.manualDeliveryClear()))
            throw bad("请确认尚未完成手动履约，或已撤销实际充值");
        jdbc.update("""
                UPDATE mall_order SET refund_previous_status = ?, status = 'refund_pending', upstream_next_check_at = NULL,
                    refund_started_at = CURRENT_TIMESTAMP(6)
                WHERE shop_id = ? AND number = ?
                """, order.status(), shop, number);
        return merchantView(store.lock(shop, number), true);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    MerchantView resumeAfterRefund(String shop, String number, ResumeRefund input) {
        var order = store.lock(shop, number);
        if (!"refund_pending".equals(order.status())) throw conflict("订单当前不在退款处理中");
        if (!Boolean.TRUE.equals(input.noRefund())) throw bad("请确认未发起退款，或渠道已明确退款失败");
        jdbc.update("""
                UPDATE mall_order SET status = ?, refund_previous_status = NULL, refund_started_at = NULL,
                    manual_delivery_started_at = IF(status = 'delivering', CURRENT_TIMESTAMP(6), manual_delivery_started_at)
                WHERE shop_id = ? AND number = ?
                """, order.refundPreviousStatus(), shop, number);
        return merchantView(store.lock(shop, number), true);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    MerchantView closeRefund(String shop, String number, CloseRefund input, String operator) {
        var order = store.lock(shop, number);
        if ("cancelled".equals(order.status()) && "refunded".equals(order.closeKind())) return merchantView(order, true);
        if (!"refund_pending".equals(order.status())) throw conflict("请先启动退款并停止发货");
        if (!input.refunded()) throw bad("请先在收款渠道核对退款已成功");
        String reason = DigitalShopSettings.text(input.reason(), 500, "关单备注");
        if (reason.isBlank()) throw bad("请填写退款关单备注");
        String reference = receipts.confirmOrderRefund(order, input.payment(), input.refundCents(),
                input.refundedAt(), input.refundReference(), operator);
        store.cancel(order, "refunded", reason);
        exceptions.resolveLocked(order, "refunded", reference);
        return merchantView(store.lock(shop, number), true);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    void expire(String shop, String number) {
        var order = store.lock(shop, number);
        if ("unpaid".equals(order.status()) && !exceptions.confirmedPayment(number)) store.cancel(order, "expired", null);
    }

    Optional<PublicOrderLookupView> guestProgress(Lookup input) {
        if (input.orderNumber() == null || input.phone() == null || !input.phone().matches("1[0-9]{10}")
                || input.shopSlug() != null && !input.shopSlug().matches("[a-z0-9-]{1,32}")) {
            return Optional.empty();
        }
        return store.guestProgress(input.orderNumber(), input.phone(), input.shopSlug());
    }

    record Lookup(String orderNumber, String phone, String shopSlug) {
        Lookup {
            if (orderNumber != null) orderNumber = orderNumber.strip();
            orderNumber = validOrderNumber(orderNumber) ? UUID.fromString(orderNumber).toString() : null;
            if (phone != null) phone = phone.strip();
        }

        @Override
        public String toString() { return "Lookup[redacted]"; }
    }

    private BuyerView buyerView(DigitalOrderStore.Row order) {
        var payment = settings.get(order.shop());
        String qr = null;
        boolean debitReported = order.paymentQrId() != null && "unpaid".equals(order.status()) && paymentQr.debitReported(order.number());
        if ("unpaid".equals(order.status()) && !debitReported && paymentDeadline(order).isAfter(Instant.now())) {
            qr = order.paymentQrId() == null ? order.legacyQrUrl() : paymentQr.buyerImage(order.shop(), order.paymentQrId());
        }
        return view(order, qr, payment.paymentNotice(), payment.contactWechat(), true, debitReported);
    }

    private static Instant paymentDeadline(DigitalOrderStore.Row order) {
        return order.createdAt().plus(java.time.Duration.ofMinutes(30));
    }

    private BuyerView buyerSummary(DigitalOrderStore.Row order) {
        return view(order, null, null, null, false, false);
    }

    private static BuyerView view(DigitalOrderStore.Row order, String qr, String notice, String contact, boolean detail, boolean debitReported) {
        boolean delivered = detail && "delivered".equals(order.status());
        var recipient = delivered && "direct_recharge".equals(order.kind()) ? order.snapshot().fields().stream()
                .filter(DigitalProductFields.BuyerField::required).map(field -> order.inputs().get(field.name()))
                .filter(Objects::nonNull).findFirst().map(DigitalOrders::mask).orElse(null) : null;
        return new BuyerView(order.number(), order.shop(), order.shopName(), order.product(), order.item(), order.variantName(),
                order.quantity(), order.totalCents(), order.status(), order.channel(), order.kind(), qr, notice, contact,
                delivered && "card_secret".equals(order.kind()) ? order.secret() : null, delivered ? order.note() : null,
                detail ? order.snapshot().usageGuide() : null, recipient, order.createdAt(), order.markedAt(),
                order.confirmedAt(), order.deliveredAt(), detail ? order.paymentQrId() : null, debitReported, paymentDeadline(order),
                order.merchantViewedAt(), order.closedAt(), order.closeKind(),
                FulfillmentExceptionQueue.buyerProgress(order.buyerProgressCode()), order.nextReplyAt());
    }

    static MerchantView merchantView(DigitalOrderStore.Row order, boolean detail) {
        return new MerchantView(order.number(), order.shop(), order.product(), order.item(), order.variantName(), order.quantity(),
                order.totalCents(), order.status(), order.channel(), order.phone(), order.mode(), order.kind(),
                detail ? order.inputs() : Map.of(), detail ? order.secret() : null, detail ? order.note() : null,
                order.createdAt(), order.markedAt(), order.confirmedAt(), order.deliveredAt(), order.verifiedBy(),
                detail ? order.verificationNote() : null, order.requestNo(), order.tradeNo(), order.cost(), order.upstreamStatus(),
                order.upstreamError(), order.resolvedBy(), detail ? order.resolutionNote() : null, order.paymentQrLabel(),
                order.closedAt(), order.closeKind(), detail ? order.cancelReason() : null, detail ? order.refundPreviousStatus() : null,
                order.exceptionStatus(), order.exceptionKind());
    }

    private static void authorize(DigitalOrderStore.Row order, String customer, String token) {
        if (customer != null && customer.equals(order.customer())) return;
        String hash = tokenHash(token);
        if (customer == null && order.customer() == null && hash != null && order.tokenHash() != null
                && MessageDigest.isEqual(hash.getBytes(StandardCharsets.US_ASCII), order.tokenHash().getBytes(StandardCharsets.US_ASCII))) return;
        throw notFound();
    }

    private static String tokenHash(String token) {
        if (token == null || !token.matches("[A-Za-z0-9_-]{43}")) return null;
        byte[] raw = Base64.getUrlDecoder().decode(token);
        if (!Base64.getUrlEncoder().withoutPadding().encodeToString(raw).equals(token)) return null;
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static Map<String, String> inputs(Map<String, String> supplied, List<DigitalProductFields.BuyerField> fields) {
        Map<String, String> values = supplied == null ? Map.of() : supplied;
        var accepted = new LinkedHashMap<String, String>();
        if (values.keySet().stream().anyMatch(key -> fields.stream().noneMatch(field -> field.name().equals(key))))
            throw bad("下单信息已变化，请重新加载商品");
        for (var field : fields) {
            String value = DigitalShopSettings.text(values.get(field.name()), 512, field.label());
            if (field.required() && value.isBlank()) throw bad("请填写" + field.label());
            if (field.name().toLowerCase(java.util.Locale.ROOT).contains("email")
                    && !value.isBlank() && !value.matches("[^\\s@]+@[^\\s@]+\\.[^\\s@]+")) throw bad("请核对" + field.label());
            if (!value.isBlank()) accepted.put(field.name(), value);
        }
        return accepted;
    }

    static String uuid(String value, String label) {
        if (!validOrderNumber(value))
            throw bad(label + "无效");
        return UUID.fromString(value).toString();
    }

    private static boolean validOrderNumber(String value) {
        return value != null && ORDER_NUMBER.matcher(value).matches();
    }

    private static String mask(String value) {
        String prefix = value.substring(0, value.offsetByCodePoints(0, 1));
        int at = value.indexOf('@');
        return prefix + "***" + (at > 0 ? value.substring(at) : "");
    }

    static ResponseStatusException notFound() { return new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到订单或订单不可访问"); }
    static ResponseStatusException conflict(String message) { return new ResponseStatusException(HttpStatus.CONFLICT, message); }

    record Place(String shopId, String productId, String variantId, int quantity, String phone, String paymentChannel,
                 Map<String, String> buyerInputs, String requestId, String guestQueryToken, Integer confirmedPrice) {
        @Override public String toString() { return "DigitalPlace[requestId=" + requestId + "]"; }
    }

    record SwitchPayment(String qrId, boolean noDebit) {}
    record PaymentIssue(String qrId, String reason) {}

    record BeginRefund(Boolean manualDeliveryClear) {}
    record ResumeRefund(Boolean noRefund) {}
    record CloseRefund(String reason, boolean refunded, long refundCents, LocalDateTime refundedAt,
                       String refundReference, PaymentReceipts.Evidence payment) {}

    record BuyerView(String number, String shopId, String shopName, String productId, String itemName, String variantName,
                     int quantity, long totalCents, String status, String paymentChannel, String deliveryKind, String qrUrl,
                     String paymentNotice, String contactWechat, String deliverySecret, String deliveryNote, String usageGuide,
                     String maskedRecipient, Instant createdAt, Instant buyerMarkedPaidAt, Instant confirmedPaidAt, Instant deliveredAt, String paymentQrId, boolean paymentReviewRequired, Instant paymentExpiresAt,
                     Instant merchantViewedAt, Instant closedAt, String closeKind, String buyerProgress, Instant nextReplyAt) {}

    record MerchantView(String number, String shopId, String productId, String itemName, String variantName,
                        int quantity, long totalCents, String status, String paymentChannel, String buyerPhone, String deliveryMode,
                        String deliveryKind, Map<String, String> buyerInputs, String deliverySecret, String deliveryNote,
                        Instant createdAt, Instant buyerMarkedPaidAt, Instant confirmedPaidAt, Instant deliveredAt,
                        String verifiedBy, String verificationNote, String upstreamRequestNo, String upstreamTradeNo,
                        Long upstreamCostCents, String upstreamStatus, String upstreamError, String resolvedBy, String resolutionNote, String paymentQrLabel,
                        Instant closedAt, String closeKind, String cancelReason, String refundPreviousStatus, String exceptionStatus, String exceptionKind) {}

    private record PlaceShop(String name, boolean enabled) {}
    private record CatalogProduct(String name, int stock, String usageGuide) {}
    private record CatalogVariant(String name, int stock, int price, String mode, String kind, String code, String race,
                                  String sku, String buyerFields) {}
}
