-- Run after the existing voucher-order unique-index patch, before starting the new protocol.
CREATE TABLE IF NOT EXISTS seckill_inventory (
  voucher_id BIGINT UNSIGNED NOT NULL PRIMARY KEY,
  epoch BIGINT NOT NULL DEFAULT 1,
  mode VARCHAR(16) NOT NULL DEFAULT 'REBUILDING',
  reason VARCHAR(255),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS seckill_order_task (
  order_id BIGINT NOT NULL PRIMARY KEY,
  request_id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  user_id BIGINT UNSIGNED NOT NULL,
  voucher_id BIGINT UNSIGNED NOT NULL,
  epoch BIGINT NOT NULL,
  biz_status VARCHAR(16) NOT NULL,
  send_status VARCHAR(16) NOT NULL,
  redis_sync_status VARCHAR(16) NOT NULL,
  reason VARCHAR(255),
  deadline DATETIME(3) NOT NULL,
  send_next_at DATETIME(3) NOT NULL,
  check_next_at DATETIME(3) NOT NULL,
  redis_next_at DATETIME(3) NOT NULL,
  send_token VARCHAR(36),
  redis_token VARCHAR(36),
  send_attempts INT NOT NULL DEFAULT 0,
  redis_attempts INT NOT NULL DEFAULT 0,
  last_error VARCHAR(500),
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  UNIQUE KEY uk_request (user_id, voucher_id, request_id),
  KEY idx_send (biz_status, send_status, send_next_at, order_id),
  KEY idx_check (biz_status, check_next_at, order_id),
  KEY idx_redis (redis_sync_status, redis_next_at, order_id),
  KEY idx_voucher (voucher_id, biz_status)
) ENGINE=InnoDB;
