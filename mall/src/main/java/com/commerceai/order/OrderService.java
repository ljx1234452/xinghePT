package com.commerceai.order;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.commerceai.product.PublicCatalogChanged;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.ErrorResponseException;
import org.springframework.web.server.ResponseStatusException;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.*;

/**
 * 订单核心领域服务，统一承载单品直购、购物车合并结算、订单状态机推进、取消申请审批及库存扣减/回补。
 *
 * <p>核心架构与并发安全设计：
 * <ul>
 *   <li>状态机：{@code pending}（待发货） -> {@code shipped}（已发货） -> {@code completed}（已收货完成）；
 *       {@code pending} 阶段可经商家主动取消或商家批准顾客取消申请流转为 {@code cancelled}（同步回补商品与规格库存）。</li>
 *   <li>死锁避免加锁顺序：多商品结算与取消回补库存时，统一先锁定顾客/店铺/订单，再按 {@code productId}（及 {@code variantKey}）字典序固定顺序加 {@code FOR UPDATE} 商品锁，彻底消除交叉加锁死锁。</li>
 *   <li>下单幂等与防篡改：依赖 {@code (customer_id, request_id)} 实现下单请求幂等重放；对比前端提交的 {@code confirmedPrice} 与加锁后最新售价，不一致时抛出携带 {@code latestPrice(s)} 扩展字段的 409 ProblemDetail。</li>
 *   <li>历史表兼容：通过 {@link #ORDER_TABLES} {@code UNION ALL} 统一读取早期单行表 {@code mall_order_item} 与多行明细表 {@code mall_order_line}。</li>
 * </ul>
 */
@Service
public class OrderService {
    private static final String ORDER_COLUMNS = "SELECT o.*, i.line_number, i.product_id, i.variant_id, i.shop_name, i.item_name, i.variant_name, i.price_cents, i.quantity";
    // 兼容历史单品订单表（mall_order_item）与多明细行订单表（mall_order_line），统一暴露 line_number 供订单与售后查询复用
    static final String ORDER_TABLES = """
             FROM mall_order o JOIN (
                 SELECT order_number, 1 AS line_number, product_id, variant_id, shop_name, item_name, variant_name, price_cents, quantity FROM mall_order_item
                 UNION ALL
                 SELECT order_number, line_number, product_id, variant_id, shop_name, item_name, variant_name, price_cents, quantity FROM mall_order_line
             ) i ON i.order_number = o.number
            """;
    private static final String READ_COLUMNS = ORDER_COLUMNS + """
            , oc.cancelled_by, oc.reason AS cancellation_reason, cr.id AS cancel_request_id, cr.status AS cancel_request_status,
              cr.reason AS cancel_request_reason, cr.review_reason, cr.requested_at, cr.reviewed_at
            """;
    private static final String READ_TABLES = ORDER_TABLES + """
             LEFT JOIN mall_order_cancellation oc ON oc.order_number = o.number
             LEFT JOIN mall_order_cancel_request cr ON cr.id = (
                 SELECT MAX(history.id) FROM mall_order_cancel_request history WHERE history.order_number = o.number
             )
            """;
    private static final String QUERY = READ_COLUMNS + READ_TABLES;
    private static final String MERCHANT_QUERY = READ_COLUMNS + ", c.username AS buyer_username, c.nickname AS buyer_nickname"
            + READ_TABLES + " LEFT JOIN customer_account c ON c.id = o.customer_id";
    private final JdbcTemplate jdbc;
    private final CartService cart;
    private final ApplicationEventPublisher events;

    public OrderService(JdbcTemplate jdbc, CartService cart, ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.cart = cart;
        this.events = events;
    }

