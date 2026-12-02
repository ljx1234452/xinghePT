ALTER TABLE mall_order
    ADD COLUMN merchant_viewed_at TIMESTAMP(6) NULL,
    ADD COLUMN cancel_reason VARCHAR(500) NULL,
    ADD COLUMN close_kind VARCHAR(24) NULL,
    ADD COLUMN refund_previous_status VARCHAR(24) NULL,
    ADD CONSTRAINT mall_order_close_kind_check CHECK (close_kind IS NULL OR close_kind IN ('expired', 'merchant_cancelled', 'refunded')),
    ADD CONSTRAINT mall_order_refund_pending_check CHECK (
        (status = 'refund_pending' AND refund_previous_status IS NOT NULL AND
            refund_previous_status IN ('paid_pending_confirm', 'fulfill_failed', 'delivering'))
        OR (status <> 'refund_pending' AND refund_previous_status IS NULL)
    );

ALTER TABLE payment_receipt MODIFY COLUMN qr_id CHAR(36) NULL;

ALTER TABLE product_variant
    ADD COLUMN upstream_stock_snapshot INT NULL CHECK (upstream_stock_snapshot >= 0);
