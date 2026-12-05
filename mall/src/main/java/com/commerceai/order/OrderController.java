package com.commerceai.order;

import com.commerceai.security.MerchantIdentity;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.*;

import java.security.Principal;
import java.util.List;

/**
 * 顾客账户会话、收货地址簿及顾客/商家双端订单生命周期 HTTP 控制器。
 *
 * <p>安全与隔离契约：
 * <ul>
 *   <li>顾客端（{@code /api/customer/...}）：通过 Spring Security {@link Principal} 限定 {@code customerId}，并提供 CSRF 令牌自举与会话探活接口。</li>
 *   <li>商家端（{@code /api/merchant/orders/...}）：通过 {@link MerchantIdentity#require} 强制提取商家租户 {@code shopId}，严格隔离跨店订单读写与发货/取消审批操作。</li>
 *   <li>敏感入参记录类（{@link Registration}、{@link CancelRequest}）均脱敏重写 {@code toString()}，防止密码或业务原因写入异常日志。</li>
 * </ul>
 */
@RestController
public class OrderController {
    private final CustomerAccounts accounts;
    private final CustomerAddressBook addresses;
    private final OrderService orders;

    public OrderController(CustomerAccounts accounts, OrderService orders, CustomerAddressBook addresses) {
        this.accounts = accounts;
        this.orders = orders;
        this.addresses = addresses;
    }

    /** 下发当前会话绑定的 CSRF 令牌元数据，供单页应用在未登录状态下安全发起注册或登录请求。 */
    @GetMapping("/api/customer/csrf")
    public ResponseEntity<Token> csrf(CsrfToken csrf) {
        return noStore(new Token(csrf.getHeaderName(), csrf.getParameterName(), csrf.getToken()));
    }

