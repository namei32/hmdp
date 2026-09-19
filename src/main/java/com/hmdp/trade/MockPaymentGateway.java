package com.hmdp.trade;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.UUID;

@Component
public class MockPaymentGateway implements PaymentGateway {
    private final JdbcTemplate jdbc;
    private final CouponTradeProperties properties;
    private final TransactionTemplate transaction;

    public MockPaymentGateway(JdbcTemplate jdbc, CouponTradeProperties properties, PlatformTransactionManager manager) {
        this.jdbc=jdbc; this.properties=properties;
        transaction=new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.setTimeout(3);
    }
    private void enabled() {
        if (!properties.isMockPaymentEnabled()) throw new TradeException(404,"模拟支付未启用");
    }
    @Override public Receipt capture(CouponTradeRepository.Payment payment) {
        enabled();
        return transaction.execute(status -> {
            jdbc.update("""
                    INSERT INTO mock_payment_ledger(payment_no,trade_no,amount) VALUES (?,?,?)
                    ON DUPLICATE KEY UPDATE payment_no=mock_payment_ledger.payment_no
                    """,payment.paymentNo(),UUID.randomUUID().toString(),payment.amount());
            Receipt receipt=find(payment.paymentNo());
            if (receipt==null || receipt.amount()!=payment.amount()) throw TradeException.conflict("支付金额不匹配");
            return receipt;
        });
    }
    @Override public Receipt find(String paymentNo) {
        enabled();
        var rows=jdbc.query("SELECT payment_no,trade_no,amount,state FROM mock_payment_ledger WHERE payment_no=?",
                (rs,n)->new Receipt(rs.getString(1),rs.getString(2),rs.getLong(3),rs.getString(4)),paymentNo);
        return rows.isEmpty()?null:rows.getFirst();
    }
    @Override public void refund(String paymentNo,String refundNo,long amount) {
        enabled();
        transaction.executeWithoutResult(status -> {
            var rows=jdbc.queryForList("SELECT * FROM mock_payment_ledger WHERE payment_no=? FOR UPDATE",paymentNo);
            if (rows.isEmpty()) throw TradeException.missing();
            var row=rows.getFirst();
            if (((Number)row.get("amount")).longValue()!=amount) throw TradeException.conflict("退款金额不匹配");
            if ("REFUNDED".equals(row.get("state"))) {
                if (!refundNo.equals(row.get("refund_no"))) throw TradeException.conflict("退款流水不匹配");
                return;
            }
            jdbc.update("UPDATE mock_payment_ledger SET state='REFUNDED',refund_no=?,refunded_at=NOW(3) WHERE payment_no=?",
                    refundNo,paymentNo);
        });
    }
}
