package com.hmdp.purchase;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class PurchaseRequestRepository {
    private final JdbcTemplate jdbc;
    public record Request(String id, long userId, long voucherId, String status, Long orderId, String reason) {
        public boolean terminal() { return !"PROCESSING".equals(status); }
        public PurchaseResult result() {
            return new PurchaseResult(id, status, orderId == null ? null : orderId.toString(), reason,
                    "SUCCEEDED".equals(status) ? "订单已创建，请查看订单状态" : switch (reason == null ? "" : reason) {
                        case "USER_CANCELLED" -> "本次抢购请求已取消";
                        case "EPOCH_REPLACED" -> "活动库存恢复，本次未建单请求已终止，请重新抢购";
                        case "ALREADY_PURCHASED" -> "您已持有该优惠券的有效订单";
                        case "QUEUE_EXPIRED" -> "等待时间过长，本次抢购未成立";
                        case "OUTSIDE_ACTIVITY", "INVALID_ADMISSION_TIME" -> "不在可参与的活动时间内";
                        case "VOUCHER_NOT_FOUND", "VOUCHER_UNAVAILABLE" -> "优惠券已不可购买";
                        default -> "库存不足或活动已变更，本次抢购未成立";
                    });
        }
    }
    public Request find(long user, String id) { return select(user, id, false); }
    public Request lock(PurchaseMessage message) {
        jdbc.update("""
                INSERT INTO coupon_purchase_request(user_id,request_id,voucher_id,admitted_at,reservation_epoch,status)
                VALUES (?,?,?,?,?,'PROCESSING') ON DUPLICATE KEY UPDATE request_id=request_id
                """, message.userId(), message.requestId(), message.voucherId(), message.admittedAt(),message.epoch());
        Request request = select(message.userId(), message.requestId(), true);
        if (request == null || request.voucherId() != message.voucherId())
            throw new IllegalArgumentException("Idempotency-Key is already bound to another voucher");
        return request;
    }
    private Request select(long user, String id, boolean lock) {
        var values = jdbc.query("SELECT request_id,user_id,voucher_id,status,order_id,reason FROM coupon_purchase_request "
                        + "WHERE user_id=? AND request_id=?" + (lock ? " FOR UPDATE" : ""),
                (rs, n) -> new Request(rs.getString(1),rs.getLong(2),rs.getLong(3),rs.getString(4),
                        rs.getObject(5,Long.class),rs.getString(6)), user,id);
        return values.isEmpty() ? null : values.getFirst();
    }
    public PurchaseResult finish(PurchaseMessage message, Long order, String reason) {
        int changed = jdbc.update("""
                UPDATE coupon_purchase_request SET status=?,order_id=?,reason=?,finished_at=NOW(3)
                WHERE user_id=? AND request_id=? AND voucher_id=? AND status='PROCESSING'
                """, order == null ? "REJECTED" : "SUCCEEDED", order, reason,
                message.userId(),message.requestId(),message.voucherId());
        if (changed != 1) throw new IllegalStateException("Purchase request transition failed");
        return find(message.userId(), message.requestId()).result();
    }
    public long now() {
        return jdbc.queryForObject("SELECT CAST(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000 AS UNSIGNED)",Long.class);
    }
    public boolean decrement(PurchaseMessage message) {
        return jdbc.update("""
                UPDATE tb_seckill_voucher SET stock=stock-1,stock_version=stock_version+1
                WHERE voucher_id=? AND stock>0
                  AND UNIX_TIMESTAMP(begin_time)*1000<=? AND UNIX_TIMESTAMP(end_time)*1000>?
                """,message.voucherId(),message.admittedAt(),message.admittedAt()) == 1;
    }
}
