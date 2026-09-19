package com.hmdp.seckill;

import lombok.RequiredArgsConstructor;
import com.hmdp.trade.CouponTradeProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

@Repository
@RequiredArgsConstructor
public class SeckillOrderRepository {
    private final JdbcTemplate jdbc;
    private final CouponTradeProperties tradeProperties;

    public record Purchase(long orderId, long userId, long voucherId) {}
    public record Inventory(long voucherId, int stock, long version,
                            long beginMillis, long endMillis, long observedMillis) {}
    public record Delivery(long eventId, Purchase purchase, String eventType, long version, int orderStatus, int attempts, String token) {}

    // Identifiers below are exclusively drawn from this enum, never from request input.
    public enum Destination {
        KAFKA("publish"), CACHE("cache");
        final String column;
        Destination(String column) { this.column = column; }
    }

    public Purchase purchase(long orderId) {
        return first(jdbc.query("SELECT id,user_id,voucher_id FROM tb_voucher_order WHERE id=?",
                (rs, n) -> new Purchase(rs.getLong(1), rs.getLong(2), rs.getLong(3)), orderId));
    }

    public Purchase userPurchase(long userId, long voucherId) {
        return first(jdbc.query("SELECT id,user_id,voucher_id FROM tb_voucher_order WHERE user_id=? AND voucher_id=? AND status<>4",
                (rs, n) -> new Purchase(rs.getLong(1), rs.getLong(2), rs.getLong(3)), userId, voucherId));
    }

    public Inventory inventory(long voucherId) {
        return first(jdbc.query("""
                SELECT voucher_id,stock,stock_version,
                       UNIX_TIMESTAMP(begin_time)*1000,UNIX_TIMESTAMP(end_time)*1000,
                       UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000
                FROM tb_seckill_voucher WHERE voucher_id=?
                """, (rs, n) -> new Inventory(rs.getLong(1), rs.getInt(2), rs.getLong(3),
                rs.getLong(4), rs.getLong(5), rs.getLong(6)), voucherId));
    }

    public void insertOrder(Purchase purchase) {
        int inserted=jdbc.update("""
                INSERT INTO tb_voucher_order(id,user_id,voucher_id,shop_id,title_snapshot,rules_snapshot,
                    pay_amount,use_begin_time,use_end_time,expires_at,lifecycle_managed,order_version,redeem_code)
                SELECT ?,?,v.id,v.shop_id,v.title,v.rules,v.pay_value,
                    COALESCE(s.use_begin_time,s.begin_time),COALESCE(s.use_end_time,TIMESTAMPADD(DAY,7,s.end_time)),
                    LEAST(TIMESTAMPADD(SECOND,?,NOW(3)),COALESCE(s.use_end_time,TIMESTAMPADD(DAY,7,s.end_time))),1,1,?
                FROM tb_voucher v JOIN tb_seckill_voucher s ON s.voucher_id=v.id
                WHERE v.id=? AND v.status=1 AND v.type=1 AND v.pay_value>0
                  AND COALESCE(s.use_end_time,TIMESTAMPADD(DAY,7,s.end_time))>NOW(3)
                """,purchase.orderId(),purchase.userId(),Math.max(1,tradeProperties.getPaymentSeconds()),
                UUID.randomUUID().toString().replace("-",""),purchase.voucherId());
        if (inserted!=1) throw new SeckillOrderTransaction.Unavailable();
    }

    public boolean decrement(long voucherId) {
        return jdbc.update("""
                UPDATE tb_seckill_voucher SET stock=stock-1,stock_version=stock_version+1
                WHERE voucher_id=? AND stock>0
                  AND begin_time<=CURRENT_TIMESTAMP(3) AND end_time>CURRENT_TIMESTAMP(3)
                """, voucherId) == 1;
    }

    /** Only used inside the creating transaction before any event is written. */
    public void discardUncommitted(Purchase purchase) {
        if (jdbc.update("DELETE FROM tb_voucher_order WHERE id=? AND user_id=? AND voucher_id=?",
                purchase.orderId(),purchase.userId(),purchase.voucherId()) != 1)
            throw new IllegalStateException("Cannot discard uncommitted order");
    }

    public void enqueue(Purchase purchase) {
        jdbc.update("""
                INSERT INTO seckill_order_outbox(order_id,user_id,voucher_id,event_type,event_version,order_status)
                SELECT id,user_id,voucher_id,'ORDER_CREATED',order_version,status FROM tb_voucher_order WHERE id=?
                """, purchase.orderId());
    }

    public void requestVoucherList(long orderId) {
        jdbc.update("""
                INSERT INTO catalog_cache_task(cache_name,cache_id)
                SELECT 'voucher_list',shop_id FROM tb_voucher_order WHERE id=? AND shop_id IS NOT NULL
                ON DUPLICATE KEY UPDATE generation=generation+1,next_at=NOW(3),lease_token=NULL
                """,orderId);
    }

    public List<Delivery> due(Destination destination, int limit) {
        String c = destination.column;
        return jdbc.query("SELECT event_id,order_id,user_id,voucher_id,event_type,event_version,order_status," + c + "_attempts FROM seckill_order_outbox "
                        + "WHERE " + c + "_done_at IS NULL AND " + c + "_next_at<=NOW(3) "
                        + "ORDER BY " + c + "_next_at,event_id LIMIT ?",
                (rs, n) -> new Delivery(rs.getLong(1),new Purchase(rs.getLong(2),rs.getLong(3),rs.getLong(4)),
                        rs.getString(5),rs.getLong(6),rs.getInt(7),rs.getInt(8),null), limit);
    }

    public Delivery claim(Destination destination, Delivery delivery, long leaseSeconds) {
        String c = destination.column;
        String token = UUID.randomUUID().toString();
        int changed = jdbc.update("UPDATE seckill_order_outbox SET " + c + "_token=?,"
                        + c + "_next_at=TIMESTAMPADD(SECOND,?,NOW(3))," + c + "_attempts=" + c + "_attempts+1 "
                        + "WHERE event_id=? AND " + c + "_done_at IS NULL AND " + c + "_next_at<=NOW(3)",
                token, leaseSeconds, delivery.eventId());
        return changed == 1 ? new Delivery(delivery.eventId(),delivery.purchase(),delivery.eventType(),delivery.version(),delivery.orderStatus(),delivery.attempts()+1,token) : null;
    }

    public boolean complete(Destination destination, Delivery delivery) {
        String c = destination.column;
        return jdbc.update("UPDATE seckill_order_outbox SET " + c + "_done_at=NOW(3),"
                        + c + "_token=NULL," + c + "_error=NULL WHERE event_id=? AND "
                        + c + "_done_at IS NULL AND " + c + "_token=?",
                delivery.eventId(), delivery.token()) == 1;
    }

    public void retry(Destination destination, Delivery delivery, long delaySeconds, String error) {
        String c = destination.column;
        jdbc.update("UPDATE seckill_order_outbox SET " + c + "_token=NULL,"
                        + c + "_next_at=TIMESTAMPADD(SECOND,?,NOW(3))," + c + "_error=? "
                        + "WHERE event_id=? AND " + c + "_done_at IS NULL AND " + c + "_token=?",
                delaySeconds, error.substring(0, Math.min(500, error.length())),
                delivery.eventId(), delivery.token());
    }

    private static <T> T first(List<T> rows) { return rows.isEmpty() ? null : rows.getFirst(); }
}
