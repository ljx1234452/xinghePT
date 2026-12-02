CREATE TABLE shop_payment_qr (
    id CHAR(36) PRIMARY KEY,
    shop_id VARCHAR(32) NOT NULL,
    channel VARCHAR(16) NOT NULL CHECK (channel IN ('alipay_qr', 'wechat_qr')),
    amount_cents BIGINT NOT NULL CHECK (amount_cents > 0),
    product_id CHAR(36) NULL,
    variant_id CHAR(36) NULL,
    label VARCHAR(64) NOT NULL,
    image_url MEDIUMTEXT NOT NULL,
    image_hash CHAR(64) NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT FALSE,
    revoked BOOLEAN NOT NULL DEFAULT FALSE,
    verified_at TIMESTAMP(6) NULL,
    verified_by VARCHAR(120) NULL,
    updated_by VARCHAR(120) NOT NULL,
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    last_used_at TIMESTAMP(6) NULL,
    CHECK (variant_id IS NULL OR product_id IS NOT NULL),
    KEY payment_qr_match_idx (shop_id, channel, amount_cents, enabled)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

ALTER TABLE mall_order ADD COLUMN payment_qr_id CHAR(36) NULL, ADD COLUMN legacy_qr_url MEDIUMTEXT NULL;

UPDATE mall_order o JOIN shop_payment_settings s ON s.shop_id = o.shop_id
SET o.legacy_qr_url = CASE o.payment_channel WHEN 'wechat_qr' THEN s.wechat_qr_url WHEN 'alipay_qr' THEN s.alipay_qr_url END
WHERE o.order_type = 'digital' AND o.status = 'unpaid';

CREATE TABLE payment_qr_audit (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    qr_id CHAR(36) NOT NULL,
    action VARCHAR(12) NOT NULL,
    operator VARCHAR(120) NOT NULL,
    recorded_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    KEY payment_qr_audit_code_idx (qr_id, recorded_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE payment_qr_attempt (
    order_number VARCHAR(40) NOT NULL,
    qr_id CHAR(36) NOT NULL,
    assigned_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (order_number, qr_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE payment_qr_report (
    order_number VARCHAR(40) NOT NULL,
    qr_id CHAR(36) NOT NULL,
    reason VARCHAR(24) NOT NULL,
    reports INT NOT NULL DEFAULT 1,
    reported_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (order_number, qr_id, reason)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE payment_receipt (
    channel VARCHAR(16) NOT NULL,
    transaction_no VARCHAR(80) NOT NULL,
    order_number VARCHAR(40) NOT NULL,
    qr_id CHAR(36) NOT NULL,
    received_cents BIGINT NOT NULL CHECK (received_cents > 0),
    recorded_by VARCHAR(120) NOT NULL,
    recorded_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    outcome VARCHAR(16) NOT NULL CHECK (outcome IN ('confirmed', 'late', 'refunded')),
    refund_reference VARCHAR(80) NULL,
    refunded_by VARCHAR(120) NULL,
    refunded_at TIMESTAMP(6) NULL,
    PRIMARY KEY (channel, transaction_no),
    KEY payment_receipt_order_idx (order_number, recorded_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
