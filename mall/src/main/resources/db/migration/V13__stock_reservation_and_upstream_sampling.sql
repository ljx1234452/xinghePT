ALTER TABLE product_variant
    ADD COLUMN upstream_stock_checked_at TIMESTAMP(6) NULL,
    ADD COLUMN upstream_stock_version BIGINT NOT NULL DEFAULT 0;

ALTER TABLE mall_order
    ADD COLUMN stock_reserve_source VARCHAR(16) NULL,
    ADD COLUMN stock_reserve_state VARCHAR(24) NULL,
    ADD COLUMN stock_reserve_binding_key VARCHAR(512) NULL,
    ADD CONSTRAINT mall_order_stock_reserve_source_check CHECK
        (stock_reserve_source IS NULL OR stock_reserve_source IN ('local', 'upstream', 'manual')),
    ADD CONSTRAINT mall_order_stock_reserve_state_check CHECK
        (stock_reserve_state IS NULL OR stock_reserve_state IN ('reserved', 'consumed_upstream', 'released'));

ALTER TABLE local_card_key
    ADD COLUMN reserved_at TIMESTAMP(6) NULL;
