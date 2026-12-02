ALTER TABLE payment_receipt
    ADD COLUMN receiving_shop_id VARCHAR(32) NULL,
    ADD COLUMN received_at DATETIME NULL,
    ADD COLUMN payer_label VARCHAR(40) NULL,
    ADD COLUMN extra_payment BOOLEAN NOT NULL DEFAULT FALSE,
    ADD UNIQUE KEY payment_receipt_arrival_once (receiving_shop_id, channel, received_at, received_cents);

