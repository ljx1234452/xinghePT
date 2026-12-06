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
import java.util.HashMap;
import java.util.Map;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import com.commerceai.product.PublicCatalogChanged;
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
public class FixedPaymentQr {
    private static final Duration VALIDITY = Duration.ofMinutes(40);
    private static final Duration FAILED_VALIDITY = Duration.ofSeconds(30);
    private static final int INSPECTION_BATCH = 8;
    private static final Semaphore INSPECTIONS = new Semaphore(4);
    private static final String ACTIVE_QR = "q.enabled = TRUE AND q.revoked = FALSE AND q.verified_at IS NOT NULL";
    private static final Set<String> REPORT_REASONS = Set.of("invalid", "network", "failed", "debited");
    private final JdbcTemplate jdbc;
    private final ApplicationEventPublisher events;
    private final DigitalShopSettings settings;
    private final ConcurrentHashMap<CheckKey, Check> cache = new ConcurrentHashMap<>();
    private volatile Instant lastImageScan;

    FixedPaymentQr(JdbcTemplate jdbc, ApplicationEventPublisher events, DigitalShopSettings settings) {
        this.jdbc = jdbc;
        this.events = events;
        this.settings = settings;
    }

    boolean configured(String shop) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM shop_payment_qr WHERE shop_id = ? AND verified_at IS NOT NULL)", Boolean.class, shop));
    }

    List<Summary> list(String shop) {
        return jdbc.query("""
                SELECT id, channel, amount_cents, product_id, variant_id, label, enabled, revoked, verified_at, verified_by, image_hash
                FROM shop_payment_qr WHERE shop_id = ? ORDER BY updated_at DESC, id
                """, (row, index) -> {
            String id = row.getString("id");
            var checked = cache.get(new CheckKey(id, row.getString("image_hash")));
            var verified = row.getTimestamp("verified_at");
            return new Summary(id, row.getString("channel"), row.getLong("amount_cents"), row.getString("product_id"),
                    row.getString("variant_id"), row.getString("label"), row.getBoolean("enabled"), row.getBoolean("revoked"),
                    verified == null ? null : verified.toInstant(), row.getString("verified_by"), checked != null && checked.good() && checked.at().plus(VALIDITY).isAfter(Instant.now()),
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
        cache.put(new CheckKey(id, hash(image)), new Check(Instant.now(), true));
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
        if (!inspect(image, true)) throw conflict("图片无法识别，请上传新版本");
        jdbc.queryForList("SELECT id FROM platform_shop WHERE id = ? FOR UPDATE", String.class, shop);
        if (jdbc.update("""
                UPDATE shop_payment_qr SET verified_at = CURRENT_TIMESTAMP(6), verified_by = ?, enabled = TRUE,
                    updated_by = ?, updated_at = CURRENT_TIMESTAMP(6)
                WHERE shop_id = ? AND id = ? AND revoked = FALSE AND image_hash = ?
                """, operator, operator, shop, id, image.hash()) == 0) throw conflict("已紧急撤销的码请重新上传并核验");
        var scope = jdbc.query("""
                SELECT product_id, variant_id, amount_cents, channel FROM shop_payment_qr WHERE shop_id = ? AND id = ?
                """, (row, index) -> new PaymentScope(row.getString(1), row.getString(2), row.getLong(3), row.getString(4)),
                shop, id).getFirst();
        if (!verifyBuyerPayment(shop, scope.product(), scope.variant(), scope.amount(), scope.channel(), true)
                || buyerImage(shop, id) == null) throw conflict("买家付款页无法读取收款码");
        audit(id, "verified", operator);
        events.publishEvent(new PublicCatalogChanged(shop));
    }

    @Transactional
    void deactivate(String shop, String id, boolean revoke, String operator) {
        if (jdbc.update("""
                UPDATE shop_payment_qr SET enabled = FALSE, revoked = (revoked OR ?), updated_by = ?, updated_at = CURRENT_TIMESTAMP(6)
                WHERE shop_id = ? AND id = ?
                """, revoke, operator, shop, id) == 0) throw notFound();
        audit(id, revoke ? "revoked" : "disabled", operator);
        events.publishEvent(new PublicCatalogChanged(shop));
    }

    boolean verifyBuyerPayment(String shop, String id) {
        var targets = jdbc.query("""
                SELECT p.id, v.id, v.price_cents, q.channel
                FROM shop_payment_qr q
                JOIN product p ON p.tenant_id = q.shop_id AND (q.product_id IS NULL OR q.product_id = p.id)
                JOIN product_variant v ON v.product_id = p.id AND (q.variant_id IS NULL OR q.variant_id = v.id)
                    AND v.price_cents = q.amount_cents
                WHERE q.shop_id = ? AND q.id = ? AND %s AND p.product_type = 'digital' AND p.published = TRUE AND p.stock > 0 AND v.stock > 0
                ORDER BY v.stock DESC, p.id, v.id
                LIMIT 1
                """.formatted(ACTIVE_QR),
                (row, index) -> new PaymentScope(row.getString(1), row.getString(2), row.getLong(3), row.getString(4)),
                shop, id);
        if (targets.isEmpty()) return false;
        var target = targets.getFirst();
        return verifyBuyerPayment(shop, target.product(), target.variant(), target.amount(), target.channel(), false)
                && buyerImage(shop, id) != null;
    }

    private void audit(String id, String action, String operator) {
        jdbc.update("INSERT INTO payment_qr_audit (qr_id, action, operator) VALUES (?, ?, ?)", id, action, operator);
    }

    boolean debitReported(String order) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM payment_qr_report WHERE order_number = ? AND reason = 'debited')
                """, Boolean.class, order));
    }

    public boolean hasAvailablePayment(String shop, String product, String variant, long amount) {
        if (!configured(shop)) return legacyImage(shop, "wechat_qr") != null || legacyImage(shop, "alipay_qr") != null;
        return pick(shop, "wechat_qr", product, variant, amount, null, false) != null
                || pick(shop, "alipay_qr", product, variant, amount, null, false) != null;
    }

    public Map<String, Availability> catalogAvailability(String shop) {
        boolean fixed = configured(shop);
        boolean legacy = !fixed && (legacyImage(shop, "wechat_qr") != null || legacyImage(shop, "alipay_qr") != null);
        var result = new HashMap<String, Availability>();
        var byCode = new HashMap<CheckKey, Boolean>();
        var remaining = new java.util.concurrent.atomic.AtomicInteger(INSPECTION_BATCH);
        String matches = fixed ? """
                LEFT JOIN shop_payment_qr q ON q.shop_id = p.tenant_id AND q.amount_cents = v.price_cents
                  AND q.channel IN ('wechat_qr', 'alipay_qr') AND %s
                  AND (q.product_id IS NULL OR q.product_id = p.id)
                  AND (q.variant_id IS NULL OR q.variant_id = v.id)
                """.formatted(ACTIVE_QR) : "LEFT JOIN shop_payment_qr q ON FALSE";
        var candidates = jdbc.query("""
                SELECT p.id, v.stock, q.id, q.image_hash
                FROM product p JOIN product_variant v ON v.product_id = p.id
                %s
                WHERE p.tenant_id = ? AND p.published = TRUE AND p.product_type = 'digital'
                ORDER BY v.stock DESC, p.id, v.id, q.id
                """.formatted(matches), (row, index) -> {
            String id = row.getString(3);
            return new CatalogCandidate(row.getString(1), row.getInt(2),
                    id == null ? null : new CheckKey(id, row.getString(4)));
        }, shop);
        for (var candidate : candidates) {
            boolean available = legacy || candidate.code() != null && byCode.computeIfAbsent(candidate.code(), code -> {
                var check = cache.get(code);
                if (fresh(check)) return check.good();
                return remaining.getAndDecrement() > 0 && inspectCandidate(shop, code);
            });
            var previous = result.getOrDefault(candidate.product(), new Availability(false, false));
            result.put(candidate.product(), new Availability(previous.paymentAvailable() || available,
                    previous.sellable() || (available && candidate.stock() > 0)));
        }
        return result;
    }

    boolean hasAvailablePayment(String shop, String product, String variant, long amount, String channel) {
        return configured(shop) ? pick(shop, channel, product, variant, amount, null, false) != null
                : legacyImage(shop, channel) != null;
    }

    String legacyImage(String shop, String channel) {
        try {
            return DigitalShopSettings.image(settings.get(shop).qr(channel));
        } catch (org.springframework.web.server.ResponseStatusException invalid) {
            return null;
        }
    }

    boolean verifyBuyerPayment(String shop, String product, String variant, long amount, String channel, boolean lock) {
        String id = pick(shop, channel, product, variant, amount, null, lock);
        return id != null && buyerImage(shop, id) != null;
    }

    String pick(String shop, String channel, String product, String variant, long amount, String order, boolean lock) {
        String query = """
                SELECT q.id, q.image_hash FROM shop_payment_qr q
                WHERE q.shop_id = ? AND q.channel = ? AND q.amount_cents = ?
                  AND %s
                  AND (q.product_id IS NULL OR q.product_id = ?)
                  AND (q.variant_id IS NULL OR q.variant_id = ?)
                  AND NOT EXISTS (SELECT 1 FROM payment_qr_attempt a WHERE a.order_number = ? AND a.qr_id = q.id)
                ORDER BY (q.variant_id IS NOT NULL) DESC, (q.product_id IS NOT NULL) DESC,
                    (q.last_used_at IS NOT NULL), q.last_used_at, q.id
                """.formatted(ACTIVE_QR);
        var candidates = jdbc.query(query + (lock ? " FOR UPDATE" : ""),
                (row, index) -> new CheckKey(row.getString(1), row.getString(2)), shop, channel, amount, product, variant, order);
        int remaining = INSPECTION_BATCH;
        for (var candidate : candidates) {
            var check = cache.get(candidate);
            if (fresh(check)) {
                if (check.good()) return candidate.id();
            } else if (!lock && remaining-- > 0 && inspectCandidate(shop, candidate)) {
                return candidate.id();
            }
        }
        return null;
    }

    void assign(String order, String id) {
        jdbc.update("UPDATE mall_order SET payment_qr_id = ? WHERE number = ?", id, order);
        jdbc.update("INSERT INTO payment_qr_attempt (order_number, qr_id) VALUES (?, ?)", order, id);
        jdbc.update("UPDATE shop_payment_qr SET last_used_at = CURRENT_TIMESTAMP(6) WHERE id = ?", id);
    }

    String buyerImage(String shop, String id) {
        var image = jdbc.query("""
                SELECT id, shop_id, label, image_url, image_hash FROM shop_payment_qr
                WHERE shop_id = ? AND id = ? AND revoked = FALSE
                """, (row, index) -> new Image(row.getString(1), row.getString(2), row.getString(3), row.getString(4), row.getString(5)),
                shop, id).stream().findFirst().orElse(null);
        if (image == null) return null;
        var check = cache.get(new CheckKey(id, image.hash()));
        if (fresh(check)) return check.good() ? image.url() : null;
        if (TransactionSynchronizationManager.isActualTransactionActive()
                && !TransactionSynchronizationManager.isCurrentTransactionReadOnly()) return null;
        return inspect(image, false) ? image.url() : null;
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

    boolean imageScanFresh() {
        Instant scanned = lastImageScan;
        return scanned != null && scanned.plus(VALIDITY).isAfter(Instant.now());
    }

    @Scheduled(initialDelay = 1000, fixedDelay = 900_000)
    void checkImages() {
        String after = "";
        while (!Thread.currentThread().isInterrupted()) {
            var batch = jdbc.query("""
                    SELECT q.id, q.shop_id, q.label, q.image_url, q.image_hash FROM shop_payment_qr q
                    WHERE q.id > ? AND q.revoked = FALSE AND (q.enabled = TRUE OR EXISTS (
                        SELECT 1 FROM mall_order o WHERE o.payment_qr_id = q.id AND o.status = 'unpaid'))
                    ORDER BY q.id LIMIT 32
                    """, (row, index) -> new Image(row.getString(1), row.getString(2), row.getString(3),
                    row.getString(4), row.getString(5)), after);
            if (batch.isEmpty()) break;
            batch.forEach(image -> inspect(image, true));
            after = batch.getLast().id();
        }
        var oldest = Instant.now().minus(VALIDITY.multipliedBy(2));
        cache.entrySet().removeIf(entry -> entry.getValue().at().isBefore(oldest));
        lastImageScan = Instant.now();
    }

    private boolean inspectCandidate(String shop, CheckKey candidate) {
        var images = jdbc.query("""
                SELECT id, shop_id, label, image_url, image_hash FROM shop_payment_qr
                WHERE shop_id = ? AND id = ? AND image_hash = ? AND enabled = TRUE AND revoked = FALSE
                """, (row, index) -> new Image(row.getString(1), row.getString(2), row.getString(3), row.getString(4), row.getString(5)),
                shop, candidate.id(), candidate.hash());
        return !images.isEmpty() && inspect(images.getFirst(), false);
    }

    private static boolean fresh(Check check) {
        return check != null && check.at().plus(check.good() ? VALIDITY : FAILED_VALIDITY).isAfter(Instant.now());
    }

    private boolean inspect(Image image, boolean refresh) {
        var key = new CheckKey(image.id(), image.hash());
        var old = cache.get(key);
        var result = cache.compute(key, (candidate, previous) -> {
            if ((!refresh || previous != old) && fresh(previous)) return previous;
            INSPECTIONS.acquireUninterruptibly();
            try {
                return new Check(Instant.now(), image.hash().equals(hash(image.url())) && readable(image.url()));
            } finally {
                INSPECTIONS.release();
            }
        });
        if (old == null || old.good() != result.good()) {
            events.publishEvent(new PublicCatalogChanged(image.shop()));
        }
        return result.good();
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
    private record CheckKey(String id, String hash) {}
    public record Availability(boolean paymentAvailable, boolean sellable) {}
    private record CatalogCandidate(String product, int stock, CheckKey code) {}
    private record PaymentScope(String product, String variant, long amount, String channel) {}
    private record Check(Instant at, boolean good) {}
}