    /**
     * 商品详情页单品直购：加顾客锁完成 {@code requestId} 幂等检查后，依次锁定营业店铺与目标商品核验库存及确认单价，扣减库存并发布目录变更事件。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Order place(String customer, Place input) {
        String requestId = uuid(input.requestId(), "订单请求编号无效。");
        cart.lockCustomer(customer);
        var previous = readOrders(false, "o.customer_id = ? AND o.request_id = ?", customer, requestId);
        if (!previous.isEmpty()) return previous.getFirst();
        String productId = uuid(input.productId(), "商品编号无效。");
        String variantId = input.variantId() == null ? null : uuid(input.variantId(), "款式编号无效。");
        if (input.quantity() < 1 || input.confirmedPrice() < 1) throw bad("请核对购买数量和单价。");
        DeliveryAddress delivery = new DeliveryAddress(input.recipient(), input.phone(), input.address()).validated();
        String shopName = lockEnabledShop(input.shopId());
        Item item = prepareItem(input.shopId(), productId, variantId, input.quantity(), false);
        if (item.price() != input.confirmedPrice()) throw changed("商品售价已更新，请核对最新金额后重新提交。", "latestPrice", item.price());
        return saveOrder(customer, input.shopId(), shopName, requestId, delivery, List.of(item));
    }

    /**
     * 购物车单店铺合并结算：校验所选条目与当前购物车数量快照完全一致后，按 {@code productId + variantKey} 排序依次加商品行锁校验库存与价格，
     * 落库订单并扣减库存后原子移除已结算的购物车条目。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Order placeFromCart(String customer, CartCheckout input) {
        String requestId = uuid(input.requestId(), "订单请求编号无效。");
        cart.lockCustomer(customer);
        var previous = readOrders(false, "o.customer_id = ? AND o.request_id = ?", customer, requestId);
        if (!previous.isEmpty()) return previous.getFirst();
        if (input.items() == null || input.items().isEmpty() || input.delivery() == null) throw bad("请选择结算商品并核对收货信息。");
        DeliveryAddress delivery = input.delivery().validated();
        var available = new HashMap<String, CartService.Pick>();
        for (var pick : cart.picks(customer, input.shopId())) available.put(pick.id(), pick);
        var selected = new ArrayList<CartService.Pick>();
        var prices = new HashMap<String, Integer>();
        for (Selection line : input.items()) {
            if (line == null || line.quantity() < 1 || line.confirmedPrice() < 1 || prices.putIfAbsent(line.id(), line.confirmedPrice()) != null) {
                throw bad("请核对购物车中的结算商品。");
            }
            var pick = available.get(line.id());
            if (pick == null || pick.quantity() != line.quantity()) throw conflict("购物车已变化，请返回购物车重新选择。");
            selected.add(pick);
        }
        String shopName = lockEnabledShop(input.shopId());
        selected.sort(Comparator.comparing(CartService.Pick::productId).thenComparing(CartService.Pick::variantKey));
        var items = new ArrayList<Item>();
        var revisedPrices = new LinkedHashMap<String, Integer>();
        for (var pick : selected) {
            Item item = prepareItem(input.shopId(), pick.productId(), pick.variantId(), pick.quantity(), true);
            items.add(item);
            if (item.price() != prices.get(pick.id())) revisedPrices.put(pick.id(), item.price());
        }
        if (!revisedPrices.isEmpty()) throw changed("商品价格已更新，请核对新金额并重新确认。", "latestPrices", revisedPrices);
        Order result = saveOrder(customer, input.shopId(), shopName, requestId, delivery, items);
        for (var pick : selected) cart.delete(customer, pick.id());
        return result;
    }

    private Item prepareItem(String shop, String productId, String variantId, int quantity, boolean fromCart) {
        var product = lockProduct(shop, productId);
        if (!product.published()) throw conflict("「" + product.name() + "」已下架，请重新选择。");
        var variants = jdbc.query("SELECT id, name, price_cents, stock FROM product_variant WHERE product_id = ?",
                (row, n) -> new Variant(row.getString(1), row.getString(2), row.getInt(3), row.getInt(4)), productId);
        Variant variant = variantId == null ? null : variants.stream().filter(v -> v.id().equals(variantId)).findFirst().orElse(null);
        if ((variantId == null && !variants.isEmpty()) || (variantId != null && variant == null)) {
            throw conflict("商品款式已变化，请返回详情重新选款。");
        }
        int stock = variant == null ? product.stock() : variant.stock();
        int price = variant == null ? product.price() : variant.price();
        if (stock < quantity) {
            String message = fromCart ? "「" + product.name() + (variant == null ? "" : " · " + variant.name()) + "」现有库存 " + stock + " 件，请返回购物车调整数量。"
                    : "可售数量已变化，请调整数量。";
            throw changed(message, "available", stock);
        }
        return new Item(productId, variantId, product.name(), variant == null ? null : variant.name(), price, quantity);
    }

    private Order saveOrder(String customer, String shop, String shopName, String requestId, DeliveryAddress delivery, List<Item> items) {
        long total = 0;
        for (Item item : items) total = Math.addExact(total, (long) item.price() * item.quantity());
        String number = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO mall_order (number, customer_id, shop_id, request_id, order_type, status, total_cents, recipient, phone, address)
                VALUES (?, ?, ?, ?, 'physical', 'pending', ?, ?, ?, ?)
                """, number, customer, shop, requestId, total,
                delivery.recipient(), delivery.phone(), delivery.address());
        int position = 0;
        for (Item item : items) {
            jdbc.update("""
                    INSERT INTO mall_order_line (order_number, line_number, product_id, variant_id, shop_name, item_name, variant_name, price_cents, quantity)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, number, ++position, item.productId(), item.variantId(), shopName, item.itemName(), item.variantName(), item.price(), item.quantity());
            adjustStock(shop, item.productId(), item.variantId(), -item.quantity());
        }
        events.publishEvent(new PublicCatalogChanged(shop));
        return forCustomer(customer, number);
    }

    public List<Order> customerOrders(String customer) {
        return readOrders(false, "o.customer_id = ?", customer);
    }

    List<Order> customerOrders(String customer, String shop) {
        return shop == null ? customerOrders(customer)
                : readOrders(false, "o.customer_id = ? AND o.shop_id = ?", customer, shop);
    }

    public List<Order> merchantOrders(String shop) {
        return readOrders(true, "o.shop_id = ?", shop);
    }

    public Order forCustomer(String customer, String number) {
        checkOrderNumber(number);
        return readOrders(false, "o.customer_id = ? AND o.number = ?", customer, number).stream().findFirst().orElseThrow(OrderService::notFound);
    }

    Order forCustomer(String customer, String number, String shop) {
        if (shop == null) return forCustomer(customer, number);
        checkOrderNumber(number);
        return readOrders(false, "o.customer_id = ? AND o.number = ? AND o.shop_id = ?", customer, number, shop)
                .stream().findFirst().orElseThrow(OrderService::notFound);
    }

    /** 按 36 位完整订单号或 8 位十六进制短前缀在指定顾客与可选店铺边界内检索匹配订单（最多返回 9 条用于歧义检测）。 */
    List<Order> scopedOrderReferences(String customer, String shop, String reference) {
        if (reference == null || !reference.matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}|[0-9a-f]{8}")) return List.of();
        var numbers = jdbc.query("""
                SELECT number FROM mall_order WHERE customer_id = ? AND (? IS NULL OR shop_id = ?)
                AND number LIKE ? LIMIT 9
                """, (row, index) -> row.getString(1), customer, shop, shop,
                reference.length() == 8 ? reference + "%" : reference);
        return ordersByNumbers(customer, shop, numbers);
    }

