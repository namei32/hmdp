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
        prefix = "hmdp.seckill.reconciliation",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true)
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

            MessageOutbox outbox = messageOutboxService.findLatest(
                    KafkaTopics.SECKILL_ORDER,
                    String.valueOf(pendingOrder.orderId()));
            if (outbox == null || MessageOutboxStatus.SENT.equals(outbox.getStatus())) {
                consistencyService.compensateReservation(
                        pendingOrder.voucherId(),
                        pendingOrder.userId(),
                        pendingOrder.orderId(),
                        outbox == null ? "RECONCILE_NO_DB_NO_OUTBOX" : "RECONCILE_SENT_BUT_DB_MISSING");
                report.pendingCompensated++;
                continue;
            }

            messageOutboxService.requeueNow(outbox);
            report.pendingOutboxRequeued++;
            log.warn("秒杀 pending 已超时但 outbox 仍未完成，已触发重试: orderId={}, outboxId={}, status={}",
                    pendingOrder.orderId(), outbox.getId(), outbox.getStatus());
        }
    }

    void reconcileStaleOutboxMessages(ReconciliationReport report) {
        List<MessageOutbox> staleMessages = messageOutboxService.findStaleUnsentMessages(
                KafkaTopics.SECKILL_ORDER,
                properties.getOutboxStaleSeconds(),
                properties.getMaxOutboxRows());
        for (MessageOutbox message : staleMessages) {
            messageOutboxService.requeueNow(message);
            report.staleOutboxRequeued++;
            log.warn("秒杀 outbox 长时间未发送成功，已重新放回待发送队列: id={}, key={}, status={}, retryCount={}",
                    message.getId(), message.getMessageKey(), message.getStatus(), message.getRetryCount());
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

        boolean hasChanges() {
            return persistedPendingRepaired > 0
                    || pendingCompensated > 0
                    || pendingOutboxRequeued > 0
                    || staleOutboxRequeued > 0
                    || redisOrderSetRepaired > 0;
        }

        @Override
        public String toString() {
            return "persistedPendingRepaired=" + persistedPendingRepaired
                    + ", pendingCompensated=" + pendingCompensated
                    + ", pendingOutboxRequeued=" + pendingOutboxRequeued
                    + ", staleOutboxRequeued=" + staleOutboxRequeued
                    + ", redisOrderSetRepaired=" + redisOrderSetRepaired;
        }
    }
}
