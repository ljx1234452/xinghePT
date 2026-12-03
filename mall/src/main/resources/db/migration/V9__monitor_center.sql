ALTER TABLE mall_order
    ADD COLUMN refund_started_at TIMESTAMP(6) NULL,
    ADD COLUMN manual_delivery_started_at TIMESTAMP(6) NULL,
    ADD KEY order_monitor_idx (shop_id, order_type, status);

CREATE TABLE monitor_run (
    shop_id VARCHAR(32) PRIMARY KEY,
    checked_at TIMESTAMP(6) NULL,
    connect_checked_at TIMESTAMP(6) NULL,
    connect_ok BOOLEAN NULL,
    connect_ms INT NULL,
    balance_cents BIGINT NULL,
    balance_checked_at TIMESTAMP(6) NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE monitor_inventory (
    shop_id VARCHAR(32) NOT NULL,
    variant_id CHAR(36) NOT NULL,
    binding CHAR(64) NOT NULL,
    checked_at TIMESTAMP(6) NOT NULL,
    successful_at TIMESTAMP(6) NULL,
    stock INT NULL,
    ok BOOLEAN NOT NULL,
    PRIMARY KEY (shop_id, variant_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE monitor_alert_state (
    shop_id VARCHAR(32) NOT NULL,
    alert_key VARCHAR(120) NOT NULL,
    category VARCHAR(24) NOT NULL,
    severity VARCHAR(16) NOT NULL,
    title VARCHAR(120) NOT NULL,
    detail VARCHAR(500) NOT NULL,
    route VARCHAR(120) NOT NULL,
    status VARCHAR(16) NOT NULL,
    streak INT NOT NULL,
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (shop_id, alert_key),
    KEY monitor_alert_recent_idx (shop_id, status, updated_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE monitor_notification (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    shop_id VARCHAR(32) NOT NULL,
    title VARCHAR(120) NOT NULL,
    detail VARCHAR(3000) NOT NULL,
    route VARCHAR(120) NOT NULL,
    color VARCHAR(16) NOT NULL,
    alert_category VARCHAR(24) NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'pending',
    attempts INT NOT NULL DEFAULT 0,
    claim_token CHAR(36) NULL,
    next_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    sent_at TIMESTAMP(6) NULL,
    KEY monitor_notification_due_idx (status, next_at, id),
    KEY monitor_notification_shop_idx (shop_id, id),
    KEY monitor_notification_category_idx (shop_id, alert_category, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