    /** 顾客自助注册新账号。 */
    @PostMapping("/api/customer/register")
    public ResponseEntity<Void> register(@RequestBody Registration form) {
        accounts.register(form.username(), form.nickname(), form.password());
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore()).build();
    }

    /** 获取当前已认证顾客的昵称与最新 CSRF 令牌。 */
    @GetMapping("/api/customer/session")
    public ResponseEntity<CustomerSession> customerSession(Principal principal, CsrfToken csrf) {
        String email = accounts.email(principal.getName());
        return noStore(new CustomerSession(accounts.nickname(principal.getName()), email, maskEmail(email),
                csrf.getHeaderName(), csrf.getParameterName(), csrf.getToken()));
    }

    @GetMapping("/api/customer/addresses")
    public ResponseEntity<List<CustomerAddressBook.Entry>> addressBook(Principal principal) {
        return noStore(addresses.list(principal.getName()));
    }

    @PostMapping("/api/customer/addresses")
    public ResponseEntity<CustomerAddressBook.Entry> createAddress(Principal principal, @RequestBody DeliveryAddress input) {
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore())
                .body(addresses.create(principal.getName(), input));
    }

    @PutMapping("/api/customer/addresses/{id}")
    public ResponseEntity<CustomerAddressBook.Entry> updateAddress(Principal principal, @PathVariable String id,
                                                                   @RequestBody DeliveryAddress input) {
        return noStore(addresses.update(principal.getName(), id, input));
    }

    @DeleteMapping("/api/customer/addresses/{id}")
    public ResponseEntity<Void> deleteAddress(Principal principal, @PathVariable String id) {
        addresses.delete(principal.getName(), id);
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    /** 查询当前顾客名下的全部订单列表。 */
    @GetMapping("/api/customer/orders")
    public ResponseEntity<List<OrderService.Order>> customerOrders(Principal principal) {
        return noStore(orders.customerOrders(principal.getName()));
    }

    /** 商品详情页立即购买（单品直接下单，通过 {@code requestId} 保证重放幂等并校验前端确认单价）。 */
    @PostMapping("/api/customer/orders")
    public ResponseEntity<OrderService.Order> place(Principal principal, @RequestBody OrderService.Place request) {
        return noStore(orders.place(principal.getName(), request));
    }

    @GetMapping("/api/customer/orders/{number}")
    public ResponseEntity<OrderService.Order> customerOrder(Principal principal, @PathVariable String number) {
        return noStore(orders.forCustomer(principal.getName(), number));
    }

    /** 顾客针对待发货（{@code pending}）订单提交取消申请，需等待商家审批后方才正式取消并回补库存。 */
    @PostMapping("/api/customer/orders/{number}/cancel")
    public ResponseEntity<OrderService.Order> cancel(Principal principal, @PathVariable String number,
                                                     @RequestBody(required = false) CancelRequest request) {
        return noStore(orders.requestCancellation(principal.getName(), number, request == null ? null : request.reason()));
    }

    /** 顾客确认收货（仅允许已发货 {@code shipped} 订单流转为已完成 {@code completed}）。 */
    @PostMapping("/api/customer/orders/{number}/receive")
    public ResponseEntity<OrderService.Order> receive(Principal principal, @PathVariable String number) {
        return noStore(orders.receive(principal.getName(), number));
    }

    @GetMapping("/api/merchant/orders")
    public ResponseEntity<List<OrderService.Order>> merchantOrders(HttpServletRequest request) {
        return noStore(orders.merchantOrders(MerchantIdentity.require(request).tenantId()));
    }

    @GetMapping("/api/merchant/orders/{number}")
    public ResponseEntity<OrderService.Order> merchantOrder(HttpServletRequest request, @PathVariable String number) {
        return noStore(orders.forMerchant(MerchantIdentity.require(request).tenantId(), number));
    }

    /** 商家录入物流单号执行发货（{@code pending -> shipped}；若存在待审批的顾客取消申请则阻断发货）。 */
    @PostMapping("/api/merchant/orders/{number}/ship")
    public ResponseEntity<OrderService.Order> ship(HttpServletRequest request, @PathVariable String number,
                                                  @RequestBody OrderService.Shipping shipping) {
        return noStore(orders.ship(MerchantIdentity.require(request).tenantId(), number, shipping));
    }

    /** 商家主动取消待发货订单（直接流转为 {@code cancelled} 并原子回补库存）。 */
    @PostMapping("/api/merchant/orders/{number}/cancel")
    public ResponseEntity<OrderService.Order> cancelForMerchant(HttpServletRequest request, @PathVariable String number,
                                                                @RequestBody(required = false) CancelRequest cancellation) {
        return noStore(orders.cancelForMerchant(MerchantIdentity.require(request).tenantId(), number,
                cancellation == null ? null : cancellation.reason()));
    }

    /** 商家审批顾客提交的取消订单申请（批准则取消订单并回补库存，驳回则保留 {@code pending} 待发货状态）。 */
    @PostMapping("/api/merchant/orders/{number}/cancel-request")
    public ResponseEntity<OrderService.Order> reviewCancellation(HttpServletRequest request, @PathVariable String number,
                                                                 @RequestBody OrderService.CancelReview decision) {
        return noStore(orders.reviewCancellation(MerchantIdentity.require(request).tenantId(), number, decision));
    }

    private static <T> ResponseEntity<T> noStore(T payload) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(payload);
    }

    private static String maskEmail(String email) {
        if (email == null) return null;
        int at = email.indexOf('@');
        return at < 1 ? "***" : email.substring(0, 1) + "***" + email.substring(at);
    }

    record Token(String csrfHeader, String csrfParameter, String csrfToken) {}
    record CancelRequest(String reason) {
        @Override public String toString() { return "CancelRequest[protected]"; }
    }
    record CustomerSession(String nickname, String email, String maskedEmail, String csrfHeader, String csrfParameter, String csrfToken) {}
    record Registration(String username, String nickname, String password) {
        @Override public String toString() { return "Registration[protected]"; }
    }
}
