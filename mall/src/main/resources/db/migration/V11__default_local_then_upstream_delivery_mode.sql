ALTER TABLE product
    ALTER COLUMN delivery_mode SET DEFAULT 'local_then_upstream';

ALTER TABLE product_variant
    ALTER COLUMN delivery_mode SET DEFAULT 'local_then_upstream';

UPDATE product
SET delivery_mode = 'local_then_upstream'
WHERE product_type = 'digital' AND delivery_mode = 'upstream_api';

UPDATE product_variant
SET delivery_mode = 'local_then_upstream'
WHERE delivery_mode = 'upstream_api' AND delivery_kind <> 'direct_recharge';
