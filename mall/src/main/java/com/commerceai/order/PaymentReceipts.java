package com.commerceai.order;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.sql.Timestamp;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import java.util.List;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import static com.commerceai.order.DigitalOrders.conflict;
import static com.commerceai.order.DigitalShopSettings.bad;
import static com.commerceai.order.DigitalOrders.notFound;

@Service
class PaymentReceipts {
    static final ZoneId RECEIPT_ZONE = ZoneId.of("Asia/Shanghai");
    private final JdbcTemplate jdbc;
    private final DigitalOrderStore store;

    PaymentReceipts(JdbcTemplate jdbc, DigitalOrderStore store) {
        this.jdbc = jdbc;
        this.store = store;
    }

    Review review(String shop, String number) {
        var order = findOrder(shop, number);
        var attempts = jdbc.query("""
                SELECT a.qr_id, q.label, a.assigned_at FROM payment_qr_attempt a JOIN shop_payment_qr q ON q.id = a.qr_id
                WHERE a.order_number = ? AND q.shop_id = ? ORDER BY a.assigned_at, a.qr_id
                """, (row, index) -> new Attempt(row.getString(1), row.getString(2), row.getTimestamp(3).toInstant()), number, shop);
        var receipts = jdbc.query("""
                SELECT transaction_no, received_cents, received_at, payer_label, extra_payment, outcome, recorded_at, refund_reference,
                       proof_image_hash IS NOT NULL AS has_proof
                FROM payment_receipt
                WHERE order_number = ? ORDER BY recorded_at, transaction_no
                """, (row, index) -> {
            var receivedAt = row.getObject("received_at", LocalDateTime.class);
            String key = row.getString("transaction_no");
            return new Receipt(key, receivedAt == null ? key : null, row.getLong("received_cents"), receivedAt,
                    row.getString("payer_label"), row.getBoolean("extra_payment"), row.getString("outcome"),
                    row.getTimestamp("recorded_at").toInstant(), row.getString("refund_reference"), row.getBoolean("has_proof"));
        }, number);
        var reports = jdbc.query("""
                SELECT q.label, r.reason, r.reports, r.reported_at FROM payment_qr_report r JOIN shop_payment_qr q ON q.id = r.qr_id
                WHERE r.order_number = ? AND q.shop_id = ? ORDER BY r.reported_at DESC
                """, (row, index) -> new Report(row.getString(1), row.getString(2), row.getInt(3),
                row.getTimestamp(4).toInstant()), number, shop);
        return new Review(order.paymentQrId(), attempts, receipts, reports);
    }

    DigitalOrderStore.Row findOrder(String shop, String number) {
        return store.orders("AND o.shop_id = ? AND o.number = ?", shop, number).stream().findFirst()
                .orElseThrow(DigitalOrders::notFound);
    }

