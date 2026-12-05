ALTER TABLE product_variant
    ADD COLUMN upstream_stock_checked_at TIMESTAMP(6) NULL,
    ADD COLUMN upstream_stock_version BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN upstream_binding_version BIGINT NOT NULL DEFAULT 0;

ALTER TABLE mall_order
    ADD COLUMN stock_reserve_source VARCHAR(16) NULL,
    ADD COLUMN stock_reserve_state VARCHAR(24) NULL,
    ADD COLUMN stock_reserve_binding_key VARCHAR(512) NULL,
    ADD COLUMN stock_reserve_snapshot_version BIGINT NULL,
    ADD COLUMN stock_reserve_snapshot_stock INT NULL,
    ADD CONSTRAINT mall_order_stock_reserve_source_check CHECK
        (stock_reserve_source IS NULL OR stock_reserve_source IN ('local', 'upstream', 'manual')),
    ADD CONSTRAINT mall_order_stock_reserve_state_check CHECK
        (stock_reserve_state IS NULL OR stock_reserve_state IN ('reserved', 'consumed_upstream', 'released'));

ALTER TABLE local_card_key
    ADD COLUMN reserved_at TIMESTAMP(6) NULL;

UPDATE mall_order o
JOIN mall_order_line i ON i.order_number = o.number AND i.line_number = 1
LEFT JOIN product_variant v ON v.product_id = i.product_id AND v.id = i.variant_id
SET o.stock_reserve_source = CASE
        WHEN o.delivery_mode = 'manual' THEN 'manual'
        WHEN o.delivery_mode IN ('upstream_api','local_then_upstream') AND v.upstream_code IS NOT NULL AND v.upstream_code <> '' THEN 'upstream'
        ELSE 'local' END,
    o.stock_reserve_state = 'reserved',
    o.stock_reserve_binding_key = CASE
        WHEN o.delivery_mode = 'upstream_api' AND v.upstream_code IS NOT NULL AND v.upstream_code <> ''
            THEN CONCAT('upstream:', SHA2(CAST(JSON_ARRAY(o.shop_id, v.upstream_code, v.upstream_race, v.upstream_sku_json) AS CHAR), 256))
        WHEN o.delivery_mode = 'local_then_upstream' AND v.upstream_code IS NOT NULL AND v.upstream_code <> ''
            THEN CONCAT('legacy-both:upstream:', SHA2(CAST(JSON_ARRAY(o.shop_id, v.upstream_code, v.upstream_race, v.upstream_sku_json) AS CHAR), 256))
        WHEN i.variant_id IS NOT NULL THEN CONCAT('local-legacy:exclusive:', i.variant_id)
        ELSE CONCAT('local-legacy:shared:', i.product_id) END,
    o.stock_reserve_snapshot_version = IF(o.delivery_mode IN ('upstream_api','local_then_upstream'), v.upstream_stock_version, NULL),
    o.stock_reserve_snapshot_stock = IF(o.delivery_mode IN ('upstream_api','local_then_upstream'), v.upstream_stock_snapshot, NULL)
WHERE o.order_type = 'digital' AND o.stock_reserve_source IS NULL
  AND (o.status IN ('unpaid','paid_pending_confirm','fulfill_failed','refund_pending','fulfilling','reconcile_required')
    OR (o.status = 'delivering' AND (o.delivery_mode <> 'upstream_api' OR o.upstream_trade_no IS NULL)));

CREATE TABLE upstream_probe_slot (
    slot_id TINYINT UNSIGNED NOT NULL PRIMARY KEY,
    lease_token CHAR(36) NULL,
    lease_until TIMESTAMP(6) NULL
);
INSERT INTO upstream_probe_slot (slot_id) VALUES (1), (2), (3), (4);
