package com.commerceai.order;

import com.commerceai.security.MerchantIdentity;
import com.commerceai.upstream.AiviphaoClient;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import static com.commerceai.order.PublicDigitalOrderController.noStore;

@RestController
class MerchantDigitalController {
    private final DigitalOrders orders;
    private final DigitalFulfillment fulfillment;
    private final DigitalShopSettings settings;
    private final MerchantNotifyService notify;
    private final AiviphaoClient upstream;
    private final LocalCardInventory cards;

    MerchantDigitalController(DigitalOrders orders, DigitalFulfillment fulfillment, DigitalShopSettings settings,
                              MerchantNotifyService notify, AiviphaoClient upstream, LocalCardInventory cards) {
        this.orders = orders;
        this.fulfillment = fulfillment;
        this.settings = settings;
        this.notify = notify;
        this.upstream = upstream;
        this.cards = cards;
    }

    @GetMapping("/api/merchant/payment-settings")
    ResponseEntity<DigitalShopSettings.Settings> settings(HttpServletRequest request) {
        return noStore(settings.get(shop(request)));
    }

    @PutMapping("/api/merchant/payment-settings")
    ResponseEntity<DigitalShopSettings.Settings> saveSettings(HttpServletRequest request,
                                                               @RequestBody DigitalShopSettings.Settings input) {
        return noStore(settings.update(shop(request), input));
    }

    @PostMapping("/api/merchant/payment-settings/test-notify")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void testNotify(HttpServletRequest request) {
        String shop = shop(request);
        if (settings.get(shop).notifyWebhookUrl() == null) throw DigitalShopSettings.bad("请先保存通知地址");
        if (!notify.send(shop, "星河商城测试通知", "待核款通知服务测试成功。"))
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "通知服务未确认收到测试消息");
    }

    @GetMapping("/api/merchant/upstream/status")
    ResponseEntity<UpstreamStatus> upstreamStatus(HttpServletRequest request) {
        if (!upstream.availableFor(shop(request))) return noStore(new UpstreamStatus(false, false, null, null, null));
        try {
            var status = upstream.connect();
            return noStore(new UpstreamStatus(true, true, status.shopName(), status.balanceCents(), null));
        } catch (AiviphaoClient.Failure failure) {
            return noStore(new UpstreamStatus(true, false, null, null, failure.getMessage()));
        }
    }

    @GetMapping("/api/merchant/upstream/items")
    ResponseEntity<JsonNode> upstreamItems(HttpServletRequest request) {
        return noStore(upstreamResult(shop(request), upstream::listItems));
    }

    @GetMapping("/api/merchant/upstream/items/{code}")
    ResponseEntity<JsonNode> upstreamItem(HttpServletRequest request, @PathVariable String code) {
        if (code.isBlank() || code.length() > 64) throw DigitalShopSettings.bad("商品对接码无效");
        return noStore(upstreamResult(shop(request), () -> upstream.getItem(code)));
    }

    private JsonNode upstreamResult(String shop, java.util.function.Supplier<JsonNode> call) {
        if (!upstream.availableFor(shop)) throw DigitalOrders.conflict("本店尚未启用上游接口");
        try {
            return call.get();
        } catch (AiviphaoClient.Failure error) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, error.getMessage());
        }
    }

    @GetMapping("/api/merchant/digital-orders")
    ResponseEntity<List<DigitalOrders.MerchantView>> orders(HttpServletRequest request) {
        return noStore(orders.merchantOrders(shop(request)));
    }

    @GetMapping("/api/merchant/digital-orders/{number}")
    ResponseEntity<DigitalOrders.MerchantView> order(HttpServletRequest request, @PathVariable String number) {
        return noStore(orders.merchantOrder(shop(request), number));
    }

    @PostMapping("/api/merchant/orders/{number}/confirm-and-deliver")
    ResponseEntity<DigitalOrders.MerchantView> confirm(HttpServletRequest request, @PathVariable String number,
                                                       @RequestBody DigitalFulfillment.Confirm input) {
        return noStore(fulfillment.confirm(shop(request), number, input));
    }

    @PostMapping("/api/merchant/orders/{number}/reconcile-upstream")
    ResponseEntity<DigitalOrders.MerchantView> reconcile(HttpServletRequest request, @PathVariable String number) {
        return noStore(fulfillment.reconcile(shop(request), number, true));
    }

    @PostMapping("/api/merchant/orders/{number}/resolve-upstream")
    ResponseEntity<DigitalOrders.MerchantView> resolve(HttpServletRequest request, @PathVariable String number,
                                                       @RequestBody DigitalFulfillment.Resolve input) {
        var merchant = MerchantIdentity.require(request);
        return noStore(fulfillment.resolve(merchant.tenantId(), number, merchant.username(), input));
    }

    @PostMapping("/api/merchant/orders/{number}/complete-recharge")
    ResponseEntity<DigitalOrders.MerchantView> complete(HttpServletRequest request, @PathVariable String number,
                                                        @RequestBody DigitalFulfillment.Complete input) {
        var merchant = MerchantIdentity.require(request);
        return noStore(fulfillment.completeRecharge(merchant.tenantId(), number, merchant.username(), input));
    }

    @PostMapping("/api/merchant/digital-orders/{number}/cancel")
    ResponseEntity<DigitalOrders.MerchantView> cancel(HttpServletRequest request, @PathVariable String number) {
        return noStore(orders.cancel(shop(request), number));
    }

    @GetMapping("/api/merchant/card-keys")
    ResponseEntity<List<LocalCardInventory.Entry>> cards(HttpServletRequest request, @RequestParam(required = false) String productId) {
        return noStore(cards.list(shop(request), productId));
    }

    @PostMapping("/api/merchant/card-keys/batch")
    ResponseEntity<Map<String, Integer>> addCards(HttpServletRequest request, @RequestBody LocalCardInventory.Import input) {
        return noStore(Map.of("imported", cards.add(shop(request), input)));
    }

    @DeleteMapping("/api/merchant/card-keys/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void deleteCard(HttpServletRequest request, @PathVariable String id) {
        cards.delete(shop(request), id);
    }

    private static String shop(HttpServletRequest request) { return MerchantIdentity.require(request).tenantId(); }

    record UpstreamStatus(boolean enabled, boolean connected, String shopName, Long balanceCents, String error) {}
}
