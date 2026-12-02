package com.commerceai.order;

import com.google.zxing.BinaryBitmap;
import com.google.zxing.ReaderException;
import com.google.zxing.client.j2se.BufferedImageLuminanceSource;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import javax.imageio.ImageIO;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import static com.commerceai.order.DigitalOrders.conflict;
import static com.commerceai.order.DigitalOrders.notFound;
import static com.commerceai.order.DigitalShopSettings.bad;

@Service
class FixedPaymentQr {
    private static final Duration VALIDITY = Duration.ofMinutes(40);
    private static final Set<String> REPORT_REASONS = Set.of("invalid", "network", "failed", "debited");
    private final JdbcTemplate jdbc;
    private final MerchantNotifyService notify;
    private final ApplicationEventPublisher events;
    private final ConcurrentHashMap<String, Check> cache = new ConcurrentHashMap<>();

    FixedPaymentQr(JdbcTemplate jdbc, MerchantNotifyService notify, ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.notify = notify;
        this.events = events;
    }

    boolean configured(String shop) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM shop_payment_qr WHERE shop_id = ? AND verified_at IS NOT NULL)", Boolean.class, shop));
    }

    List<Summary> list(String shop) {
        return jdbc.query("""
                SELECT id, channel, amount_cents, product_id, variant_id, label, enabled, revoked, verified_at, verified_by
                FROM shop_payment_qr WHERE shop_id = ? ORDER BY updated_at DESC, id
                """, (row, index) -> {
            String id = row.getString("id");
            var checked = cache.get(id);
            var verified = row.getTimestamp("verified_at");
            return new Summary(id, row.getString("channel"), row.getLong("amount_cents"), row.getString("product_id"),
                    row.getString("variant_id"), row.getString("label"), row.getBoolean("enabled"), row.getBoolean("revoked"),
                    verified == null ? null : verified.toInstant(), row.getString("verified_by"), healthy(id),
                    checked == null ? null : checked.at());
        }, shop);
    }

    @Transactional
    String create(String shop, String operator, Create input) {
        String channel = DigitalShopSettings.channel(input.channel());
        String label = DigitalShopSettings.text(input.label(), 64, "收款码备注");
        if (label.isBlank() || input.amountCents() <= 0) throw bad("请填写收款码备注和正数金额");
        String product = input.productId();
        String variant = input.variantId();
        if (variant != null && product == null) throw bad("规格必须属于绑定商品");
        if (product != null && !Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM product p WHERE p.id = ? AND p.tenant_id = ? AND p.product_type = 'digital'
                    AND (? IS NULL OR EXISTS(SELECT 1 FROM product_variant v WHERE v.product_id = p.id AND v.id = ?)))
                """, Boolean.class, product, shop, variant, variant))) throw notFound();
        String image = input.imageUrl();
        if (!readable(image)) throw bad("请上传能识别收款二维码的 PNG 或 JPEG 图片（不超过 1 MB）");
        String id = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO shop_payment_qr (id, shop_id, channel, amount_cents, product_id, variant_id, label, image_url, image_hash, updated_by)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, id, shop, channel, input.amountCents(), product, variant, label, image, hash(image), operator);
        audit(id, "uploaded", operator);
        cache.put(id, new Check(Instant.now(), true));
        return id;
    }

    Image image(String shop, String id) {
        return jdbc.query("""
                SELECT id, shop_id, label, image_url, image_hash FROM shop_payment_qr WHERE shop_id = ? AND id = ?
                """, (row, index) -> new Image(row.getString(1), row.getString(2), row.getString(3), row.getString(4), row.getString(5)),
                shop, id).stream().findFirst().orElseThrow(DigitalOrders::notFound);
    }

    @Transactional
    void verify(String shop, String id, String operator) {
        var image = image(shop, id);
        if (!inspect(image, false)) throw conflict("图片无法识别，请上传新版本");
        if (jdbc.update("""
                UPDATE shop_payment_qr SET verified_at = CURRENT_TIMESTAMP(6), verified_by = ?, enabled = TRUE,
                    updated_by = ?, updated_at = CURRENT_TIMESTAMP(6)
                WHERE shop_id = ? AND id = ? AND revoked = FALSE
                """, operator, operator, shop, id) == 0) throw conflict("已紧急撤销的码请重新上传并核验");
        audit(id, "verified", operator);
    }

    @Transactional
    void deactivate(String shop, String id, boolean revoke, String operator) {
        if (jdbc.update("""
                UPDATE shop_payment_qr SET enabled = FALSE, revoked = (revoked OR ?), updated_by = ?, updated_at = CURRENT_TIMESTAMP(6)
                WHERE shop_id = ? AND id = ?
                """, revoke, operator, shop, id) == 0) throw notFound();
        audit(id, revoke ? "revoked" : "disabled", operator);
        if (revoke) cache.remove(id);
    }

    private void audit(String id, String action, String operator) {
        jdbc.update("INSERT INTO payment_qr_audit (qr_id, action, operator) VALUES (?, ?, ?)", id, action, operator);
    }

    boolean debitReported(String order) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM payment_qr_report WHERE order_number = ? AND reason = 'debited')
                """, Boolean.class, order));
    }

    String pick(String shop, String channel, String product, String variant, long amount, String order, boolean lock) {
        String query = """
                SELECT q.id FROM shop_payment_qr q
                WHERE q.shop_id = ? AND q.channel = ? AND q.amount_cents = ?
                  AND q.enabled = TRUE AND q.revoked = FALSE AND q.verified_at IS NOT NULL
                  AND (q.product_id IS NULL OR q.product_id = ?)
                  AND (q.variant_id IS NULL OR q.variant_id = ?)
                  AND NOT EXISTS (SELECT 1 FROM payment_qr_attempt a WHERE a.order_number = ? AND a.qr_id = q.id)
                ORDER BY (q.variant_id IS NOT NULL) DESC, (q.product_id IS NOT NULL) DESC,
                    (q.last_used_at IS NOT NULL), q.last_used_at, q.id
                """;
        return jdbc.queryForList(query + (lock ? " FOR UPDATE" : ""), String.class, shop, channel, amount,
                product, variant, order).stream().filter(this::healthy).findFirst().orElse(null);
    }

    void assign(String order, String id) {
        jdbc.update("UPDATE mall_order SET payment_qr_id = ? WHERE number = ?", id, order);
        jdbc.update("INSERT INTO payment_qr_attempt (order_number, qr_id) VALUES (?, ?)", order, id);
        jdbc.update("UPDATE shop_payment_qr SET last_used_at = CURRENT_TIMESTAMP(6) WHERE id = ?", id);
    }

    String buyerImage(String shop, String id) {
        if (!healthy(id)) return null;
        return jdbc.queryForList("""
                SELECT image_url FROM shop_payment_qr WHERE shop_id = ? AND id = ? AND revoked = FALSE
                """, String.class, shop, id).stream().findFirst().orElse(null);
    }

    void report(DigitalOrderStore.Row order, String id, String reason) {
        if (reason == null || !REPORT_REASONS.contains(reason)) throw bad("请选择支付问题");
        if (id == null || !Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM payment_qr_attempt WHERE order_number = ? AND qr_id = ?)
                """, Boolean.class, order.number(), id))) throw notFound();
        int inserted = jdbc.update("""
                INSERT IGNORE INTO payment_qr_report (order_number, qr_id, reason) VALUES (?, ?, ?)
                """, order.number(), id, reason);
        if (inserted == 0) {
            jdbc.update("""
                    UPDATE payment_qr_report SET reports = reports + 1, reported_at = CURRENT_TIMESTAMP(6)
                    WHERE order_number = ? AND qr_id = ? AND reason = ?
                    """, order.number(), id, reason);
        } else if (!"network".equals(reason)) {
            String label = image(order.shop(), id).label();
            String detail = switch (reason) {
                case "invalid" -> "买家报告收款码失效";
                case "debited" -> "买家报告已扣款，请先核账";
                default -> "买家报告支付失败";
            };
            events.publishEvent(new MerchantNotifyService.OrderAlert(order.shop(), order.number(), "星河商城收款码异常反馈",
                    detail + "｜收款码 " + label + "｜应收 ¥" + java.math.BigDecimal.valueOf(order.totalCents(), 2)));
        }
    }

    boolean healthy(String id) {
        var status = cache.get(id);
        return status != null && status.good() && status.at().plus(VALIDITY).isAfter(Instant.now());
    }

    @Scheduled(initialDelay = 1000, fixedDelay = 900_000)
    void checkImages() {
        jdbc.query("""
                SELECT q.id, q.shop_id, q.label, q.image_url, q.image_hash FROM shop_payment_qr q
                WHERE q.revoked = FALSE AND (q.enabled = TRUE OR EXISTS (
                    SELECT 1 FROM mall_order o WHERE o.payment_qr_id = q.id AND o.status = 'unpaid'))
                """, row -> {
            inspect(new Image(row.getString(1), row.getString(2), row.getString(3), row.getString(4), row.getString(5)), true);
        });
    }

    private boolean inspect(Image image, boolean alert) {
        boolean good = image.hash().equals(hash(image.url())) && readable(image.url());
        var previous = cache.put(image.id(), new Check(Instant.now(), good));
        if (alert && !good && (previous == null || previous.good())) {
            notify.paymentCodeAlert(image.shop(),
                    "收款码 " + image.label() + " 的图片损坏或被修改，已停止分配，请上传新码。");
        }
        return good;
    }

    private static boolean readable(String image) {
        if (image == null || image.length() > 1_400_000
                || (!image.startsWith("data:image/png;base64,") && !image.startsWith("data:image/jpeg;base64,"))) return false;
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(image.substring(image.indexOf(',') + 1));
        } catch (IllegalArgumentException invalid) {
            return false;
        }
        if (bytes.length == 0 || bytes.length > 1_048_576) return false;
        try (var input = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            if (input == null) return false;
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) return false;
            var reader = readers.next();
            try {
                reader.setInput(input, true, true);
                if (!Set.of("png", "jpeg").contains(reader.getFormatName().toLowerCase(java.util.Locale.ROOT))
                        || (long) reader.getWidth(0) * reader.getHeight(0) > 4_000_000) return false;
                var pixels = new BufferedImageLuminanceSource(reader.read(0));
                new QRCodeReader().decode(new BinaryBitmap(new HybridBinarizer(pixels)));
                return true;
            } finally {
                reader.dispose();
            }
        } catch (IOException | ReaderException | RuntimeException invalid) {
            return false;
        }
    }

    private static String hash(String image) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(image.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    record Create(String channel, long amountCents, String productId, String variantId, String label, String imageUrl) {}
    record Summary(String id, String channel, long amountCents, String productId, String variantId, String label,
                   boolean enabled, boolean revoked, Instant verifiedAt, String verifiedBy, boolean imageOk, Instant checkedAt) {}
    record Image(String id, String shop, String label, String url, String hash) {}
    private record Check(Instant at, boolean good) {}
}
