ALTER TABLE product
    ADD COLUMN product_type VARCHAR(16) NOT NULL DEFAULT 'physical',
    ADD CONSTRAINT product_type_check CHECK (product_type IN ('physical', 'digital'));

ALTER TABLE mall_order
    ADD COLUMN digital_snapshot JSON NULL,
    ADD COLUMN upstream_alerted_at TIMESTAMP(6) NULL,
    ADD KEY order_type_status_created_idx (order_type, status, created_at);

ALTER TABLE local_card_key
    ADD COLUMN secret_hash CHAR(64) GENERATED ALWAYS AS (SHA2(secret_text, 256)) STORED,
    ADD UNIQUE KEY local_card_secret_idx (shop_id, secret_hash);
