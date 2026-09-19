package com.hmdp.purchase;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmdp.merchant.MerchantAccess;
import com.hmdp.trade.TradeException;
import lombok.RequiredArgsConstructor;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@Service
@RequiredArgsConstructor
public class PurchaseFailures {
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final MerchantAccess access;
    private final PurchasePublisher publisher;
    private final PurchaseProperties properties;

    public void store(ConsumerRecord<String,String> record) {
        Long user=null,voucher=null; String request=null;
        try {
            PurchaseMessage message=mapper.readValue(record.value(),PurchaseMessage.class);
            message.validate(); user=message.userId(); voucher=message.voucherId(); request=message.requestId();
        } catch (Exception ignored) { /* Keep malformed payloads for offline investigation. */ }
        jdbc.update("""
                INSERT INTO coupon_purchase_failure(dlt_partition,dlt_offset,message_key,payload,
                    source_topic,source_partition,source_offset,error_type,user_id,voucher_id,request_id)
                VALUES (?,?,?,?,?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE dlt_offset=dlt_offset
                """,record.partition(),record.offset(),record.key(),record.value(),
                header(record,"purchase-source-topic"),header(record,"purchase-source-partition"),
                header(record,"purchase-source-offset"),header(record,"purchase-error"),user,voucher,request);
    }
    public boolean needsReview(long user,String request) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM coupon_purchase_failure
                WHERE user_id=? AND request_id=? AND replayed_at IS NULL)
                """,Boolean.class,user,request));
    }
    public List<Map<String,Object>> list(long shop) {
        access.requireManage(shop);
        return jdbc.queryForList("""
                SELECT CAST(f.id AS CHAR) AS id,f.request_id AS requestId,CAST(f.voucher_id AS CHAR) AS voucherId,
                       f.error_type AS errorType,f.created_at AS createdAt,f.replayed_at AS replayedAt
                FROM coupon_purchase_failure f JOIN tb_voucher v ON v.id=f.voucher_id
                WHERE v.shop_id=? ORDER BY f.id DESC LIMIT 100
                """,shop);
    }
    public void replay(long shop,long id) {
        access.requireManage(shop);
        var rows=jdbc.queryForList("""
                SELECT f.message_key,f.payload FROM coupon_purchase_failure f
                JOIN tb_voucher v ON v.id=f.voucher_id WHERE f.id=? AND v.shop_id=?
                """,id,shop);
        if (rows.isEmpty()) throw TradeException.missing();
        var row=rows.getFirst();
        try {
            publisher.sendRaw((String)row.get("message_key"),(String)row.get("payload"))
                    .get(properties.getSendTimeoutMillis(),TimeUnit.MILLISECONDS);
            // Failure here permits a duplicate replay; request idempotency makes that safe.
            jdbc.update("UPDATE coupon_purchase_failure SET replayed_at=NOW(3) WHERE id=?",id);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt(); throw new TradeException(503,"重放结果待确认，请查询请求结果");
        } catch (Exception error) { throw new TradeException(503,"重放结果待确认，请查询请求结果"); }
    }
    private static String header(ConsumerRecord<?,?> record,String key) {
        var header=record.headers().lastHeader(key);
        return header==null?null:new String(header.value(),StandardCharsets.UTF_8);
    }
}
