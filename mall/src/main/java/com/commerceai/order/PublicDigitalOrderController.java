package com.commerceai.order;

import com.commerceai.platform.PlatformService;
import java.security.Principal;
import java.util.List;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
class PublicDigitalOrderController {
    private static final String TOKEN = "X-Guest-Query-Token";
    private final DigitalOrders orders;
    private final PlatformService platform;

    PublicDigitalOrderController(DigitalOrders orders, PlatformService platform) {
        this.orders = orders;
        this.platform = platform;
    }

    @GetMapping("/api/public/shops/{shopId}/payment-info")
    ResponseEntity<DigitalShopSettings.PublicInfo> payment(@PathVariable String shopId,
                                                             @RequestParam(required = false) String productId,
                                                             @RequestParam(required = false) String variantId) {
        return noStore(orders.paymentAvailability(platform.requirePublicShop(shopId).id(), productId, variantId));
    }

    @PostMapping("/api/public/orders")
    ResponseEntity<DigitalOrders.BuyerView> place(@RequestBody DigitalOrders.Place request) {
        return noStore(orders.place(null, request));
    }

    @GetMapping("/api/public/orders/{number}")
    ResponseEntity<DigitalOrders.BuyerView> guestOrder(@PathVariable String number,
                                                       @RequestHeader(name = TOKEN, required = false) String token) {
        return noStore(orders.buyer(number, null, token));
    }

    @PostMapping("/api/public/orders/{number}/mark-paid")
    ResponseEntity<DigitalOrders.BuyerView> guestPaid(@PathVariable String number,
                                                      @RequestHeader(name = TOKEN, required = false) String token) {
        return noStore(orders.markPaid(number, null, token));
    }

    @PostMapping("/api/customer/digital-orders")
    ResponseEntity<DigitalOrders.BuyerView> customerPlace(Principal customer, @RequestBody DigitalOrders.Place request) {
        return noStore(orders.place(customer.getName(), request));
    }

    @GetMapping("/api/customer/digital-orders")
    ResponseEntity<List<DigitalOrders.BuyerView>> customerOrders(Principal customer) {
        return noStore(orders.customerOrders(customer.getName()));
    }

    @GetMapping("/api/customer/digital-orders/{number}")
    ResponseEntity<DigitalOrders.BuyerView> customerOrder(Principal customer, @PathVariable String number) {
        return noStore(orders.buyer(number, customer.getName(), null));
    }

    @PostMapping("/api/customer/orders/{number}/mark-paid")
    ResponseEntity<DigitalOrders.BuyerView> customerPaid(Principal customer, @PathVariable String number) {
        return noStore(orders.markPaid(number, customer.getName(), null));
    }

    @PostMapping("/api/public/orders/{number}/switch-payment-qr")
    ResponseEntity<DigitalOrders.BuyerView> guestSwitch(@PathVariable String number,
            @RequestHeader(name = TOKEN, required = false) String token, @RequestBody DigitalOrders.SwitchPayment input) {
        return noStore(orders.switchQr(number, null, token, input));
    }

    @PostMapping("/api/customer/digital-orders/{number}/switch-payment-qr")
    ResponseEntity<DigitalOrders.BuyerView> customerSwitch(Principal customer, @PathVariable String number,
                                                         @RequestBody DigitalOrders.SwitchPayment input) {
        return noStore(orders.switchQr(number, customer.getName(), null, input));
    }

    @PostMapping("/api/public/orders/{number}/payment-issue")
    ResponseEntity<Void> guestIssue(@PathVariable String number, @RequestHeader(name = TOKEN, required = false) String token,
                                    @RequestBody DigitalOrders.PaymentIssue input) {
        orders.reportQr(number, null, token, input);
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @PostMapping("/api/customer/digital-orders/{number}/payment-issue")
    ResponseEntity<Void> customerIssue(Principal customer, @PathVariable String number, @RequestBody DigitalOrders.PaymentIssue input) {
        orders.reportQr(number, customer.getName(), null, input);
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    static <T> ResponseEntity<T> noStore(T value) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value);
    }
}
