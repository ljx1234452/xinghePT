ALTER TABLE payment_receipt
    ADD COLUMN proof_image_url MEDIUMTEXT NULL,
    ADD COLUMN proof_image_hash CHAR(64) NULL,
    ADD UNIQUE KEY payment_receipt_proof_once (receiving_shop_id, proof_image_hash);
