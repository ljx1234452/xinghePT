package com.commerceai.order;

import java.net.URI;
import com.commerceai.product.PublicCatalogChanged;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.annotation.Transactional;
import java.util.Base64;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
class DigitalShopSettings {
    static final String DEFAULT_NOTICE = "付款后请点击「我已支付」，店主核对到账后开始发货。";
    static final Set<String> WEBHOOKS = Set.of("sctapi.ftqq.com", "qyapi.weixin.qq.com", "oapi.dingtalk.com", "open.feishu.cn");
    private final JdbcTemplate jdbc;

    private final ApplicationEventPublisher events;

    DigitalShopSettings(JdbcTemplate jdbc, ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.events = events;
    }

    String notifyWebhook(String shop) {
        var urls = jdbc.queryForList("SELECT notify_webhook_url FROM shop_payment_settings WHERE shop_id = ?", String.class, shop);
        return urls.isEmpty() ? null : urls.getFirst();
    }

    String backupNotifyWebhook(String shop) {
        return jdbc.queryForList("SELECT backup_notify_webhook_url FROM shop_payment_settings WHERE shop_id = ?", String.class, shop)
                .stream().filter(java.util.Objects::nonNull).findFirst().orElse(null);
    }

    Settings get(String shop) {
        return jdbc.query("""
                SELECT wechat_qr_url, alipay_qr_url, payment_notice, contact_wechat, notify_webhook_url, low_balance_threshold_cents, backup_notify_webhook_url
                FROM shop_payment_settings WHERE shop_id = ?
                """, (row, index) -> new Settings(row.getString(1), row.getString(2), row.getString(3),
                        row.getString(4), row.getString(5), row.getLong(6), row.getString(7)), shop)
                .stream().findFirst().orElseGet(() -> new Settings(null, null, DEFAULT_NOTICE, "", null, 10000L, null));
    }

    @Transactional
    Settings update(String shop, Settings request) {
        String wechat = image(request.wechatQrUrl());
        String alipay = image(request.alipayQrUrl());
        String notice = text(request.paymentNotice(), 500, "付款提示");
        if (notice.isBlank()) notice = DEFAULT_NOTICE;
        String contact = text(request.contactWechat(), 64, "客服微信");
        String webhook = text(request.notifyWebhookUrl(), 500, "通知地址");
        if (!webhook.isBlank()) webhookUri(webhook);
        String backup = request.backupNotifyWebhookUrl() == null ? get(shop).backupNotifyWebhookUrl()
                : text(request.backupNotifyWebhookUrl(), 500, "备班通知地址");
        if (backup != null && !backup.isBlank()) webhookUri(backup);
        long threshold = request.lowBalanceThresholdCents() == null ? 10000L : request.lowBalanceThresholdCents();
        if (threshold < 0) throw bad("余额告警阈值不能为负数");
        jdbc.queryForList("SELECT id FROM platform_shop WHERE id = ? FOR UPDATE", String.class, shop);
        jdbc.update("""
                INSERT INTO shop_payment_settings (shop_id, wechat_qr_url, alipay_qr_url, payment_notice, contact_wechat,
                    notify_webhook_url, low_balance_threshold_cents, backup_notify_webhook_url) VALUES (?, ?, ?, ?, ?, ?, ?, ?) AS incoming
                ON DUPLICATE KEY UPDATE wechat_qr_url = incoming.wechat_qr_url, alipay_qr_url = incoming.alipay_qr_url,
                    payment_notice = incoming.payment_notice, contact_wechat = incoming.contact_wechat,
                    notify_webhook_url = incoming.notify_webhook_url, low_balance_threshold_cents = incoming.low_balance_threshold_cents,
                    backup_notify_webhook_url = incoming.backup_notify_webhook_url, updated_at = CURRENT_TIMESTAMP(6)
                """, shop, wechat, alipay, notice, contact, webhook.isBlank() ? null : webhook, threshold, backup == null || backup.isBlank() ? null : backup);
        events.publishEvent(new PublicCatalogChanged(shop));
        return get(shop);
    }

    static URI webhookUri(String value) {
        try {
            URI uri = URI.create(value);
            if ("https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null && uri.getPort() == -1
                    && uri.getUserInfo() == null && uri.getFragment() == null
                    && WEBHOOKS.contains(uri.getHost().toLowerCase(java.util.Locale.ROOT))) return uri;
        } catch (IllegalArgumentException ignored) {
            // The customer-facing error below excludes credential-bearing webhook URLs.
        }
        throw bad("通知地址须为受支持服务的 HTTPS Webhook");
    }

    static String channel(String value) {
        if ("wechat_qr".equals(value) || "alipay_qr".equals(value)) return value;
        throw bad("请选择微信或支付宝扫码收款");
    }

    static String image(String value) {
        if (value == null || value.isBlank()) return null;
        String trimmed = value.strip();
        if (trimmed.length() > 1_400_000) throw bad("收款码图片最多 1 MB");
        if (trimmed.matches("(?s)^data:image/(png|jpeg|webp);base64,.*")) {
            try {
                byte[] data = Base64.getDecoder().decode(trimmed.substring(trimmed.indexOf(',') + 1));
                if (data.length > 0 && data.length <= 1_048_576) return trimmed;
            } catch (IllegalArgumentException ignored) {
                // Invalid Base64.
            }
        } else if (trimmed.length() <= 2048) {
            try {
                URI uri = URI.create(trimmed);
                if (!trimmed.contains("\\") && (trimmed.startsWith("/") && !trimmed.startsWith("//") && !uri.isAbsolute()
                        || "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null && uri.getUserInfo() == null)) return trimmed;
            } catch (IllegalArgumentException ignored) {
                // Invalid URL.
            }
        }
        throw bad("请上传 JPG、PNG 或 WebP 收款码，或使用 HTTPS 图片地址");
    }

    static String text(String value, int limit, String label) {
        String text = value == null ? "" : value.strip();
        if (text.codePointCount(0, text.length()) > limit) throw bad(label + "过长");
        return text;
    }

    static ResponseStatusException bad(String reason) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, reason);
    }

    record Settings(String wechatQrUrl, String alipayQrUrl, String paymentNotice, String contactWechat,
                    String notifyWebhookUrl, Long lowBalanceThresholdCents,
                    @com.fasterxml.jackson.annotation.JsonProperty(access = com.fasterxml.jackson.annotation.JsonProperty.Access.WRITE_ONLY)
                    String backupNotifyWebhookUrl) {
        @com.fasterxml.jackson.annotation.JsonProperty(value = "backupNotifyConfigured",
                access = com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY)
        boolean backupNotifyConfigured() { return backupNotifyWebhookUrl != null && !backupNotifyWebhookUrl.isBlank(); }

        @Override public String toString() { return "PaymentSettings[redacted]"; }

        String qr(String channel) { return "wechat_qr".equals(channel) ? wechatQrUrl : alipayQrUrl; }

    }

    record PublicInfo(boolean wechatEnabled, boolean alipayEnabled, String wechatQrUrl, String alipayQrUrl,
                      String paymentNotice, String contactWechat, boolean fixedAmount) {}
}
