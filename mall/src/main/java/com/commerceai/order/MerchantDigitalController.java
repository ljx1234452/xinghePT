package com.commerceai.order;

import com.commerceai.security.MerchantIdentity;
import com.commerceai.upstream.AiviphaoClient;
import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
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
    private final FixedPaymentQr qr;
    private final PaymentReceipts receipts;
    private final PaymentReceiptOcrService receiptOcr;
    private final UpstreamScheduler scheduler;

    MerchantDigitalController(DigitalOrders orders, DigitalFulfillment fulfillment, DigitalShopSettings settings,
                              MerchantNotifyService notify, AiviphaoClient upstream, LocalCardInventory cards,
                              FixedPaymentQr qr, PaymentReceipts receipts, UpstreamScheduler scheduler, PaymentReceiptOcrService receiptOcr) {
        this.orders = orders;
        this.fulfillment = fulfillment;
        this.settings = settings;
        this.notify = notify;
        this.upstream = upstream;
        this.cards = cards;
        this.qr = qr;
        this.receipts = receipts;
        this.receiptOcr = receiptOcr;
        this.scheduler = scheduler;
    }

    @GetMapping("/api/merchant/payment-qrs")
    ResponseEntity<List<FixedPaymentQr.Summary>> paymentCodes(HttpServletRequest request) {
        return noStore(qr.list(shop(request)));
    }

    @PostMapping("/api/merchant/payment-qrs")
    ResponseEntity<Map<String, String>> createPaymentCode(HttpServletRequest request, @RequestBody FixedPaymentQr.Create input) {
        var identity = MerchantIdentity.require(request);
        return noStore(Map.of("id", qr.create(identity.tenantId(), identity.username(), input)));
    }

    @GetMapping("/api/merchant/payment-qrs/{id}/image")
    ResponseEntity<Map<String, String>> paymentCodeImage(HttpServletRequest request, @PathVariable String id) {
        return noStore(Map.of("url", qr.image(shop(request), id).url()));
    }

    @PostMapping("/api/merchant/payment-qrs/{id}/verify")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void verifyPaymentCode(HttpServletRequest request, @PathVariable String id) {
        var identity = MerchantIdentity.require(request);
        qr.verify(identity.tenantId(), id, identity.username());
    }

    @PostMapping("/api/merchant/payment-qrs/{id}/deactivate")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void deactivatePaymentCode(HttpServletRequest request, @PathVariable String id, @RequestParam boolean revoke) {
        var identity = MerchantIdentity.require(request);
        qr.deactivate(identity.tenantId(), id, revoke, identity.username());
    }

    @GetMapping("/api/merchant/digital-orders/{number}/payment-review")
    ResponseEntity<PaymentReceipts.Review> paymentReview(HttpServletRequest request, @PathVariable String number) {
        return noStore(receipts.review(shop(request), number));
    }

    @PostMapping("/api/merchant/digital-orders/{number}/parse-receipt-image")
    ResponseEntity<ParsedReceipt> parseReceipt(HttpServletRequest request, @PathVariable String number,
            @RequestBody ParseReceipt input) {
        var order = receipts.findOrder(shop(request), number);
        var proof = ReceiptProof.read(input.imageUrl());
        if (receipts.proofExists(order.shop(), proof.hash())) {
            return noStore(new ParsedReceipt(List.of(), true, "这张收款截图已登记，请换用单笔账单截图"));
        }
        var result = receiptOcr.parse(proof);
        var entries = result.entries().stream().map(entry -> {
            List<String> warnings = new ArrayList<>();
            if (entry.receivedAt() == null) warnings.add("截图缺少完整到账日期或秒数，请按账单填写");
            if (entry.receivedCents() == null) warnings.add("实收金额不清楚，请按账单填写");
            else if (entry.receivedCents() != order.totalCents()) warnings.add("截图金额与本单应收不同，请核对");
            if (entry.channel() == null) warnings.add("未读到收款渠道，请核对");
            else if (!entry.channel().equals(order.channel())) warnings.add("截图渠道与本单不同，请核对");
            return new ReceiptCandidate(entry.channel(), entry.receivedAt(), entry.receivedCents(), entry.payerLabel(), warnings);
        }).toList();
        return noStore(new ParsedReceipt(entries, false, result.message()));
    }

    @GetMapping("/api/merchant/digital-orders/{number}/receipts/{receiptKey}/proof")
    ResponseEntity<Map<String, String>> receiptProof(HttpServletRequest request, @PathVariable String number,
                                                       @PathVariable String receiptKey) {
        return noStore(Map.of("imageUrl", receipts.proofImage(shop(request), number, receiptKey)));
    }

    record ParseReceipt(String imageUrl) {
        @Override public String toString() { return "ParseReceipt"; }
    }
    record ReceiptCandidate(String channel, java.time.LocalDateTime receivedAt, Long receivedCents,
                            String payerLabel, List<String> warnings) {}
    record ParsedReceipt(List<ReceiptCandidate> candidates, boolean duplicateProof, String message) {}

    @PostMapping("/api/merchant/digital-orders/{number}/late-payment")
    ResponseEntity<PaymentReceipts.Review> latePayment(HttpServletRequest request, @PathVariable String number,
                                                       @RequestBody PaymentReceipts.Evidence input) {
        var identity = MerchantIdentity.require(request);
        return noStore(receipts.recordLate(identity.tenantId(), number, input, identity.username()));
    }

    @PostMapping("/api/merchant/digital-orders/{number}/late-refund")
    ResponseEntity<PaymentReceipts.Review> lateRefund(HttpServletRequest request, @PathVariable String number,
                                                      @RequestBody PaymentReceipts.Refund input) {
        var identity = MerchantIdentity.require(request);
        return noStore(receipts.recordRefund(identity.tenantId(), number, input, identity.username()));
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

    @PostMapping("/api/merchant/upstream/inventory")
    ResponseEntity<UpstreamInventory> upstreamInventory(HttpServletRequest request,
                                                        @RequestBody UpstreamInventoryRequest input) {
        if (input == null || input.code() == null || input.code().isBlank() || input.code().length() > 64) {
            throw DigitalShopSettings.bad("商品对接码无效");
        }
        var data = upstreamResult(shop(request), () -> upstream.inventory(input.code().strip(),
                input.race() == null ? "" : input.race().strip(),
                input.sku() == null ? Map.of() : input.sku()));
        int count = data.path("count").asInt(-1);
        int deliveryWay = data.path("delivery_way").asInt(-1);
        String price = data.path("price").asString("");
        return noStore(new UpstreamInventory(count, deliveryWay, price.isBlank() ? null : price));
    }

    @PostMapping("/api/merchant/upstream/sync-stock")
    ResponseEntity<UpstreamScheduler.SyncResult> syncUpstreamStock(HttpServletRequest request) {
        String shop = shop(request);
        if (!upstream.availableFor(shop)) throw DigitalOrders.conflict("本店尚未启用上游接口");
        return noStore(scheduler.syncStockForShop(shop));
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
        var identity = MerchantIdentity.require(request);
        return noStore(fulfillment.confirm(identity.tenantId(), number, input, identity.username()));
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

    @PostMapping("/api/merchant/digital-orders/{number}/start-refund")
    ResponseEntity<DigitalOrders.MerchantView> startRefund(HttpServletRequest request, @PathVariable String number,
                                                            @RequestBody DigitalOrders.BeginRefund input) {
        return noStore(orders.beginRefund(shop(request), number, input));
    }

    @PostMapping("/api/merchant/digital-orders/{number}/resume-after-refund")
    ResponseEntity<DigitalOrders.MerchantView> resumeAfterRefund(HttpServletRequest request, @PathVariable String number,
                                                                  @RequestBody DigitalOrders.ResumeRefund input) {
        return noStore(orders.resumeAfterRefund(shop(request), number, input));
    }

    @PostMapping("/api/merchant/digital-orders/{number}/refund-and-cancel")
    ResponseEntity<DigitalOrders.MerchantView> refundAndCancel(HttpServletRequest request, @PathVariable String number,
                                                                @RequestBody DigitalOrders.CloseRefund input) {
        var merchant = MerchantIdentity.require(request);
        return noStore(orders.closeRefund(merchant.tenantId(), number, input, merchant.username()));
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
    record UpstreamInventoryRequest(String code, String race, Map<String, String> sku) {}
    record UpstreamInventory(int count, int deliveryWay, String price) {}
}
