package com.commerceai.order;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import static com.commerceai.order.MonitorAlerts.Finding;

@Service
class MonitorBusinessChecks {
    private static final int LOW_CARDS = 2;
    private static final String ORDER_TARGET = "digital/orders/";
    private static final String PAYMENTS_TARGET = "digital/settings";
    private static final String CARD_TARGET = "digital/cards";
    private final JdbcTemplate jdbc;
    private final FixedPaymentQr qr;
    private final DigitalShopSettings settings;
    private final MonitorAlerts alerts;
    private final FulfillmentExceptionQueue exceptions;

    MonitorBusinessChecks(JdbcTemplate jdbc, FixedPaymentQr qr, DigitalShopSettings settings, MonitorAlerts alerts, FulfillmentExceptionQueue exceptions) {
        this.jdbc = jdbc;
        this.qr = qr;
        this.settings = settings;
        this.alerts = alerts;
        this.exceptions = exceptions;
    }

    void check(String shop) {
        checkPayments(shop);
        checkCards(shop);
        checkOrders(shop);
    }

    private void checkPayments(String shop) {
        boolean fixed = qr.configured(shop);
        if (fixed && !qr.imageScanFresh()) return;
        var legacy = fixed ? null : settings.get(shop);
        List<Finding> findings = new ArrayList<>();
        if (fixed || (legacy.wechatQrUrl() == null && legacy.alipayQrUrl() == null)) {
            var variants = jdbc.query("""
                    SELECT p.id, v.id, p.name, v.name, v.price_cents
                    FROM product p JOIN product_variant v ON v.product_id = p.id
                    WHERE p.tenant_id = ? AND p.product_type = 'digital' AND p.published = TRUE AND p.stock > 0 AND v.stock > 0
                    ORDER BY p.name, v.position, v.id
                    """, (row, index) -> new PayableVariant(row.getString(1), row.getString(2),
                    row.getString(3) + " / " + row.getString(4), row.getLong(5)), shop);
            for (var variant : variants) {
                boolean covered = fixed && (hasCode(shop, variant, "alipay_qr") || hasCode(shop, variant, "wechat_qr"));
                if (!covered) findings.add(new Finding("qr_missing:" + variant.id(), "critical", "商品缺可用收款码",
                        variant.name() + " · ¥" + BigDecimal.valueOf(variant.cents(), 2) + " 暂无可用的收款方式", PAYMENTS_TARGET, 1));
            }
        }
        if (fixed) {
            for (var code : qr.list(shop)) {
                if (code.enabled() && !code.revoked() && code.checkedAt() != null && !code.imageOk()) {
                    findings.add(new Finding("qr_image:" + code.id(), "critical", "收款码图片检查异常",
                            code.label() + " · 图片校验未通过或缓存过期", PAYMENTS_TARGET, 1));
                }
            }
        }
        alerts.record(shop, "payment_qr", findings, Set.of(), true);
    }

    private boolean hasCode(String shop, PayableVariant variant, String channel) {
        return qr.pick(shop, channel, variant.product(), variant.id(), variant.cents(), null, false) != null;
    }

    private void checkCards(String shop) {
        var findings = jdbc.query("""
                SELECT p.name, v.name, v.id, v.delivery_mode, (
                    SELECT COUNT(*) FROM local_card_key k WHERE k.shop_id = p.tenant_id AND k.product_id = p.id
                      AND (k.variant_id = v.id OR k.variant_id IS NULL) AND k.status = 'available'
                ) AS remaining
                FROM product p JOIN product_variant v ON v.product_id = p.id
                WHERE p.tenant_id = ? AND p.product_type = 'digital' AND p.published = TRUE AND v.delivery_mode IN ('local_pool', 'local_then_upstream')
                HAVING remaining <= ? ORDER BY remaining, v.id
                """, (row, index) -> new Finding("card_low:" + row.getString(3), "warning", "本地卡密余量不足",
                row.getString(1) + " / " + row.getString(2) + " · 剩余 " + row.getInt(5) + " 条"
                        + ("local_then_upstream".equals(row.getString(4)) ? "，不足时可能改走上游采购" : ""),
                CARD_TARGET, 1), shop, LOW_CARDS);
        alerts.record(shop, "cards", findings, Set.of(), true);
    }

