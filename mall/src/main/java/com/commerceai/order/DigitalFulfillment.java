package com.commerceai.order;

import com.commerceai.upstream.AiviphaoClient;
import java.time.Instant;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import static com.commerceai.order.DigitalOrders.conflict;
import static com.commerceai.order.DigitalOrders.merchantView;
import static com.commerceai.order.DigitalShopSettings.bad;

@Service
class DigitalFulfillment {
    private static final Set<String> ACTIVE = Set.of("fulfilling", "reconcile_required", "delivering");
    private static final Set<String> MODES = Set.of("local_then_upstream", "upstream_api", "local_pool", "manual");
    private final DigitalOrderStore store;
    private final JdbcTemplate jdbc;
    private final AiviphaoClient upstream;
    private final TransactionTemplate tx;
    private final PaymentReceipts paymentReceipts;
    private final FulfillmentExceptionQueue exceptions;

    DigitalFulfillment(DigitalOrderStore store, JdbcTemplate jdbc, AiviphaoClient upstream, PlatformTransactionManager transactions,
                       PaymentReceipts paymentReceipts, FulfillmentExceptionQueue exceptions) {
        this.store = store;
        this.jdbc = jdbc;
        this.upstream = upstream;
        this.paymentReceipts = paymentReceipts;
        this.exceptions = exceptions;
        this.tx = new TransactionTemplate(transactions);
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    DigitalOrders.MerchantView confirm(String shop, String number, Confirm command, String operator) {
        DigitalOrderStore.Row claimed = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                claimed = tx.execute(status -> claim(shop, number, command, operator));
                break;
            } catch (DuplicateKeyException error) {
                if (attempt == 2) throw conflict("未能分配上游采购请求号，请重试");
            } catch (PessimisticLockingFailureException error) {
                if (attempt == 2) throw conflict("库存并发繁忙，请重试");
            }
        }
        if (!"fulfilling".equals(claimed.status())) return merchantView(claimed, true);
        String request = claimed.requestNo();
        try {
            var snapshot = claimed.snapshot();
            var outcome = upstream.trade(new AiviphaoClient.TradeRequest(request, snapshot.upstreamCode(), claimed.quantity(),
                    claimed.phone(), snapshot.upstreamRace(), snapshot.sku(), claimed.inputs()));
            tx.executeWithoutResult(ignored -> {
                var current = store.lock(shop, number);
                if (!sameActive(current, request) || "delivering".equals(current.status())) return;
                jdbc.update("""
                        UPDATE mall_order SET status = 'delivering', upstream_trade_no = ?, upstream_cost_cents = ?,
                            stock_reserve_state = IF(stock_reserve_source = 'upstream', 'consumed_upstream', stock_reserve_state),
                            upstream_status = 'accepted', upstream_error = NULL, upstream_next_check_at = CURRENT_TIMESTAMP(6)
                        WHERE number = ?
                        """, outcome.tradeNo(), outcome.costCents(), number);
            });
            reconcile(shop, number, false);
        } catch (AiviphaoClient.Failure error) {
            tx.executeWithoutResult(ignored -> {
                var current = store.lock(shop, number);
                if (sameActive(current, request) && !"delivering".equals(current.status())) {
                    if (error.rejected()) fail(current, "rejected", error.getMessage());
                    else defer(current, error.getMessage());
                }
            });
        } catch (RuntimeException error) {
            tx.executeWithoutResult(ignored -> {
                var current = store.lock(shop, number);
                if (sameActive(current, request) && current.tradeNo() == null
                        && ("fulfilling".equals(current.status()) || "reconcile_required".equals(current.status()))) {
                    defer(current, "采购请求结果未知，需核对原采购记录");
                }
            });
        }
        return merchantView(store.orders("AND o.shop_id = ? AND o.number = ?", shop, number).getFirst(), true);
    }

    private DigitalOrderStore.Row claim(String shop, String number, Confirm command, String operator) {
        var order = store.lock(shop, number);
        String mode = command.mode() == null || command.mode().isBlank() ? order.mode() : command.mode();
        boolean fallback = "fulfill_failed".equals(order.status());
        if (!"paid_pending_confirm".equals(order.status()) && !fallback) {
            throw conflict("订单当前状态无法再次发货");
        }
        if (!MODES.contains(mode)) throw bad("请选择发货方式");
        boolean localFirst = "local_then_upstream".equals(mode);
        boolean upstreamMode = localFirst || "upstream_api".equals(mode);
        if (upstreamMode && (fallback || order.requestNo() != null)) {
            throw conflict("请处理原采购记录或选择本地、手动履约");
        }
        if (localFirst && "direct_recharge".equals(order.kind())) {
            throw bad("直充订单请选择上游或手动履约");
        }
        if (!fallback) paymentReceipts.confirm(order, command.payment(), operator);
        String note = DigitalShopSettings.text(command.manualNote(), 4000, "交付说明");
        if (localFirst) {
            String secret = takeCards(order);
            if (secret != null) {
                deliver(order, "local_pool", secret, note, null, null);
                return store.lock(shop, number);
            }
        }
        if (upstreamMode) {
            boolean bound = order.snapshot().upstreamCode() != null && !order.snapshot().upstreamCode().isBlank();
            boolean enabled = upstream.availableFor(shop);
            if (localFirst && (!bound || !enabled)) {
                throw conflict("本地卡密库存不足，且没有可用的上游渠道，请先导入卡密或改选手动发货");
            }
            if (!enabled) throw conflict("本店尚未启用上游采购");
            if (!bound) throw conflict("这个规格下单时没有绑定上游商品");
            String request = String.format(Locale.ROOT, "%018d", ThreadLocalRandom.current().nextLong(1_000_000_000_000_000_000L));
            jdbc.update("""
                    UPDATE mall_order SET status = 'fulfilling', delivery_mode = 'upstream_api',
                        confirmed_paid_at = COALESCE(confirmed_paid_at, CURRENT_TIMESTAMP(6)),
                        upstream_app_id = ?, upstream_request_no = ?, upstream_attempt_started_at = CURRENT_TIMESTAMP(6),
                        upstream_next_check_at = TIMESTAMPADD(SECOND, ?, CURRENT_TIMESTAMP(6)), upstream_status = 'submitting'
                    WHERE number = ?
                    """, upstream.account(), request, upstream.timeoutSeconds() + 15, number);
        } else if ("direct_recharge".equals(order.kind())) {
            if (!"manual".equals(mode)) throw bad("直充订单请选择上游或手动履约");
            jdbc.update("""
                    UPDATE mall_order SET status = 'delivering', delivery_mode = 'manual', delivery_note = ?,
                        confirmed_paid_at = COALESCE(confirmed_paid_at, CURRENT_TIMESTAMP(6)), upstream_next_check_at = NULL,
                        manual_delivery_started_at = CURRENT_TIMESTAMP(6)
                    WHERE number = ?
                    """, note, number);
        } else {
            String secret = "local_pool".equals(mode) ? takeCards(order)
                    : DigitalShopSettings.text(command.manualSecret(), 12000, "卡密");
            if (secret == null) throw conflict("卡密库存不足，请导入卡密或选择其他发货方式");
            if (secret.isBlank()) throw bad("请填写交付卡密");
            deliver(order, mode, secret, note, null, null);
        }
        return store.lock(shop, number);
    }

    private String takeCards(DigitalOrderStore.Row order) {
        if (!store.lockProduct(order.shop(), order.product())) return null;
        var keys = jdbc.query("""
                SELECT id, secret_text FROM local_card_key
                WHERE shop_id = ? AND product_id = ? AND (variant_id = ? OR variant_id IS NULL)
                  AND (status = 'available' OR (status = 'reserved' AND order_number = ?))
                ORDER BY (status = 'reserved') DESC, variant_id IS NULL, created_at, id LIMIT ? FOR UPDATE
                """, (row, index) -> new Card(row.getString(1), row.getString(2)),
                order.shop(), order.product(), order.variant(), order.number(), order.quantity());
        if (keys.size() != order.quantity()) return null;
        for (var key : keys) {
            jdbc.update("""
                    UPDATE local_card_key SET status = 'sold', order_number = ?, sold_at = CURRENT_TIMESTAMP(6), reserved_at = NULL
                    WHERE id = ? AND (status = 'available' OR (status = 'reserved' AND order_number = ?))
                    """, order.number(), key.id(), order.number());
        }
        return String.join("\n", keys.stream().map(Card::secret).toList());
    }

    DigitalOrders.MerchantView reconcile(String shop, String number, boolean manual) {
        var order = tx.execute(ignored -> {
            var current = store.lock(shop, number);
            if (!"upstream_api".equals(current.mode()) || current.requestNo() == null || !ACTIVE.contains(current.status())) {
                if (manual) throw conflict("该订单当前无待核对的上游采购");
                return current;
            }
            if ("fulfilling".equals(current.status()) && current.nextCheckAt() != null && current.nextCheckAt().isAfter(Instant.now())) {
                if (manual) throw conflict("采购请求仍在处理，请稍后核对");
                return current;
            }
            if (!manual && current.nextCheckAt() != null && current.nextCheckAt().isAfter(Instant.now())) return current;
            // Claim the next scheduler slot while the HTTP call is outside the transaction.
            jdbc.update("""
                    UPDATE mall_order SET upstream_next_check_at = TIMESTAMPADD(SECOND, ?, CURRENT_TIMESTAMP(6))
                    WHERE number = ?
                    """, upstream.timeoutSeconds() + 15, number);
            return current;
        });
        if (order == null || !sameActive(order, order.requestNo())
                || (!manual && order.nextCheckAt() != null && order.nextCheckAt().isAfter(Instant.now()))) {
            return order == null ? null : merchantView(order, true);
        }
        if (!upstream.availableFor(shop) || !upstream.account().equals(order.upstreamAccount())) {
            tx.executeWithoutResult(ignored -> updateDeferred(order, "原采购账号当前不可用"));
        } else {
            try {
                var state = lookup(order);
                tx.executeWithoutResult(ignored -> applyLookup(order, state));
            } catch (AiviphaoClient.Failure error) {
                tx.executeWithoutResult(ignored -> updateDeferred(order, error.getMessage()));
            }
        }
        return merchantView(store.orders("AND o.shop_id = ? AND o.number = ?", shop, number).getFirst(), true);
    }

    private AiviphaoClient.Lookup lookup(DigitalOrderStore.Row order) {
        var state = upstream.queryByRequest(order.requestNo());
        String tradeNo = state.tradeNo() == null ? order.tradeNo() : state.tradeNo();
        if (state.found() && state.delivered() && "card_secret".equals(order.kind()) && state.secret() == null
                && tradeNo != null && tradeNo.length() <= 64) {
            var supplement = upstream.queryByTradeNo(tradeNo);
            if (supplement.status() == 1) {
                return new AiviphaoClient.Lookup(true, tradeNo, state.status(), state.deliveryStatus(),
                        supplement.secret(), supplement.note(), state.costCents());
            }
        }
        return state;
    }

    private void updateDeferred(DigitalOrderStore.Row original, String reason) {
        var current = store.lock(original.shop(), original.number());
        if (sameActive(current, original.requestNo())) defer(current, reason);
    }

    private void applyLookup(DigitalOrderStore.Row original, AiviphaoClient.Lookup state) {
        var order = store.lock(original.shop(), original.number());
        if (!sameActive(order, original.requestNo())) return;
        if (!state.found()) {
            defer(order, "上游暂未查到该请求，采购结果仍待确认");
            return;
        }
        if (state.refunded()) {
            fail(order, "refunded", "上游已记录退款");
            return;
        }
        if (state.status() != 1) {
            defer(order, "上游付款结果仍待确认");
            return;
        }
        if (state.tradeNo() != null && (state.tradeNo().length() > 64
                || order.tradeNo() != null && !order.tradeNo().equals(state.tradeNo()))) {
            defer(order, "上游核对返回的订单号无效");
            return;
        }
        jdbc.update("""
                UPDATE mall_order SET status = 'delivering', upstream_trade_no = COALESCE(?, upstream_trade_no),
                    stock_reserve_state = IF(stock_reserve_source = 'upstream' AND ? = 1, 'consumed_upstream', stock_reserve_state),
                    upstream_cost_cents = COALESCE(?, upstream_cost_cents), upstream_status = ?, upstream_error = NULL,
                    upstream_next_check_at = TIMESTAMPADD(SECOND, ?, CURRENT_TIMESTAMP(6))
                WHERE number = ?
                """, state.tradeNo(), state.status(), state.costCents(), state.delivered() ? "delivered" : "waiting",
                state.delivered() && "direct_recharge".equals(order.kind()) ? 600 : 60, order.number());
        if (state.delivered() && "card_secret".equals(order.kind()) && state.secret() != null && !state.secret().isBlank()) {
            deliver(order, "upstream_api", state.secret(), state.note(), null, null);
        }
    }

    DigitalOrders.MerchantView resolve(String shop, String number, String operator, Resolve command) {
        return tx.execute(ignored -> {
            var order = store.lock(shop, number);
            if (!sameActive(order, order.requestNo()) || "fulfilling".equals(order.status())) throw conflict("该订单当前无法记录核对结论");
            if (!"not_charged".equals(command.outcome()) && !"refunded".equals(command.outcome())) throw bad("请选择已核实的采购结果");
            String note = DigitalShopSettings.text(command.note(), 2000, "核对依据");
            String reference = DigitalShopSettings.text(command.reference(), 80, "上游核对凭证号");
            if (note.isBlank() || reference.isBlank()) throw bad("请填写上游账单或供货商确认依据与凭证号");
            fail(order, command.outcome(), "店主已核实采购结果");
            jdbc.update("""
                    UPDATE mall_order SET upstream_resolved_by = ?, upstream_resolved_at = CURRENT_TIMESTAMP(6),
                        upstream_resolution_note = ? WHERE number = ?
                    """, operator, note + "\n凭证号：" + reference, number);
            return merchantView(store.lock(shop, number), true);
        });
    }

    DigitalOrders.MerchantView completeRecharge(String shop, String number, String operator, Complete command) {
        return tx.execute(ignored -> {
            var order = store.lock(shop, number);
            if (!"direct_recharge".equals(order.kind())) throw bad("该订单不是直充商品");
            if ("delivered".equals(order.status())) return merchantView(order, true);
            if (!"delivering".equals(order.status()) || order.confirmedAt() == null
                    || ("upstream_api".equals(order.mode()) && order.tradeNo() == null)) {
                throw conflict("请先确认收款并核对原采购");
            }
            String verification = DigitalShopSettings.text(command.verificationNote(), 2000, "核验备注");
            String note = DigitalShopSettings.text(command.deliveryNote(), 4000, "交付说明");
            if (verification.isBlank()) throw bad("请填写充值完成的核验备注");
            deliver(order, order.mode(), null, note.isBlank() ? order.note() : note, operator, verification);
            return merchantView(store.lock(shop, number), true);
        });
    }

    private void deliver(DigitalOrderStore.Row order, String mode, String secret, String note, String operator, String verification) {
        String message = note == null ? null : note.substring(0, note.offsetByCodePoints(0,
                Math.min(12000, note.codePointCount(0, note.length()))));
        jdbc.update("""
                UPDATE mall_order SET status = 'delivered', delivery_mode = ?, delivery_secret = ?, delivery_note = ?,
                    stock_reserve_state = IF(stock_reserve_source IN ('local','manual'), 'released', stock_reserve_state),
                    confirmed_paid_at = COALESCE(confirmed_paid_at, CURRENT_TIMESTAMP(6)), delivered_at = CURRENT_TIMESTAMP(6),
                    delivery_verified_by = ?, delivery_verification_note = ?, upstream_next_check_at = NULL WHERE number = ?
                """, mode, secret, message, operator, verification, order.number());
        store.lockProduct(order.shop(), order.product());
        jdbc.update("UPDATE local_card_key SET status = 'available', order_number = NULL, reserved_at = NULL WHERE order_number = ? AND status = 'reserved' AND ? <> 'local_pool'",
                order.number(), mode);
        store.recalculateProduct(order.shop(), order.product());
        exceptions.resolveLocked(order, "delivered", null);
    }

    private void fail(DigitalOrderStore.Row order, String status, String reason) {
        jdbc.update("""
                UPDATE mall_order SET status = 'fulfill_failed', upstream_status = ?, upstream_error = ?,
                    upstream_next_check_at = NULL,
                    stock_reserve_state = IF(stock_reserve_source = 'upstream' AND stock_reserve_state = 'reserved'
                        AND ? IN ('rejected','not_charged','refunded'), 'released', stock_reserve_state)
                WHERE number = ?
                """, status, reason, status, order.number());
        if (Set.of("rejected", "not_charged", "refunded").contains(status))
            store.recalculateProduct(order.shop(), order.product());
        exceptions.detectLocked(order);
    }

    private void defer(DigitalOrderStore.Row order, String reason) {
        jdbc.update("""
                UPDATE mall_order SET status = CASE WHEN status = 'fulfilling' THEN 'reconcile_required' ELSE status END,
                    upstream_error = ?, upstream_next_check_at = TIMESTAMPADD(SECOND,
                    CASE WHEN upstream_attempt_started_at < TIMESTAMPADD(MINUTE, -30, CURRENT_TIMESTAMP(6)) THEN 600 ELSE 75 END,
                    CURRENT_TIMESTAMP(6)) WHERE number = ?
                """, reason, order.number());
        if ("fulfilling".equals(order.status())) exceptions.detectLocked(order);
    }

    private static boolean sameActive(DigitalOrderStore.Row order, String request) {
        return request != null && request.equals(order.requestNo()) && "upstream_api".equals(order.mode())
                && ACTIVE.contains(order.status());
    }

    record Confirm(String mode, String manualSecret, String manualNote, PaymentReceipts.Evidence payment) {
        @Override public String toString() { return "DigitalConfirm[mode=" + mode + "]"; }
    }
    record Resolve(String outcome, String note, String reference) {
        @Override public String toString() { return "UpstreamResolution[outcome=" + outcome + "]"; }
    }
    record Complete(String verificationNote, String deliveryNote) {}
    private record Card(String id, String secret) {}
}
