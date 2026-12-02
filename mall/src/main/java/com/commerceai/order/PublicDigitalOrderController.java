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
import org.springframework.web.bind.annotation.RestController;

@RestController
class PublicDigitalOrderController {
    private static final String TOKEN = "X-Guest-Query-Token";
    private final DigitalOrders orders;
    private final DigitalShopSettings settings;
    private final PlatformService platform;

    PublicDigitalOrderController(DigitalOrders orders, DigitalShopSettings settings, PlatformService platform) {
        this.orders = orders;
        this.settings = settings;
        this.platform = platform;
    }

    @GetMapping("/api/public/shops/{shopId}/payment-info")
    ResponseEntity<DigitalShopSettings.PublicInfo> payment(@PathVariable String shopId) {
        return noStore(settings.get(platform.requirePublicShop(shopId).id()).publicInfo());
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

    static <T> ResponseEntity<T> noStore(T value) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value);
    }
}
