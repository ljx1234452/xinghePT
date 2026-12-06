CREATE TABLE fulfillment_exception_case (
    order_number CHAR(36) PRIMARY KEY,
    shop_id VARCHAR(32) NOT NULL,
    exception_kind VARCHAR(32) NOT NULL,
    status VARCHAR(16) NOT NULL,
    first_detected_at TIMESTAMP(6) NOT NULL,
    last_detected_at TIMESTAMP(6) NOT NULL,
    escalation_due_at TIMESTAMP(6) NOT NULL,
    claimed_by VARCHAR(254) NULL,
    claimed_at TIMESTAMP(6) NULL,
    buyer_progress_code VARCHAR(32) NULL,
    next_reply_at TIMESTAMP(6) NULL,
    initial_notify_event_key VARCHAR(128) NOT NULL,
    escalation_notify_event_key VARCHAR(128) NOT NULL,
    escalated_at TIMESTAMP(6) NULL,
    escalation_level TINYINT NOT NULL DEFAULT 0,
    resolved_at TIMESTAMP(6) NULL,
    resolution_kind VARCHAR(16) NULL,
    resolution_ref VARCHAR(80) NULL,
    UNIQUE KEY exception_initial_event_idx (initial_notify_event_key),
    UNIQUE KEY exception_escalation_event_idx (escalation_notify_event_key),
    KEY exception_shop_status_due_idx (shop_id, status, escalation_due_at),
    KEY exception_status_due_idx (status, escalation_due_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

ALTER TABLE shop_payment_settings
    ADD COLUMN backup_notify_webhook_url VARCHAR(500) NULL;

ALTER TABLE monitor_notification
    ADD COLUMN event_key VARCHAR(128) NULL,
    ADD UNIQUE KEY monitor_notification_event_idx (event_key);
