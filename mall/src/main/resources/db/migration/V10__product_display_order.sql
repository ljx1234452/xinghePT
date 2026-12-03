ALTER TABLE product
    ADD COLUMN sort_order INT NOT NULL DEFAULT 0;

UPDATE product
SET sort_order = COALESCE(product_no, 0);

CREATE INDEX product_tenant_sort_idx ON product (tenant_id, sort_order, product_no);
