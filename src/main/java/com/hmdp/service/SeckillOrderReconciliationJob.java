package com.hmdp.service;

import com.hmdp.config.SeckillReconciliationProperties;
import com.hmdp.config.SchedulerProperties;
import com.hmdp.entity.MessageOutbox;
import com.hmdp.entity.SeckillVoucher;
import com.hmdp.entity.VoucherOrder;
import com.hmdp.messaging.KafkaTopics;
import com.hmdp.messaging.MessageOutboxStatus;
import com.hmdp.monitoring.HmdpMetrics;
import com.xxl.job.core.handler.annotation.XxlJob;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.List;
import java.util.Objects;

@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(
        prefix = "hmdp.seckill.legacy-reconciliation",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = false)
public class SeckillOrderReconciliationJob {

    private final SeckillReconciliationProperties properties;
    private final SeckillOrderConsistencyService consistencyService;
    private final MessageOutboxService messageOutboxService;
    private final IVoucherOrderService voucherOrderService;
    private final ISeckillVoucherService seckillVoucherService;
    private final HmdpMetrics hmdpMetrics;
    private final SchedulerProperties schedulerProperties;

    @Scheduled(fixedDelayString = "${hmdp.seckill.reconciliation.fixed-delay:60000}")
    public void reconcileByLocalScheduler() {
        if (!schedulerProperties.isLocalEnabled()) {
            log.debug("skip local seckill reconciliation scheduler because hmdp.scheduler.local-enabled=false");
            return;
        }
        reconcile();
    }

    @XxlJob("seckillOrderReconciliationJob")
    public void reconcileByXxlJob() {
        reconcile();
    }

    public void reconcile() {
        try {
            ReconciliationReport report = new ReconciliationReport();
            reconcilePendingOrders(report);
            reconcileStaleOutboxMessages(report);
            reconcileDatabaseOrdersToRedis(report);
            recordMetrics(report);
            if (report.hasChanges()) {
                log.warn("秒杀对账完成: {}", report);
            } else {
                log.debug("秒杀对账完成，未发现异常");
            }
        } catch (Exception e) {
            log.error("秒杀对账任务执行失败", e);
        }
    }

    private void recordMetrics(ReconciliationReport report) {
        hmdpMetrics.recordSeckillReconciliation("persisted_pending_repaired", report.persistedPendingRepaired);
        hmdpMetrics.recordSeckillReconciliation("pending_compensated", report.pendingCompensated);
        hmdpMetrics.recordSeckillReconciliation("pending_outbox_requeued", report.pendingOutboxRequeued);
        hmdpMetrics.recordSeckillReconciliation("stale_outbox_requeued", report.staleOutboxRequeued);
        hmdpMetrics.recordSeckillReconciliation("redis_order_set_repaired", report.redisOrderSetRepaired);
        hmdpMetrics.recordSeckillReconciliation("pending_awaiting_consumption", report.pendingAwaitingConsumption);
        hmdpMetrics.recordSeckillReconciliation("pending_manual_review", report.pendingManualReview);
    }

    void reconcilePendingOrders(ReconciliationReport report) {
        List<SeckillOrderConsistencyService.PendingSeckillOrder> pendingOrders =
                consistencyService.scanStalePendingOrders(
                        properties.getPendingStaleSeconds(),
                        properties.getMaxPendingKeys(),
                        properties.getScanCount());

        for (SeckillOrderConsistencyService.PendingSeckillOrder pendingOrder : pendingOrders) {
            VoucherOrder dbOrder = voucherOrderService.getById(pendingOrder.orderId());
            if (matchesPendingOrder(dbOrder, pendingOrder)) {
                repairRedisOrderSet(dbOrder);
                consistencyService.markPersisted(dbOrder.getId());
                report.persistedPendingRepaired++;
                continue;
            }
            if (dbOrder != null) {
                log.error("pending 与同 orderId 的数据库订单不一致，跳过自动处理: pending={}, dbOrder={}",
                        pendingOrder, dbOrder);
                report.pendingManualReview++;
                continue;
            }

            VoucherOrder existingUserOrder = voucherOrderService.findByUserIdAndVoucherId(
                    pendingOrder.userId(), pendingOrder.voucherId());
            if (existingUserOrder != null) {
                consistencyService.compensateDuplicateReservation(
                        pendingOrder.voucherId(),
                        pendingOrder.userId(),
                        pendingOrder.orderId(),
                        "RECONCILE_DUPLICATE_USER_VOUCHER");
                consistencyService.recordOrderInRedis(pendingOrder.voucherId(), pendingOrder.userId());
                report.pendingCompensated++;
                continue;
            }

            MessageOutbox outbox = messageOutboxService.findLatest(
                    KafkaTopics.SECKILL_ORDER,
                    String.valueOf(pendingOrder.orderId()));
            if (outbox == null) {
                if (SeckillOrderConsistencyService.STATUS_SENT.equals(pendingOrder.status())) {
                    log.error("pending 已是 SENT 但 outbox 缺失，保留预约并转人工核查: orderId={}",
                            pendingOrder.orderId());
                    report.pendingManualReview++;
                    continue;
                }
                consistencyService.compensateReservation(
                        pendingOrder.voucherId(),
                        pendingOrder.userId(),
                        pendingOrder.orderId(),
                        "RECONCILE_NO_DB_NO_OUTBOX");
                report.pendingCompensated++;
                continue;
            }

            if (MessageOutboxStatus.SENT.equals(outbox.getStatus())) {
                log.warn("消息已发送但订单尚未落库，继续等待消费而不补偿: orderId={}, outboxId={}",
                        pendingOrder.orderId(), outbox.getId());
                report.pendingAwaitingConsumption++;
                continue;
            }
            if (MessageOutboxStatus.DEAD.equals(outbox.getStatus())) {
                log.error("outbox 已进入 DEAD，保留预约并转人工核查: orderId={}, outboxId={}",
                        pendingOrder.orderId(), outbox.getId());
                report.pendingManualReview++;
                continue;
            }

            if (messageOutboxService.requeueNow(outbox)) {
                report.pendingOutboxRequeued++;
                log.warn("秒杀 pending 已超时但 outbox 仍未完成，已触发重试: orderId={}, outboxId={}, status={}",
                        pendingOrder.orderId(), outbox.getId(), outbox.getStatus());
            }
        }
    }