    boolean proofExists(String shop, String hash) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM payment_receipt WHERE receiving_shop_id = ? AND proof_image_hash = ?)
                """, Boolean.class, shop, hash));
    }

    String proofImage(String shop, String number, String key) {
        return jdbc.queryForList("""
                SELECT r.proof_image_url FROM payment_receipt r JOIN mall_order o ON o.number = r.order_number
                WHERE o.shop_id = ? AND r.order_number = ? AND r.transaction_no = ? AND r.proof_image_url IS NOT NULL
                """, String.class, shop, number, key).stream().findFirst().orElseThrow(DigitalOrders::notFound);
    }

    void confirm(DigitalOrderStore.Row order, Evidence evidence, String operator) {
        if (order.paymentQrId() == null) return;
        if (evidence == null || evidence.receivedCents() != order.totalCents())
            throw bad("请核对并录入与订单应收金额一致的到账金额");
        add(order, evidence, operator, "confirmed", false);
    }

    String confirmOrderRefund(DigitalOrderStore.Row order, Evidence evidence, long amountCents, LocalDateTime refundTime,
                            String refundReference, String operator) {
        String reference = DigitalShopSettings.text(refundReference, 80, "渠道退款凭证号");
        if (reference.isBlank()) throw bad("请填写可在渠道账单核对的退款凭证号");
        var receipts = jdbc.query("""
                SELECT received_cents, received_at, channel, receiving_shop_id FROM payment_receipt
                WHERE order_number = ? AND outcome = 'confirmed' AND extra_payment = FALSE
                """, (row, index) -> new ConfirmedPayment(row.getLong(1), row.getObject(2, LocalDateTime.class), row.getString(3), row.getString(4)), order.number());
        if (receipts.size() > 1) throw conflict("订单有多笔已核款记录，请核对后处理退款");
        if (receipts.isEmpty()) {
            if (evidence == null) throw bad("请先补记退款对应的原到账记录");
            if (evidence.receivedAt() == null) throw bad("请填写原到账时间");
            receipts = List.of(new ConfirmedPayment(evidence.receivedCents(), evidence.receivedAt().truncatedTo(ChronoUnit.SECONDS),
                    order.channel(), order.shop()));
        } else if (evidence != null) {
            throw conflict("订单已有到账记录，请按已登记的款项退款");
        }
        var payment = receipts.getFirst();
        if (!order.channel().equals(payment.channel()) || payment.shop() != null && !order.shop().equals(payment.shop()))
            throw conflict("原到账记录的渠道或归属与订单不符");
        if (amountCents <= 0 || amountCents != payment.cents()) throw bad("退款金额须等于该笔到账金额");
        var earliest = payment.receivedAt() == null
                ? LocalDateTime.ofInstant(order.createdAt(), RECEIPT_ZONE).truncatedTo(ChronoUnit.SECONDS) : payment.receivedAt();
        if (refundTime == null || refundTime.isBefore(earliest) || refundTime.isAfter(LocalDateTime.now(RECEIPT_ZONE).plusMinutes(1))) {
            throw bad("请核对渠道账单中的退款成功时间");
        }
        if (evidence != null) add(order, evidence, operator, "confirmed", false);
        int updated = jdbc.update("""
                UPDATE payment_receipt SET outcome = 'refunded', refund_reference = ?, refunded_by = ?, refunded_at = ?
                WHERE order_number = ? AND outcome = 'confirmed' AND extra_payment = FALSE
                """, reference, operator,
                Timestamp.from(refundTime.atZone(RECEIPT_ZONE).toInstant()), order.number());
        if (updated != 1) throw conflict("原到账记录已变更，请刷新订单");
        return reference;
    }

    @Transactional
    Review recordLate(String shop, String number, Evidence evidence, String operator) {
        var order = store.lock(shop, number);
        boolean extraPayment = order.confirmedAt() != null;
        if (order.paymentQrId() == null || (!"cancelled".equals(order.status()) && !extraPayment))
            throw conflict("请先核款，或在已关闭订单上登记迟付");
        add(order, evidence, operator, "late", extraPayment);
        return review(shop, number);
    }

    @Transactional
    Review recordRefund(String shop, String number, Refund refund, String operator) {
        var order = store.lock(shop, number);
        String reference = DigitalShopSettings.text(refund.refundReference(), 80, "退款备注");
        String key = DigitalShopSettings.text(refund.receiptKey(), 80, "收款记录");
        if (key.isBlank()) throw bad("请选择实际已退款的收款记录");
        int updated = jdbc.update("""
                UPDATE payment_receipt SET outcome = 'refunded', refund_reference = ?, refunded_by = ?, refunded_at = CURRENT_TIMESTAMP(6)
                WHERE channel = ? AND transaction_no = ? AND order_number = ? AND outcome = 'late'
                """, reference, operator, order.channel(), key, number);
        if (updated == 0) throw conflict("找不到待退款的收款记录");
        return review(shop, number);
    }

    private void add(DigitalOrderStore.Row order, Evidence evidence, String operator, String outcome, boolean extraPayment) {
        if (evidence == null || evidence.receivedCents() <= 0) throw bad("请填写实际到账金额");
        if (evidence.receivedAt() == null) throw bad("请填写支付宝账单上的到账日期和时间");
        var receivedAt = evidence.receivedAt().truncatedTo(ChronoUnit.SECONDS);
        var createdAt = LocalDateTime.ofInstant(order.createdAt(), RECEIPT_ZONE).truncatedTo(ChronoUnit.SECONDS);
        if (receivedAt.isBefore(createdAt) || receivedAt.isAfter(LocalDateTime.now(RECEIPT_ZONE).plusMinutes(1)))
            throw bad("请核对到账日期和时间，到账应在订单创建之后");
        String payerLabel = DigitalShopSettings.text(evidence.payerLabel(), 40, "脱敏付款人");
        if (order.paymentQrId() == null) {
            if (evidence.qrId() != null && !evidence.qrId().isBlank()) throw bad("旧版收款请直接登记到账信息");
        } else if (!Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM payment_qr_attempt WHERE order_number = ? AND qr_id = ?)
                """, Boolean.class, order.number(), evidence.qrId()))) throw notFound();
        ReceiptProof proof = evidence.proofImageUrl() == null ? null : ReceiptProof.read(evidence.proofImageUrl());
        try {
            jdbc.update("""
                    INSERT INTO payment_receipt (channel, transaction_no, order_number, qr_id, received_cents, recorded_by, outcome,
                                                 receiving_shop_id, received_at, payer_label, extra_payment,
                                                 proof_image_url, proof_image_hash)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, order.channel(), UUID.randomUUID().toString(), order.number(), order.paymentQrId() == null ? null : evidence.qrId(),
                    evidence.receivedCents(), operator, outcome, order.shop(), receivedAt, payerLabel, extraPayment,
                    proof == null ? null : proof.imageUrl(), proof == null ? null : proof.hash());
        } catch (DuplicateKeyException duplicate) {
            if (proof != null && proofExists(order.shop(), proof.hash())) throw conflict("这张收款截图已登记，请换用单笔账单截图");
            throw conflict("本店同渠道、同金额、同秒到账已登记，请核对账单和原订单");
        }
    }

    private record ConfirmedPayment(long cents, LocalDateTime receivedAt, String channel, String shop) {}

    record Evidence(LocalDateTime receivedAt, long receivedCents, String qrId, String payerLabel, String proofImageUrl) {
        @Override public String toString() { return "PaymentEvidence[receivedAt=" + receivedAt + "]"; }
    }
    record Refund(String receiptKey, String refundReference) {}
    record Attempt(String id, String label, Instant assignedAt) {}
    record Receipt(String receiptKey, String legacyTransactionNo, long receivedCents, LocalDateTime receivedAt,
                   String payerLabel, boolean extraPayment, String outcome, Instant recordedAt, String refundReference, boolean hasProof) {}
    record Report(String label, String reason, int count, Instant reportedAt) {}
    record Review(String currentQrId, List<Attempt> attempts, List<Receipt> receipts, List<Report> reports) {}
}
