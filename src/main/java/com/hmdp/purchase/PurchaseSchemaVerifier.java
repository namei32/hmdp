package com.hmdp.purchase;

import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class PurchaseSchemaVerifier implements InitializingBean {
    private final JdbcTemplate jdbc;
    @Override public void afterPropertiesSet() {
        jdbc.queryForList("SELECT epoch,state,baseline_event_id FROM coupon_reservation_activity WHERE 1=0");
        jdbc.queryForList("SELECT epoch,done_at FROM coupon_reservation_outbox WHERE 1=0");
        jdbc.queryForList("SELECT reservation_epoch FROM coupon_purchase_request WHERE 1=0");
        jdbc.queryForList("SELECT user_id,request_id,voucher_id,status,order_id,admitted_at FROM coupon_purchase_request WHERE 1=0");
        jdbc.queryForList("SELECT dlt_partition,dlt_offset,payload,replayed_at FROM coupon_purchase_failure WHERE 1=0");
        Integer engines=jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND engine='InnoDB'
                AND table_name IN ('coupon_purchase_request','coupon_purchase_failure','coupon_reservation_activity','coupon_reservation_outbox')
                """,Integer.class);
        var unique=jdbc.queryForList("""
                SELECT index_name FROM information_schema.statistics WHERE table_schema=DATABASE()
                AND table_name='coupon_purchase_request' AND non_unique=0 GROUP BY index_name
                HAVING GROUP_CONCAT(column_name ORDER BY seq_in_index)='user_id,request_id'
                """);
        if (!Integer.valueOf(4).equals(engines) || unique.isEmpty())
            throw new IllegalStateException("Apply 2026-09-19-redis-reservation.sql; request tables must use InnoDB and unique request identities");
    }
}
