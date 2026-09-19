package com.hmdp.seckill;

import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Fail at startup rather than accepting orders with a missing invariant or undrained old writer. */
@Component
@RequiredArgsConstructor
public class SeckillSchemaVerifier implements InitializingBean {
    private final JdbcTemplate jdbc;

    @Override
    public void afterPropertiesSet() {
        jdbc.queryForList("SELECT stock_version FROM tb_seckill_voucher WHERE 1=0");
        jdbc.queryForList("SELECT event_id,event_version,order_id,publish_token,cache_token FROM seckill_order_outbox WHERE 1=0");
        jdbc.queryForList("SELECT lifecycle_managed,order_version,pay_amount,redeem_code,expires_at FROM tb_voucher_order WHERE 1=0");
        jdbc.queryForList("SELECT payment_no FROM coupon_payment WHERE 1=0");
        jdbc.queryForList("SELECT refund_no FROM coupon_refund WHERE 1=0");
        jdbc.queryForList("SELECT order_id FROM coupon_redemption WHERE 1=0");
        jdbc.queryForList("SELECT user_id FROM merchant_account WHERE 1=0");
        jdbc.queryForList("SELECT role FROM merchant_shop_member WHERE 1=0");
        jdbc.queryForList("SELECT pending FROM catalog_cache_task WHERE 1=0");
        Integer engines = jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables
                WHERE table_schema=DATABASE() AND engine='InnoDB'
                  AND table_name IN ('tb_seckill_voucher','tb_voucher_order','seckill_order_outbox','coupon_payment','coupon_refund','coupon_redemption','mock_payment_ledger','catalog_cache_task')
                """, Integer.class);
        var indexes = jdbc.queryForList("""
                SELECT index_name FROM information_schema.statistics
                WHERE table_schema=DATABASE() AND table_name='tb_voucher_order' AND non_unique=0
                GROUP BY index_name
                HAVING GROUP_CONCAT(column_name ORDER BY seq_in_index) IN ('active_user_id,voucher_id','voucher_id,active_user_id')
                """);
        Integer nonNull = jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema=DATABASE() AND table_name='tb_voucher_order'
                  AND column_name IN ('user_id','voucher_id') AND is_nullable='NO'
                """, Integer.class);
        if (!Integer.valueOf(8).equals(engines) || indexes.isEmpty() || !Integer.valueOf(2).equals(nonNull))
            throw new IllegalStateException("Seckill requires InnoDB tables and UNIQUE(active_user_id,voucher_id) with NOT NULL columns");
        Boolean legacy = jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM information_schema.tables
                WHERE table_schema=DATABASE() AND table_name='seckill_order_task')
                """, Boolean.class);
        if (Boolean.TRUE.equals(legacy)) {
            Long unfinished = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM seckill_order_task
                    WHERE biz_status='ACCEPTED' OR redis_sync_status='PENDING'
                    """, Long.class);
            if (unfinished != null && unfinished > 0)
                throw new IllegalStateException("Drain old seckill tasks and Redis synchronization before starting confirmed-order protocol");
        }
    }
}
