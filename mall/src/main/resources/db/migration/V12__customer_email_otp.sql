ALTER TABLE customer_account
    ADD COLUMN email VARCHAR(254) NULL,
    ADD UNIQUE KEY uk_customer_account_email (email);

CREATE TABLE customer_captcha (
    id CHAR(36) PRIMARY KEY,
    code_hmac CHAR(64) NOT NULL,
    request_ip VARCHAR(64) NOT NULL,
    expires_at TIMESTAMP(6) NOT NULL,
    consumed_at TIMESTAMP(6) NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    KEY customer_captcha_expires_idx (expires_at)
) ENGINE=InnoDB;

CREATE TABLE customer_email_quota (
    email VARCHAR(254) PRIMARY KEY,
    last_sent_at TIMESTAMP(6) NULL,
    day_bucket CHAR(10) NOT NULL,
    day_count INT NOT NULL DEFAULT 0,
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
) ENGINE=InnoDB;

CREATE TABLE customer_email_otp (
    id CHAR(36) PRIMARY KEY,
    email VARCHAR(254) NOT NULL,
    purpose VARCHAR(16) NOT NULL,
    subject_customer_id CHAR(36) NULL,
    subject_session_version BIGINT NULL,
    code_hmac CHAR(64) NOT NULL,
    request_ip VARCHAR(64) NOT NULL,
    status VARCHAR(16) NOT NULL,
    attempts INT NOT NULL DEFAULT 0,
    max_attempts INT NOT NULL DEFAULT 5,
    expires_at TIMESTAMP(6) NOT NULL,
    consumed_at TIMESTAMP(6) NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    KEY customer_email_otp_active_idx (email, purpose, status, created_at),
    KEY customer_email_otp_expires_idx (expires_at)
) ENGINE=InnoDB;
