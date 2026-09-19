-- Apply once, after 2026-09-12-seckill-order-outbox.sql, with old writers stopped.
-- Existing orders retain lifecycle_managed=0: no invented payment deadline or historical price.
ALTER TABLE tb_seckill_voucher
  ADD COLUMN total_stock INT NOT NULL DEFAULT 0,
  ADD COLUMN use_begin_time DATETIME(3) NULL,
  ADD COLUMN use_end_time DATETIME(3) NULL;
UPDATE tb_seckill_voucher s SET total_stock=stock+
  (SELECT COUNT(*) FROM tb_voucher_order o WHERE o.voucher_id=s.voucher_id AND o.status IN (1,2,3));

ALTER TABLE tb_voucher_order
  ADD COLUMN shop_id BIGINT UNSIGNED NULL,
  ADD COLUMN title_snapshot VARCHAR(255) NULL,
  ADD COLUMN rules_snapshot TEXT NULL,
  ADD COLUMN pay_amount BIGINT UNSIGNED NULL,
  ADD COLUMN use_begin_time DATETIME(3) NULL,
  ADD COLUMN use_end_time DATETIME(3) NULL,
  ADD COLUMN expires_at DATETIME(3) NULL,
  ADD COLUMN lifecycle_managed TINYINT NOT NULL DEFAULT 0,
  ADD COLUMN order_version BIGINT NOT NULL DEFAULT 0,
  ADD COLUMN redeem_code VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
  ADD COLUMN closed_reason VARCHAR(32) NULL,
  ADD COLUMN closed_at DATETIME(3) NULL,
  ADD UNIQUE KEY uk_redeem_code(redeem_code),
  ADD KEY idx_close(lifecycle_managed,status,expires_at,id),
  ADD KEY idx_user_orders(user_id,create_time,id);

ALTER TABLE seckill_order_outbox
  DROP PRIMARY KEY,
  ADD COLUMN event_id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY FIRST,
  ADD COLUMN event_type VARCHAR(32) NOT NULL DEFAULT 'ORDER_CREATED',
  ADD COLUMN event_version BIGINT NOT NULL DEFAULT 1,
  ADD COLUMN order_status INT NOT NULL DEFAULT 1,
  ADD UNIQUE KEY uk_order_event_version(order_id,event_version);

CREATE TABLE merchant_account (
  user_id BIGINT NOT NULL PRIMARY KEY,
  enabled BOOLEAN NOT NULL DEFAULT TRUE
) ENGINE=InnoDB;
CREATE TABLE merchant_shop_member (
  shop_id BIGINT NOT NULL,
  user_id BIGINT NOT NULL,
  role VARCHAR(16) NOT NULL,
  PRIMARY KEY(shop_id,user_id),
  KEY idx_member_user(user_id,shop_id)
) ENGINE=InnoDB;

CREATE TABLE coupon_payment (
  payment_no VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
  order_id BIGINT NOT NULL,
  amount BIGINT NOT NULL,
  state VARCHAR(20) NOT NULL DEFAULT 'PENDING',
  gateway_trade_no VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
  check_next_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  check_attempts INT NOT NULL DEFAULT 0,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  UNIQUE KEY uk_payment_order(order_id),
  UNIQUE KEY uk_gateway_trade(gateway_trade_no),
  KEY idx_payment_check(state,check_next_at)
) ENGINE=InnoDB;

CREATE TABLE coupon_refund (
  refund_no VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
  payment_no VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  order_id BIGINT NOT NULL,
  amount BIGINT NOT NULL,
  state VARCHAR(16) NOT NULL DEFAULT 'READY',
  lease_token VARCHAR(36),
  next_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  attempts INT NOT NULL DEFAULT 0,
  last_error VARCHAR(500),
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  completed_at DATETIME(3) NULL,
  UNIQUE KEY uk_refund_payment(payment_no),
  KEY idx_refund_due(state,next_at)
) ENGINE=InnoDB;

CREATE TABLE coupon_redemption (
  order_id BIGINT NOT NULL PRIMARY KEY,
  shop_id BIGINT NOT NULL,
  operator_id BIGINT NOT NULL,
  redeemed_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
) ENGINE=InnoDB;

-- A durable simulation of an external provider. Its transactions are independent
-- of order transactions so capture/ACK loss and refund retries can be exercised.
CREATE TABLE mock_payment_ledger (
  payment_no VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
  trade_no VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  amount BIGINT NOT NULL,
  state VARCHAR(16) NOT NULL DEFAULT 'CAPTURED',
  refund_no VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
  captured_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  refunded_at DATETIME(3) NULL,
  UNIQUE KEY uk_mock_trade(trade_no),
  UNIQUE KEY uk_mock_refund(refund_no)
) ENGINE=InnoDB;

CREATE TABLE catalog_cache_task (
  cache_name VARCHAR(32) NOT NULL,
  cache_id BIGINT NOT NULL,
  generation BIGINT NOT NULL DEFAULT 1,
  applied_generation BIGINT NOT NULL DEFAULT 0,
  pending TINYINT GENERATED ALWAYS AS (generation > applied_generation) STORED,
  lease_token VARCHAR(36),
  next_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY(cache_name,cache_id),
  KEY idx_catalog_due(pending,next_at)
) ENGINE=InnoDB;
