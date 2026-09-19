package com.hmdp.trade;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

@Repository
@RequiredArgsConstructor
public class CouponTradeRepository {
    private final JdbcTemplate jdbc;
    public static final int UNPAID=1, PAID=2, USED=3, CLOSED=4;

    public record Order(long id, long userId, long voucherId, Long shopId, String title, String rules,
                        Long amount, int status, long version, LocalDateTime expiresAt,
                        LocalDateTime useBegin, LocalDateTime useEnd, String redeemCode,
                        boolean managed, String closedReason, LocalDateTime createdAt) {}
    public record Payment(String paymentNo, @com.fasterxml.jackson.annotation.JsonFormat(shape=com.fasterxml.jackson.annotation.JsonFormat.Shape.STRING) long orderId, long amount, String state, String tradeNo) {}
    public record Detail(Order order, Payment payment) {}
    public record Refund(String refundNo, String paymentNo, long orderId, long amount, String state,
                         String token, int attempts) {}
    private static final RowMapper<Order> ORDER = (rs,n) -> new Order(rs.getLong("id"),rs.getLong("user_id"),
            rs.getLong("voucher_id"),rs.getObject("shop_id",Long.class),rs.getString("title_snapshot"),
            rs.getString("rules_snapshot"),rs.getObject("pay_amount",Long.class),rs.getInt("status"),
            rs.getLong("order_version"),rs.getObject("expires_at",LocalDateTime.class),
            rs.getObject("use_begin_time",LocalDateTime.class),rs.getObject("use_end_time",LocalDateTime.class),
            rs.getString("redeem_code"),rs.getBoolean("lifecycle_managed"),rs.getString("closed_reason"),rs.getObject("create_time",LocalDateTime.class));
    private static final RowMapper<Payment> PAYMENT = (rs,n) -> new Payment(rs.getString("payment_no"),
            rs.getLong("order_id"),rs.getLong("amount"),rs.getString("state"),rs.getString("gateway_trade_no"));
    private static final RowMapper<Refund> REFUND = (rs,n) -> new Refund(rs.getString("refund_no"),
            rs.getString("payment_no"),rs.getLong("order_id"),rs.getLong("amount"),rs.getString("state"),
            rs.getString("lease_token"),rs.getInt("attempts"));