    void reconcileStaleOutboxMessages(ReconciliationReport report) {
        List<MessageOutbox> staleMessages = messageOutboxService.findStaleUnsentMessages(
                KafkaTopics.SECKILL_ORDER,
                properties.getOutboxStaleSeconds(),
                properties.getMaxOutboxRows());
        for (MessageOutbox message : staleMessages) {
            if (messageOutboxService.requeueNow(message)) {
                report.staleOutboxRequeued++;
                log.warn("秒杀 outbox 长时间未发送成功，已重新放回待发送队列: id={}, key={}, status={}, retryCount={}",
                        message.getId(), message.getMessageKey(), message.getStatus(), message.getRetryCount());
            }
        }
    }

    void reconcileDatabaseOrdersToRedis(ReconciliationReport report) {
        List<Long> seckillVoucherIds = loadSeckillVoucherIds();
        if (seckillVoucherIds.isEmpty()) {
            return;
        }
        List<VoucherOrder> orders = voucherOrderService.lambdaQuery()
                .in(VoucherOrder::getVoucherId, seckillVoucherIds)
                .orderByDesc(VoucherOrder::getCreateTime)
                .last("LIMIT " + Math.max(properties.getDbOrderCheckLimit(), 1))
                .list();

        for (VoucherOrder order : orders) {
            if (order.getVoucherId() == null || order.getUserId() == null) {
                continue;
            }
            if (consistencyService.isOrderRecordedInRedis(order.getVoucherId(), order.getUserId())) {
                continue;
            }
            repairRedisOrderSet(order);
            report.redisOrderSetRepaired++;
            log.warn("DB 中存在秒杀订单但 Redis 已购集合缺失，已修复: orderId={}, userId={}, voucherId={}",
                    order.getId(), order.getUserId(), order.getVoucherId());
        }
    }

    private List<Long> loadSeckillVoucherIds() {
        List<SeckillVoucher> vouchers = seckillVoucherService.lambdaQuery()
                .select(SeckillVoucher::getVoucherId)
                .list();
        if (vouchers == null || vouchers.isEmpty()) {
            return Collections.emptyList();
        }
        return vouchers.stream()
                .map(SeckillVoucher::getVoucherId)
                .filter(Objects::nonNull)
                .toList();
    }

    private void repairRedisOrderSet(VoucherOrder order) {
        SeckillVoucher seckillVoucher = seckillVoucherService.getById(order.getVoucherId());
        if (seckillVoucher != null) {
            consistencyService.warmupStockIfAbsent(order.getVoucherId(), seckillVoucher.getStock());
        }
        consistencyService.recordOrderInRedis(order.getVoucherId(), order.getUserId());
    }

    private boolean matchesPendingOrder(
            VoucherOrder dbOrder,
            SeckillOrderConsistencyService.PendingSeckillOrder pendingOrder) {
        return dbOrder != null
                && Objects.equals(dbOrder.getId(), pendingOrder.orderId())
                && Objects.equals(dbOrder.getUserId(), pendingOrder.userId())
                && Objects.equals(dbOrder.getVoucherId(), pendingOrder.voucherId());
    }

    static class ReconciliationReport {
        int persistedPendingRepaired;
        int pendingCompensated;
        int pendingOutboxRequeued;
        int staleOutboxRequeued;
        int redisOrderSetRepaired;
        int pendingAwaitingConsumption;
        int pendingManualReview;

        boolean hasChanges() {
            return persistedPendingRepaired > 0
                    || pendingCompensated > 0
                    || pendingOutboxRequeued > 0
                    || staleOutboxRequeued > 0
                    || redisOrderSetRepaired > 0
                    || pendingAwaitingConsumption > 0
                    || pendingManualReview > 0;
        }

        @Override
        public String toString() {
            return "persistedPendingRepaired=" + persistedPendingRepaired
                    + ", pendingCompensated=" + pendingCompensated
                    + ", pendingOutboxRequeued=" + pendingOutboxRequeued
                    + ", staleOutboxRequeued=" + staleOutboxRequeued
                    + ", redisOrderSetRepaired=" + redisOrderSetRepaired
                    + ", pendingAwaitingConsumption=" + pendingAwaitingConsumption
                    + ", pendingManualReview=" + pendingManualReview;
        }
    }
}