    /** 供智能客服内部工具按状态与商品/规格/店铺关键字分页搜索顾客订单：先查去重订单号再回表装载完整商品行。 */
    List<Order> searchCustomerOrders(String customer, String shop, String keyword, String status, long offset, int limit) {
        var args = new ArrayList<Object>(Arrays.asList(customer, shop, shop));
        String filter = " WHERE o.customer_id = ? AND (? IS NULL OR o.shop_id = ?)";
        if (status != null) {
            filter += " AND o.status = ?";
            args.add(status);
        }
        if (keyword != null) {
            filter += " AND (LOCATE(LOWER(?), LOWER(i.item_name)) > 0 OR LOCATE(LOWER(?), LOWER(i.variant_name)) > 0"
                    + " OR LOCATE(LOWER(?), LOWER(i.shop_name)) > 0)";
            args.addAll(List.of(keyword, keyword, keyword));
        }
        args.add(limit);
        args.add(offset);
        var numbers = jdbc.query("SELECT DISTINCT o.number, o.created_at" + ORDER_TABLES + filter
                        + " ORDER BY o.created_at DESC, o.number DESC LIMIT ? OFFSET ?",
                (row, index) -> row.getString(1), args.toArray());
        return ordersByNumbers(customer, shop, numbers);
    }

    private List<Order> ordersByNumbers(String customer, String shop, List<String> numbers) {
        if (numbers.isEmpty()) return List.of();
        var args = new ArrayList<Object>(Arrays.asList(customer, shop, shop));
        args.addAll(numbers);
        String placeholders = String.join(",", Collections.nCopies(numbers.size(), "?"));
        return readOrders(false, "o.customer_id = ? AND (? IS NULL OR o.shop_id = ?) AND o.number IN (" + placeholders + ")",
                args.toArray());
    }

    public Order forMerchant(String shop, String number) {
        checkOrderNumber(number);
        return readOrders(true, "o.shop_id = ? AND o.number = ?", shop, number).stream().findFirst().orElseThrow(OrderService::notFound);
    }

