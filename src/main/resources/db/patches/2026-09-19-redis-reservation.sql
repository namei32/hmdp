-- Apply once after 2026-09-18-kafka-purchase.sql, with all old purchase writers stopped.
-- Closed orders release qualification; paid/used/refund-history orders remain disqualifying.
ALTER TABLE tb_voucher_order
  DROP INDEX uk_user_voucher,
  ADD COLUMN active_user_id BIGINT UNSIGNED GENERATED ALWAYS AS
    (CASE WHEN status <> 4 THEN user_id ELSE NULL END) STORED,
  ADD UNIQUE KEY uk_user_voucher(active_user_id,voucher_id);
ALTER TABLE coupon_purchase_request ADD COLUMN reservation_epoch BIGINT NOT NULL DEFAULT 0;
CREATE TABLE coupon_reservation_activity (
  voucher_id BIGINT NOT NULL PRIMARY KEY,
  epoch BIGINT NOT NULL DEFAULT 1,
  state VARCHAR(16) NOT NULL DEFAULT 'NEW',
  baseline_event_id BIGINT NOT NULL DEFAULT 0,
  reason VARCHAR(255) NULL,
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3)
) ENGINE=InnoDB;
CREATE TABLE coupon_reservation_outbox (
  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
  user_id BIGINT NOT NULL,
  request_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  voucher_id BIGINT NOT NULL,
  epoch BIGINT NOT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  next_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  done_at DATETIME(3) NULL,
  attempts INT NOT NULL DEFAULT 0,
  last_error VARCHAR(500) NULL,
  UNIQUE KEY uk_reservation_release(user_id,request_id,voucher_id,epoch),
  KEY idx_reservation_due(done_at,next_at,id)
) ENGINE=InnoDB;