    private void checkOrders(String shop) {
        exceptions.scan(shop);
        var findings = jdbc.query("""
                SELECT o.number, CASE
                    WHEN o.status = 'paid_pending_confirm' AND c.order_number IS NULL AND o.buyer_marked_paid_at <= TIMESTAMPADD(MINUTE, -10, CURRENT_TIMESTAMP(6)) THEN 'payment'
                    WHEN o.status = 'refund_pending' AND c.order_number IS NULL
                      AND o.refund_started_at <= TIMESTAMPADD(MINUTE, -30, CURRENT_TIMESTAMP(6)) THEN 'refund'
                END AS backlog_kind
                FROM mall_order o LEFT JOIN fulfillment_exception_case c ON c.order_number = o.number
                WHERE o.shop_id = ? AND o.order_type = 'digital'
                    AND o.status IN ('paid_pending_confirm', 'refund_pending')
                HAVING backlog_kind IS NOT NULL ORDER BY o.created_at, o.number
                """, (row, index) -> {
            String number = row.getString(1);
            String kind = row.getString(2);
            String title = switch (kind) {
                case "payment" -> "待核款超过 10 分钟";
                default -> "退款处理超过 30 分钟";
            };
            return new Finding("order_backlog:" + kind + ":" + number, "warning", title, title + " · 订单 " + number,
                    ORDER_TARGET + number, 1);
        }, shop);
        alerts.record(shop, "orders", findings, Set.of(), false);
    }

    PendingOrders pendingOrders(String shop) {
        return jdbc.queryForObject("""
                SELECT COUNT(CASE WHEN o.status = 'paid_pending_confirm' THEN 1 END) AS payment,
                    COUNT(CASE WHEN o.status = 'reconcile_required' OR (
                        o.delivery_mode = 'upstream_api' AND o.status IN ('fulfilling', 'delivering')
                        AND EXISTS (SELECT 1 FROM fulfillment_exception_case c
                            WHERE c.order_number = o.number AND c.status IN ('open', 'claimed'))
                    ) THEN 1 END) AS reconcile,
                    COUNT(CASE WHEN o.status = 'delivering' AND o.delivery_mode = 'manual' AND o.delivery_kind = 'direct_recharge' THEN 1 END) AS recharge,
                    COUNT(CASE WHEN o.status = 'refund_pending' THEN 1 END) AS refund,
                    (SELECT COUNT(*) FROM payment_receipt r JOIN mall_order late ON late.number = r.order_number
                     WHERE late.shop_id = ? AND late.order_type = 'digital' AND r.outcome = 'late') AS late_payments,
                    (SELECT COUNT(*) FROM fulfillment_exception_case WHERE shop_id = ? AND status IN ('open', 'claimed')),
                    (SELECT COALESCE(MAX(TIMESTAMPDIFF(SECOND, first_detected_at, CURRENT_TIMESTAMP(6))), 0)
                     FROM fulfillment_exception_case WHERE shop_id = ? AND status = 'open'),
                    (SELECT COUNT(*) FROM monitor_notification WHERE shop_id = ? AND event_key LIKE 'fulfillment:%' AND status = 'failed')
                FROM mall_order o WHERE o.shop_id = ? AND o.order_type = 'digital'
                  AND o.status IN ('paid_pending_confirm', 'reconcile_required', 'fulfilling', 'delivering', 'refund_pending')
                """, (row, index) -> new PendingOrders(row.getInt(1), row.getInt(2), row.getInt(3), row.getInt(4), row.getInt(5), row.getInt(6), row.getLong(7), row.getInt(8)), shop, shop, shop, shop, shop);
    }

    record PendingOrders(int paidPendingConfirm, int reconcileRequired, int manualRecharge, int refundPending, int latePendingRefund,
                         int fulfillmentExceptions, long oldestUnclaimedSeconds, int exceptionNotificationsFailed) {}
    private record PayableVariant(String product, String id, String name, long cents) {}
}