    /** 顾客提交待发货订单取消申请：锁定订单状态确认无未决申请后写入 {@code mall_order_cancel_request}，交由商家审批。 */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Order requestCancellation(String customer, String number, String reason) {
        requireStatus(lockStatus("customer_id", customer, number), "pending");
        var order = forCustomer(customer, number);
        jdbc.update("INSERT INTO mall_order_cancel_request (order_number, status, reason) VALUES (?, 'pending', ?)",
                number, cancellationApplicationReason(order, reason));
        return forCustomer(customer, number);
    }

    /** 校验订单处于 {@code pending} 且不存在待审批取消申请，返回规范化后的取消原因（供客服生成确认卡片预检复用）。 */
    static String cancellationApplicationReason(Order order, String reason) {
        requireStatus(order.status(), "pending");
        if (hasPendingCancelRequest(order)) throw conflict("取消申请已提交，请等待商家审批。");
        return cancellationReason(reason);
    }

    /** 商家直接取消待发货订单：若顾客已提交取消申请，强制要求商家走审批接口而非绕过申请直接取消。 */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Order cancelForMerchant(String shop, String number, String reason) {
        lockEnabledShop(shop);
        requireStatus(lockStatus("shop_id", shop, number), "pending");
        var order = forMerchant(shop, number);
        if (hasPendingCancelRequest(order)) throw conflict("请先审批顾客的取消申请。");
        cancelPending(order, "merchant", cancellationReason(reason));
        return forMerchant(shop, number);
    }

    /** 商家审批顾客取消申请：核对目标 {@code requestId} 仍处于 {@code pending} 后，批准则取消订单并回补库存，驳回则记录原因。 */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Order reviewCancellation(String shop, String number, CancelReview decision) {
        lockEnabledShop(shop);
        requireStatus(lockStatus("shop_id", shop, number), "pending");
        var order = forMerchant(shop, number);
        var request = order.cancelRequest();
        if (!hasPendingCancelRequest(order) || !request.id().equals(decision.requestId())) {
            throw conflict("取消申请已变化，请刷新订单后重试。");
        }
        String status;
        String reviewReason = null;
        if ("approve".equals(decision.action())) {
            cancelPending(order, "customer", request.reason());
            status = "approved";
        } else if ("reject".equals(decision.action())) {
            reviewReason = text(decision.reason(), 200, "驳回原因");
            status = "rejected";
        } else {
            throw bad("请选择批准或驳回。");
        }
        jdbc.update("""
                UPDATE mall_order_cancel_request SET status = ?, review_reason = ?, reviewed_at = CURRENT_TIMESTAMP(6)
                WHERE id = ? AND order_number = ?
                """, status, reviewReason, Long.parseLong(request.id()), number);
        return forMerchant(shop, number);
    }

    private static boolean hasPendingCancelRequest(Order order) {
        return order.cancelRequest() != null && order.cancelRequest().status().equals("pending");
    }

    private static String cancellationReason(String rawReason) {
        String reason = rawReason == null ? "" : rawReason.strip();
        if (reason.isEmpty() || reason.codePointCount(0, reason.length()) > 200) throw bad("请输入取消原因，最多 200 字。");
        return reason;
    }

    /** 执行待发货订单取消：按 {@code productId} 升序锁定商品并回补规格与主商品库存，更新订单为 {@code cancelled} 并广播公开目录刷新事件。 */
    private void cancelPending(Order order, String actor, String reason) {
        for (Item line : order.items().stream().sorted(Comparator.comparing(Item::productId)).toList()) {
            lockProduct(order.shopId(), line.productId());
            adjustStock(order.shopId(), line.productId(), line.variantId(), line.quantity());
        }
        jdbc.update("UPDATE mall_order SET status = 'cancelled', closed_at = CURRENT_TIMESTAMP(6) WHERE number = ?", order.number());
        jdbc.update("INSERT INTO mall_order_cancellation (order_number, cancelled_by, reason) VALUES (?, ?, ?)",
                order.number(), actor, reason);
        events.publishEvent(new PublicCatalogChanged(order.shopId()));
    }

    @Transactional
    public Order receive(String customer, String number) {
        requireStatus(lockStatus("customer_id", customer, number), "shipped");
        jdbc.update("UPDATE mall_order SET status = 'completed', closed_at = CURRENT_TIMESTAMP(6) WHERE number = ?", number);
        return forCustomer(customer, number);
    }

