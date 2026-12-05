ALTER TABLE product_variant
    ADD COLUMN upstream_binding_version BIGINT NOT NULL DEFAULT 0;
