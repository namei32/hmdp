-- Additive migration. Stop all old HTTP writers before switching the order creation protocol.
CREATE TABLE IF NOT EXISTS coupon_purchase_request (
    user_id BIGINT UNSIGNED NOT NULL,
    request_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    voucher_id BIGINT UNSIGNED NOT NULL,
    admitted_at BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL,
    order_id BIGINT NULL,
    reason VARCHAR(64) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    finished_at DATETIME(3) NULL,
    PRIMARY KEY (user_id,request_id),
    KEY idx_purchase_voucher(voucher_id,created_at),
    KEY idx_purchase_order(order_id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS coupon_purchase_failure (
    id BIGINT NOT NULL AUTO_INCREMENT,
    dlt_partition INT NOT NULL,
    dlt_offset BIGINT NOT NULL,
    message_key VARCHAR(128) NULL,
    payload MEDIUMTEXT NULL,
    source_topic VARCHAR(255) NULL,
    source_partition VARCHAR(20) NULL,
    source_offset VARCHAR(32) NULL,
    error_type VARCHAR(255) NULL,
    user_id BIGINT NULL,
    voucher_id BIGINT NULL,
    request_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    replayed_at DATETIME(3) NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_purchase_dlt(dlt_partition,dlt_offset),
    KEY idx_purchase_review(user_id,request_id,replayed_at),
    KEY idx_purchase_failure_voucher(voucher_id,id)
) ENGINE=InnoDB;