    /** 商家发货：锁定店铺与订单后检查虚拟列 {@code active_order} 确认无待审批取消申请，再写入承运商与运单号将状态置为 {@code shipped}。 */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Order ship(String shop, String number, Shipping input) {
        String carrier = text(input.carrier(), 40, "快递公司");
        String tracking = text(input.tracking(), 48, "运单号");
        lockEnabledShop(shop);
        requireStatus(lockStatus("shop_id", shop, number), "pending");
        boolean waiting = Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM mall_order_cancel_request WHERE active_order = ?)
                """, Boolean.class, number));
        if (waiting) throw conflict("订单有待审批的取消申请，请先处理申请。");
        jdbc.update("""
                UPDATE mall_order SET status = 'shipped', carrier = ?, tracking = ?, shipped_at = CURRENT_TIMESTAMP(6) WHERE number = ?
                """, carrier, tracking, number);
        return forMerchant(shop, number);
    }

    private String lockStatus(String scope, String owner, String number) {
        checkOrderNumber(number);
        return jdbc.query("SELECT status FROM mall_order WHERE " + scope + " = ? AND number = ? AND order_type = 'physical' FOR UPDATE",
                (row, index) -> row.getString(1), owner, number).stream().findFirst().orElseThrow(OrderService::notFound);
    }

    private static void checkOrderNumber(String number) {
        if (number == null || number.length() != 36) throw notFound();
    }

    private String lockEnabledShop(String shop) {
        return jdbc.query("SELECT name, enabled FROM platform_shop WHERE id = ? FOR UPDATE",
                (row, n) -> row.getBoolean("enabled") ? row.getString("name") : "", shop)
                .stream().findFirst().filter(name -> !name.isEmpty()).orElseThrow(() -> conflict("店铺暂不可用。"));
    }

    private Product lockProduct(String shop, String product) {
        return jdbc.query("SELECT name, published, stock, price_cents FROM product WHERE id = ? AND tenant_id = ? AND product_type = 'physical' FOR UPDATE",
                (row, n) -> new Product(row.getString(1), row.getBoolean(2), row.getInt(3), row.getInt(4)), product, shop)
                .stream().findFirst().orElseThrow(() -> conflict("商品暂不可用。"));
    }

    private void adjustStock(String shop, String product, String variant, int delta) {
        if (variant != null && jdbc.update("""
                UPDATE product_variant SET stock = stock + ?
                WHERE id = ? AND product_id = ? AND stock + ? BETWEEN 0 AND 2147483647
                """, delta, variant, product, delta) != 1) throw conflict("该款库存无法更新，请核对商品库存。");
        // The product row is locked by both ordering and the merchant editor.
        if (jdbc.update("""
                UPDATE product SET stock = stock + ?,
                    updated_at = GREATEST(CURRENT_TIMESTAMP(6), TIMESTAMPADD(MICROSECOND, 1, updated_at))
                WHERE id = ? AND tenant_id = ? AND stock + ? BETWEEN 0 AND 2147483647
                """, delta, product, shop, delta) != 1) throw conflict("商品库存无法更新，请核对商品库存。");
    }

    private List<Order> readOrders(boolean merchant, String filter, Object... args) {
        String sql = (merchant ? MERCHANT_QUERY : QUERY) + " WHERE o.order_type = 'physical' AND " + filter
                + " ORDER BY o.created_at DESC, o.number DESC, i.line_number";
        return jdbc.query(sql, rows -> {
            var orders = new ArrayList<Order>();
            boolean more = rows.next();
            while (more) {
                var items = new ArrayList<Item>();
                String username = merchant ? rows.getString("buyer_username") : null;
                var order = readOrder(rows, username == null ? null : new Buyer(username, rows.getString("buyer_nickname")), cancellation(rows), items);
                do {
                    items.add(new Item(rows.getInt("line_number"), rows.getString("product_id"), rows.getString("variant_id"), rows.getString("item_name"),
                            rows.getString("variant_name"), rows.getInt("price_cents"), rows.getInt("quantity")));
                    more = rows.next();
                } while (more && order.number().equals(rows.getString("number")));
                orders.add(order);
            }
            return orders;
        }, args);
    }

    private static Cancellation cancellation(ResultSet row) throws SQLException {
        String actor = row.getString("cancelled_by");
        return actor == null ? null : new Cancellation(actor, row.getString("cancellation_reason"));
    }

    private static Order readOrder(ResultSet row, Buyer buyer, Cancellation cancellation, List<Item> items) throws SQLException {
        Timestamp shipped = row.getTimestamp("shipped_at");
        Timestamp closed = row.getTimestamp("closed_at");
        String cancelRequestId = row.getString("cancel_request_id");
        Timestamp reviewed = row.getTimestamp("reviewed_at");
        CancelRequest cancelRequest = cancelRequestId == null ? null : new CancelRequest(cancelRequestId, row.getString("cancel_request_status"),
                row.getString("cancel_request_reason"), row.getString("review_reason"), row.getTimestamp("requested_at").getTime(),
                reviewed == null ? null : reviewed.getTime());
        return new Order(row.getString("number"), row.getString("shop_id"), row.getString("shop_name"),
                row.getString("product_id"), row.getString("item_name"), row.getString("variant_id"), row.getString("variant_name"),
                row.getInt("price_cents"), row.getInt("quantity"), row.getLong("total_cents"), row.getString("status"),
                new DeliveryAddress(row.getString("recipient"), row.getString("phone"), row.getString("address")),
                shipped == null ? null : new Shipping(row.getString("carrier"), row.getString("tracking")),
                row.getTimestamp("created_at").getTime(), shipped == null ? null : shipped.getTime(), closed == null ? null : closed.getTime(),
                buyer, cancellation, cancelRequest, Collections.unmodifiableList(items));
    }

    private static void requireStatus(String actual, String expected) {
        if (!expected.equals(actual)) throw conflict("订单状态已变化，请查看最新详情。");
    }

    static String uuid(String id, String message) {
        try {
            if (id != null && id.length() == 36) return UUID.fromString(id).toString();
        } catch (IllegalArgumentException ignored) {
            // The API returns the caller-facing validation message below.
        }
        throw bad(message);
    }

    private static String text(String raw, int max, String label) {
        String value = raw == null ? "" : raw.strip();
        if (value.isEmpty() || value.codePointCount(0, value.length()) > max) throw bad("请核对" + label + "。");
        return value;
    }

    private static ResponseStatusException bad(String detail) { return new ResponseStatusException(HttpStatus.BAD_REQUEST, detail); }
    private static ResponseStatusException conflict(String detail) { return new ResponseStatusException(HttpStatus.CONFLICT, detail); }
    private static ResponseStatusException notFound() { return new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到该订单。"); }

    private static ErrorResponseException changed(String message, String field, Object value) {
        var problem = ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, message);
        problem.setProperty(field, value);
        return new ErrorResponseException(HttpStatus.CONFLICT, problem, null);
    }

    record Product(String name, boolean published, int stock, int price) {}
    record Variant(String id, String name, int price, int stock) {}
    record Selection(String id, int quantity, int confirmedPrice) {}
    record CartCheckout(String requestId, String shopId, DeliveryAddress delivery, List<Selection> items) {}
    record Item(int lineNumber, String productId, String variantId, String itemName, String variantName, int price, int quantity) {
        Item(String productId, String variantId, String itemName, String variantName, int price, int quantity) {
            this(0, productId, variantId, itemName, variantName, price, quantity);
        }
    }
    record Shipping(String carrier, String tracking) {}
    record Cancellation(String by, String reason) {
        @Override public String toString() { return "Cancellation[by=" + by + "]"; }
    }
    record CancelRequest(String id, String status, String reason, String reviewReason, long requestedAt, Long reviewedAt) {
        @Override public String toString() { return "CancelRequest[id=" + id + ", status=" + status + "]"; }
    }
    record CancelReview(String requestId, String action, String reason) {
        @Override public String toString() { return "CancelReview[requestId=" + requestId + ", action=" + action + "]"; }
    }
    record Buyer(String username, String nickname) {
        @Override public String toString() { return "Buyer[protected]"; }
    }
    record Place(String requestId, String shopId, String productId, String variantId, int quantity, int confirmedPrice,
                 String recipient, String phone, String address) {
        @Override public String toString() { return "Place[requestId=" + requestId + "]"; }
    }
    record Order(String number, String shopId, String shopName, String productId, String itemName, String variantId, String variantName,
                 int price, int quantity, long totalCents, String status, DeliveryAddress address, Shipping shipping,
                 long createdAt, Long shippedAt, Long closedAt, @JsonInclude(JsonInclude.Include.NON_NULL) Buyer buyer,
                 @JsonInclude(JsonInclude.Include.NON_NULL) Cancellation cancellation,
                 @JsonInclude(JsonInclude.Include.NON_NULL) CancelRequest cancelRequest, List<Item> items) {}
}
