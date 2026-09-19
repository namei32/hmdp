-- Stop/drain every old seckill writer before applying this once-only migration.
-- tb_voucher_order must already have UNIQUE(user_id, voucher_id), both NOT NULL.
ALTER TABLE tb_seckill_voucher ADD COLUMN stock_version BIGINT UNSIGNED NOT NULL DEFAULT 0;

-- One immutable ORDER_CREATED event per committed order. Each destination has an
-- independent retry lease: Kafka outages cannot prevent Redis cache convergence.
CREATE TABLE IF NOT EXISTS seckill_order_outbox (
  order_id BIGINT NOT NULL PRIMARY KEY,
  user_id BIGINT UNSIGNED NOT NULL,
  voucher_id BIGINT UNSIGNED NOT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  publish_done_at DATETIME(3),
  publish_next_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  publish_token VARCHAR(36),
  publish_attempts INT NOT NULL DEFAULT 0,
  publish_error VARCHAR(500),
  cache_done_at DATETIME(3),
  cache_next_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  cache_token VARCHAR(36),
  cache_attempts INT NOT NULL DEFAULT 0,
  cache_error VARCHAR(500),
  KEY idx_publish (publish_done_at, publish_next_at, order_id),
  KEY idx_cache (cache_done_at, cache_next_at, order_id)
) ENGINE=InnoDB;
