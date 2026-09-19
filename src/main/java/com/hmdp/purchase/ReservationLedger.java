package com.hmdp.purchase;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import java.util.List;

/** MySQL fencing and durable terminal decisions. Call lock/finish inside the business transaction. */
@Repository
@RequiredArgsConstructor
public class ReservationLedger {
    private final JdbcTemplate jdbc;
    public record Activity(long voucherId,long epoch,String state) {}
    public record Release(long id,long user,String request,long voucher,long epoch) {}
    public record Holder(long user,String request,long order,long version) {}
    public Activity activity(long voucher) {
        var rows=jdbc.query("SELECT voucher_id,epoch,state FROM coupon_reservation_activity WHERE voucher_id=?",
                (r,n)->new Activity(r.getLong(1),r.getLong(2),r.getString(3)),voucher);
        return rows.isEmpty()?null:rows.getFirst();
    }
    public Activity lock(long voucher) {
        return jdbc.queryForObject("SELECT voucher_id,epoch,state FROM coupon_reservation_activity WHERE voucher_id=? FOR UPDATE",
                (r,n)->new Activity(r.getLong(1),r.getLong(2),r.getString(3)),voucher);
    }
    public void register(long voucher) {
        jdbc.update("INSERT IGNORE INTO coupon_reservation_activity(voucher_id) SELECT voucher_id FROM tb_seckill_voucher WHERE voucher_id=?",voucher);
    }
    public void ready(long voucher,long epoch) {
        jdbc.update("UPDATE coupon_reservation_activity SET epoch=?,state='READY',reason=NULL,baseline_event_id=(SELECT COALESCE(MAX(event_id),0) FROM seckill_order_outbox WHERE voucher_id=? AND event_type='ORDER_CLOSED') WHERE voucher_id=?",epoch,voucher,voucher);
    }
    public void allocating(long voucher,long epoch) {
        jdbc.update("UPDATE coupon_reservation_activity SET epoch=?,state='RECOVERING' WHERE voucher_id=?",epoch,voucher);
    }
    public boolean coveredClose(long voucher,long order) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM seckill_order_outbox o JOIN coupon_reservation_activity a ON a.voucher_id=o.voucher_id WHERE o.order_id=? AND o.voucher_id=? AND o.event_type='ORDER_CLOSED' AND o.event_id<=a.baseline_event_id)",Boolean.class,order,voucher));
    }
    public void pause(long voucher,String reason) {
        jdbc.update("UPDATE coupon_reservation_activity SET state='PAUSED',reason=? WHERE voucher_id=?",reason,voucher);
    }
    public void release(PurchaseMessage message) {
        jdbc.update("""
            INSERT INTO coupon_reservation_outbox(user_id,request_id,voucher_id,epoch)
            VALUES (?,?,?,?) ON DUPLICATE KEY UPDATE id=id
            """,message.userId(),message.requestId(),message.voucherId(),message.epoch());
    }
    public List<Activity> activities(long after,int limit) {
        return jdbc.query("SELECT voucher_id,epoch,state FROM coupon_reservation_activity WHERE voucher_id>? ORDER BY voucher_id LIMIT ?",
                (r,n)->new Activity(r.getLong(1),r.getLong(2),r.getString(3)),after,limit);
    }
    public List<Release> releases(int limit) {
        return jdbc.query("SELECT id,user_id,request_id,voucher_id,epoch FROM coupon_reservation_outbox WHERE done_at IS NULL AND next_at<=NOW(3) ORDER BY next_at,id LIMIT ?",
                (r,n)->new Release(r.getLong(1),r.getLong(2),r.getString(3),r.getLong(4),r.getLong(5)),limit);
    }
    public void complete(long id) { jdbc.update("UPDATE coupon_reservation_outbox SET done_at=NOW(3),last_error=NULL WHERE id=?",id); }
    public void retry(long id,Exception error) {
        String text=error.toString();
        jdbc.update("UPDATE coupon_reservation_outbox SET attempts=attempts+1,next_at=TIMESTAMPADD(SECOND,5,NOW(3)),last_error=? WHERE id=? AND done_at IS NULL",
                text.substring(0,Math.min(500,text.length())),id);
    }
    public List<Holder> holders(long voucher) {
        return jdbc.query("""
            SELECT o.user_id,COALESCE((SELECT MIN(r.request_id) FROM coupon_purchase_request r
                WHERE r.order_id=o.id AND r.status='SUCCEEDED'),CONCAT('legacy-',o.id)),o.id,o.order_version
            FROM tb_voucher_order o
            WHERE o.voucher_id=? AND o.status<>4
            """,(r,n)->new Holder(r.getLong(1),r.getString(2),r.getLong(3),r.getLong(4)),voucher);
    }
    public Holder holder(long order) {
        var rows=jdbc.query("""
            SELECT o.user_id,COALESCE((SELECT MIN(r.request_id) FROM coupon_purchase_request r
                WHERE r.order_id=o.id AND r.status='SUCCEEDED'),CONCAT('legacy-',o.id)),o.id,o.order_version
            FROM tb_voucher_order o
            WHERE o.id=?
            """,(r,n)->new Holder(r.getLong(1),r.getString(2),r.getLong(3),r.getLong(4)),order);
        return rows.isEmpty()?null:rows.getFirst();
    }
    public int orderStatus(long order) { return jdbc.queryForObject("SELECT status FROM tb_voucher_order WHERE id=?",Integer.class,order); }
    public void cancelOld(long voucher,long epoch) {
        // Normally PROCESSING never commits; this also fences any operator-created incomplete ledger rows.
        jdbc.update("UPDATE coupon_purchase_request SET status='REJECTED',reason='EPOCH_REPLACED',finished_at=NOW(3) WHERE voucher_id=? AND reservation_epoch<? AND status='PROCESSING'",voucher,epoch);
    }
}
