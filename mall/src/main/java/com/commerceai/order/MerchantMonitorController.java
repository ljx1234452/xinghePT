package com.commerceai.order;

import com.commerceai.security.MerchantIdentity;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import static com.commerceai.order.PublicDigitalOrderController.noStore;

@RestController
@RequestMapping("/api/merchant/monitor")
class MerchantMonitorController {
    private final ShopMonitor monitor;
    private final MonitorNotifications notifications;

    MerchantMonitorController(ShopMonitor monitor, MonitorNotifications notifications) {
        this.monitor = monitor;
        this.notifications = notifications;
    }

    @GetMapping("/overview")
    ResponseEntity<ShopMonitor.Overview> overview(HttpServletRequest request) {
        return noStore(monitor.overview(MerchantIdentity.require(request).tenantId()));
    }

    @PostMapping("/check-now")
    ResponseEntity<ShopMonitor.Overview> checkNow(HttpServletRequest request) {
        String shop = MerchantIdentity.require(request).tenantId();
        monitor.checkNow(shop);
        return ResponseEntity.status(HttpStatus.ACCEPTED).cacheControl(CacheControl.noStore()).body(monitor.overview(shop));
    }

    @PostMapping("/notifications/{id}/retry")
    ResponseEntity<ShopMonitor.Overview> retry(HttpServletRequest request, @PathVariable long id) {
        String shop = MerchantIdentity.require(request).tenantId();
        if (!notifications.retry(shop, id)) throw DigitalOrders.notFound();
        return noStore(monitor.overview(shop));
    }
}
