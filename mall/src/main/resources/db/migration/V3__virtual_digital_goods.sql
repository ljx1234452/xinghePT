ALTER TABLE product
    ADD COLUMN usage_guide MEDIUMTEXT NULL,
    ADD COLUMN warranty_tag VARCHAR(40) NOT NULL DEFAULT '',
    ADD COLUMN delivery_mode VARCHAR(20) NOT NULL DEFAULT 'upstream_api',
    ADD COLUMN category_name VARCHAR(40) NOT NULL DEFAULT 'AI 会员';

ALTER TABLE product_variant
    ADD COLUMN warranty_tag VARCHAR(40) NOT NULL DEFAULT '',
    ADD COLUMN badge_text VARCHAR(24) NOT NULL DEFAULT '',
    ADD COLUMN delivery_mode VARCHAR(20) NOT NULL DEFAULT 'upstream_api',
    ADD COLUMN delivery_kind VARCHAR(20) NOT NULL DEFAULT 'card_secret',
    ADD COLUMN upstream_code VARCHAR(64) NULL,
    ADD COLUMN upstream_race VARCHAR(80) NULL,
    ADD COLUMN upstream_sku_json TEXT NULL,
    ADD COLUMN buyer_fields_json TEXT NULL;

-- The default classifies existing rows and keeps legacy physical writers compatible.
ALTER TABLE mall_order
    MODIFY COLUMN status VARCHAR(24) NOT NULL,
    MODIFY COLUMN customer_id CHAR(36) NULL,
    MODIFY COLUMN recipient VARCHAR(40) NULL,
    MODIFY COLUMN address VARCHAR(180) NULL,
    ADD COLUMN order_type VARCHAR(16) NOT NULL DEFAULT 'physical',
    ADD COLUMN buyer_phone VARCHAR(20) NULL,
    ADD COLUMN guest_query_token_hash CHAR(64) NULL,
    ADD COLUMN payment_channel VARCHAR(16) NULL,
    ADD COLUMN buyer_marked_paid_at TIMESTAMP(6) NULL,
    ADD COLUMN confirmed_paid_at TIMESTAMP(6) NULL,
    ADD COLUMN buyer_inputs_json TEXT NULL,
    ADD COLUMN delivery_mode VARCHAR(20) NULL,
    ADD COLUMN delivery_kind VARCHAR(20) NULL,
    ADD COLUMN delivery_secret MEDIUMTEXT NULL,
    ADD COLUMN delivery_note TEXT NULL,
    ADD COLUMN delivered_at TIMESTAMP(6) NULL,
    ADD COLUMN delivery_verified_by VARCHAR(40) NULL,
    ADD COLUMN delivery_verification_note TEXT NULL,
    ADD COLUMN upstream_app_id VARCHAR(64) NULL,
    ADD COLUMN upstream_request_no VARCHAR(24) NULL,
    ADD COLUMN upstream_trade_no VARCHAR(64) NULL,
    ADD COLUMN upstream_attempt_started_at TIMESTAMP(6) NULL,
    ADD COLUMN upstream_next_check_at TIMESTAMP(6) NULL,
    ADD COLUMN upstream_cost_cents BIGINT NULL,
    ADD COLUMN upstream_status VARCHAR(24) NULL,
    ADD COLUMN upstream_error VARCHAR(500) NULL,
    ADD COLUMN upstream_resolved_by VARCHAR(40) NULL,
    ADD COLUMN upstream_resolved_at TIMESTAMP(6) NULL,
    ADD COLUMN upstream_resolution_note TEXT NULL,
    ADD CONSTRAINT mall_order_type_check CHECK (order_type IN ('physical', 'digital')),
    ADD CONSTRAINT mall_order_physical_details_check
        CHECK (order_type <> 'physical' OR (customer_id IS NOT NULL AND recipient IS NOT NULL AND address IS NOT NULL)),
    ADD UNIQUE KEY order_guest_request_idx (shop_id, guest_query_token_hash, request_id),
    ADD KEY order_buyer_phone_idx (shop_id, buyer_phone, created_at),
    ADD UNIQUE KEY order_upstream_req_idx (upstream_request_no),
    ADD KEY order_upstream_check_idx (status, upstream_next_check_at);

CREATE TABLE shop_payment_settings (
    shop_id VARCHAR(32) PRIMARY KEY,
    wechat_qr_url MEDIUMTEXT NULL,
    alipay_qr_url MEDIUMTEXT NULL,
    payment_notice VARCHAR(500) NOT NULL DEFAULT '付款后请点击下方「我已支付」，店主核对后将自动发货',
    contact_wechat VARCHAR(64) NOT NULL DEFAULT '',
    notify_webhook_url VARCHAR(500) NULL,
    low_balance_threshold_cents BIGINT NOT NULL DEFAULT 10000,
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE local_card_key (
    id CHAR(36) PRIMARY KEY,
    shop_id VARCHAR(32) NOT NULL,
    product_id CHAR(36) NOT NULL,
    variant_id CHAR(36) NULL,
    secret_text TEXT NOT NULL,
    status VARCHAR(12) NOT NULL DEFAULT 'available',
    order_number CHAR(36) NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    sold_at TIMESTAMP(6) NULL,
    KEY local_card_lookup_idx (shop_id, product_id, variant_id, status, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