    public LocalDateTime now() { return jdbc.queryForObject("SELECT CURRENT_TIMESTAMP(3)",LocalDateTime.class); }
    public Order order(long id) { return first(jdbc.query("SELECT * FROM tb_voucher_order WHERE id=?",ORDER,id)); }
    public Order lockOrder(long id) { return first(jdbc.query("SELECT * FROM tb_voucher_order WHERE id=? FOR UPDATE",ORDER,id)); }
    public Detail detail(long id) {
        return first(jdbc.query("""
                SELECT o.*,p.payment_no,p.amount AS payment_amount,p.state AS payment_state,p.gateway_trade_no
                FROM tb_voucher_order o LEFT JOIN coupon_payment p ON p.order_id=o.id WHERE o.id=?
                """,(rs,n)->new Detail(ORDER.mapRow(rs,n),rs.getString("payment_no")==null?null:
                        new Payment(rs.getString("payment_no"),rs.getLong("id"),rs.getLong("payment_amount"),
                                rs.getString("payment_state"),rs.getString("gateway_trade_no"))),id));
    }
    public List<Order> orders(long userId, Order cursor, int limit) {
        if (cursor==null) return jdbc.query("SELECT * FROM tb_voucher_order WHERE user_id=? ORDER BY create_time DESC,id DESC LIMIT ?",ORDER,userId,limit);
        return jdbc.query("""
                SELECT * FROM tb_voucher_order WHERE user_id=? AND (create_time<? OR (create_time=? AND id<?))
                ORDER BY create_time DESC,id DESC LIMIT ?
                """,ORDER,userId,cursor.createdAt(),cursor.createdAt(),cursor.id(),limit);
    }
    public Order byCode(String code) {
        return first(jdbc.query("SELECT * FROM tb_voucher_order WHERE redeem_code=?",ORDER,code));
    }
    public Payment payment(String paymentNo) {
        return first(jdbc.query("SELECT * FROM coupon_payment WHERE payment_no=?",PAYMENT,paymentNo));
    }
    public Payment paymentForOrder(long orderId) {
        return first(jdbc.query("SELECT * FROM coupon_payment WHERE order_id=?",PAYMENT,orderId));
    }
    public Payment lockPayment(String paymentNo) {
        return first(jdbc.query("SELECT * FROM coupon_payment WHERE payment_no=? FOR UPDATE",PAYMENT,paymentNo));
    }
    public Payment createPayment(Order order) {
        String paymentNo=UUID.randomUUID().toString();
        jdbc.update("INSERT INTO coupon_payment(payment_no,order_id,amount) VALUES (?,?,?)",
                paymentNo,order.id(),order.amount());
        return payment(paymentNo);
    }
    public boolean transition(long orderId, int from, int to, String reason) {
        String timestamp = to==PAID ? "pay_time=NOW(3)," : to==USED ? "use_time=NOW(3)," : "closed_at=NOW(3),closed_reason=?,";
        Object[] args = to==CLOSED ? new Object[]{to,reason,orderId,from} : new Object[]{to,orderId,from};
        return jdbc.update("UPDATE tb_voucher_order SET status=?,"+timestamp+
                "order_version=order_version+1 WHERE id=? AND status=? AND lifecycle_managed=1",args)==1;
    }
    public void lockInventoryFence(long voucherId) {
        jdbc.queryForList("SELECT voucher_id FROM coupon_reservation_activity WHERE voucher_id=? FOR UPDATE",voucherId);
    }
    public void returnStock(long voucherId) {
        if (jdbc.update("UPDATE tb_seckill_voucher SET stock=stock+1,stock_version=stock_version+1 WHERE voucher_id=? AND stock<total_stock",voucherId)!=1)
            throw new IllegalStateException("stock conservation violated");
    }
    public void paid(Payment payment, String tradeNo, boolean refundRequired) {
        jdbc.update("UPDATE coupon_payment SET state=?,gateway_trade_no=?,updated_at=NOW(3) WHERE payment_no=? AND state='PENDING'",
                refundRequired?"REFUND_PENDING":"SUCCEEDED",tradeNo,payment.paymentNo());
    }
    public void enqueue(long orderId, String type) {
        jdbc.update("""
                INSERT INTO seckill_order_outbox(order_id,user_id,voucher_id,event_type,event_version,order_status)
                SELECT id,user_id,voucher_id,?,order_version,status FROM tb_voucher_order WHERE id=?
                """,type,orderId);
    }
    public void bump(long orderId) {
        jdbc.update("UPDATE tb_voucher_order SET order_version=order_version+1 WHERE id=?",orderId);
    }
    public void requestRefund(Payment payment) {
        jdbc.update("INSERT INTO coupon_refund(refund_no,payment_no,order_id,amount) VALUES (?,?,?,?)",
                UUID.randomUUID().toString(),payment.paymentNo(),payment.orderId(),payment.amount());
    }
    public List<Long> expired(int limit) {
        return jdbc.queryForList("""
                SELECT id FROM tb_voucher_order WHERE lifecycle_managed=1 AND status=1 AND expires_at<=NOW(3)
                ORDER BY expires_at,id LIMIT ?
                """,Long.class,limit);
    }
    public List<Payment> duePayments(int limit) {
        return jdbc.query("SELECT * FROM coupon_payment WHERE state='PENDING' AND check_next_at<=NOW(3) ORDER BY check_next_at LIMIT ?",PAYMENT,limit);
    }
    public boolean claimCheck(String paymentNo) {
        return jdbc.update("""
                UPDATE coupon_payment SET check_next_at=TIMESTAMPADD(SECOND,LEAST(3600,5*POW(2,LEAST(check_attempts,10))),NOW(3)),check_attempts=check_attempts+1
                WHERE payment_no=? AND state='PENDING' AND check_next_at<=NOW(3)
                """,paymentNo)==1;
    }
    public List<Refund> dueRefunds(int limit) {
        return jdbc.query("SELECT * FROM coupon_refund WHERE state='READY' AND next_at<=NOW(3) ORDER BY next_at LIMIT ?",REFUND,limit);
    }
    public Refund claimRefund(Refund refund,int seconds) {
        String token=UUID.randomUUID().toString();
        int changed=jdbc.update("""
                UPDATE coupon_refund SET lease_token=?,next_at=TIMESTAMPADD(SECOND,?,NOW(3)),attempts=attempts+1
                WHERE refund_no=? AND state='READY' AND next_at<=NOW(3)
                """,token,seconds,refund.refundNo());
        return changed==1 ? new Refund(refund.refundNo(),refund.paymentNo(),refund.orderId(),refund.amount(),"READY",token,refund.attempts()+1):null;
    }
    public Refund lockRefund(String id) {
        return first(jdbc.query("SELECT * FROM coupon_refund WHERE refund_no=? FOR UPDATE",REFUND,id));
    }
    public void finishRefund(Refund refund) {
        jdbc.update("UPDATE coupon_refund SET state='SUCCEEDED',completed_at=NOW(3),lease_token=NULL,last_error=NULL WHERE refund_no=?",refund.refundNo());
        jdbc.update("UPDATE coupon_payment SET state='REFUNDED',updated_at=NOW(3) WHERE payment_no=? AND state='REFUND_PENDING'",refund.paymentNo());
    }
    public void retryRefund(Refund refund,String error) {
        jdbc.update("""
                UPDATE coupon_refund SET lease_token=NULL,next_at=TIMESTAMPADD(SECOND,?,NOW(3)),last_error=?
                WHERE refund_no=? AND state='READY' AND lease_token=?
                """,Math.min(30,1L<<Math.min(refund.attempts(),5)),error.substring(0,Math.min(500,error.length())),
                refund.refundNo(),refund.token());
    }
    public void redeem(Order order,long operator) {
        jdbc.update("INSERT INTO coupon_redemption(order_id,shop_id,operator_id) VALUES (?,?,?)",order.id(),order.shopId(),operator);
    }
    private static <T> T first(List<T> rows) { return rows.isEmpty()?null:rows.getFirst(); }
}
