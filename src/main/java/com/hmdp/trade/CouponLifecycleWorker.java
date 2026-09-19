package com.hmdp.trade;

import com.hmdp.config.SchedulerProperties;
import com.xxl.job.core.handler.annotation.XxlJob;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import java.util.concurrent.atomic.AtomicBoolean;

@Slf4j
@Component
@RequiredArgsConstructor
public class CouponLifecycleWorker {
    private final CouponTradeRepository repository;
    private final CouponOrderService orders;
    private final PaymentGateway gateway;
    private final CouponTradeProperties properties;
    private final SchedulerProperties scheduler;
    private final MeterRegistry metrics;
    private final AtomicBoolean closing=new AtomicBoolean(),checking=new AtomicBoolean(),refunding=new AtomicBoolean();

    @Scheduled(fixedDelayString="${hmdp.trade.scan-delay-ms:1000}",scheduler="seckillWorkerScheduler")
    public void scheduled() {
        if (scheduler.isLocalEnabled()) { closeExpired(); reconcilePayments(); refund(); }
    }
    @XxlJob("couponCloseExpiredJob")
    public void closeExpired() {
        if (!closing.compareAndSet(false,true)) return;
        try {
            for (long id:repository.expired(properties.batchSize())) {
                try { orders.closeExpired(id); count("close_checked"); }
                catch (RuntimeException error) { log.warn("order close deferred: orderId={}",id,error); count("close_error"); }
            }
        } finally { closing.set(false); }
    }
    @XxlJob("couponPaymentReconcileJob")
    public void reconcilePayments() {
        if (!properties.isMockPaymentEnabled() || !checking.compareAndSet(false,true)) return;
        try {
            for (var payment:repository.duePayments(properties.batchSize())) {
                try {
                    if (repository.claimCheck(payment.paymentNo())) orders.reconcilePayment(payment.paymentNo());
                } catch (RuntimeException error) { log.warn("payment check deferred: paymentNo={}",payment.paymentNo(),error); count("payment_check_error"); }
            }
        } finally { checking.set(false); }
    }
    @XxlJob("couponRefundJob")
    public void refund() {
        if (!properties.isMockPaymentEnabled() || !refunding.compareAndSet(false,true)) return;
        try {
            for (var candidate:repository.dueRefunds(properties.batchSize())) {
                var delivery=repository.claimRefund(candidate,Math.max(1,properties.getLeaseSeconds()));
                if (delivery==null) continue;
                try {
                    // Gateway effect is outside the order transaction and idempotent by refundNo.
                    gateway.refund(delivery.paymentNo(),delivery.refundNo(),delivery.amount());
                    if (orders.completeRefund(delivery)) count("refund_completed");
                } catch (RuntimeException error) {
                    repository.retryRefund(delivery,error.toString());
                    count("refund_retry");
                    log.warn("refund deferred: refundNo={}",delivery.refundNo(),error);
                }
            }
        } finally { refunding.set(false); }
    }
    private void count(String action) { metrics.counter("hmdp.coupon.lifecycle","action",action).increment(); }
}
