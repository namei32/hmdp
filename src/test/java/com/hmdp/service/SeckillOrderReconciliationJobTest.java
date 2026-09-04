package com.hmdp.service;

import com.hmdp.config.SeckillReconciliationProperties;
import com.hmdp.config.SchedulerProperties;
import com.hmdp.entity.MessageOutbox;
import com.hmdp.entity.SeckillVoucher;
import com.hmdp.entity.VoucherOrder;
import com.hmdp.messaging.KafkaTopics;
import com.hmdp.messaging.MessageOutboxStatus;
import com.hmdp.monitoring.HmdpMetrics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SeckillOrderReconciliationJobTest {

    private SeckillOrderReconciliationJob reconciliationJob;
    private SeckillReconciliationProperties properties;
    private SchedulerProperties schedulerProperties;

    @Mock
    private SeckillOrderConsistencyService consistencyService;
    @Mock
    private MessageOutboxService messageOutboxService;
    @Mock
    private IVoucherOrderService voucherOrderService;
    @Mock
    private ISeckillVoucherService seckillVoucherService;
    @Mock
    private HmdpMetrics hmdpMetrics;

    @BeforeEach
    void setUp() {
        properties = new SeckillReconciliationProperties();
        schedulerProperties = new SchedulerProperties();
        reconciliationJob = new SeckillOrderReconciliationJob(
                properties,
                consistencyService,
                messageOutboxService,
                voucherOrderService,
                seckillVoucherService,
                hmdpMetrics,
                schedulerProperties);
    }

    @Test
    void reconcileByLocalSchedulerShouldSkipWhenLocalSchedulerDisabled() {
        schedulerProperties.setLocalEnabled(false);

        reconciliationJob.reconcileByLocalScheduler();

        verify(consistencyService, never()).scanStalePendingOrders(600L, 1000, 500);
    }

    @Test
    void reconcilePendingOrdersShouldMarkPersistedWhenDatabaseOrderExists() {
        SeckillOrderConsistencyService.PendingSeckillOrder pendingOrder =
                new SeckillOrderConsistencyService.PendingSeckillOrder(
                        "seckill:pending:order:1", 1L, 2L, 3L,
                        SeckillOrderConsistencyService.STATUS_SENT, 100L);
        VoucherOrder dbOrder = new VoucherOrder()
                .setId(1L)
                .setUserId(2L)
                .setVoucherId(3L);
        when(consistencyService.scanStalePendingOrders(600L, 1000, 500))
                .thenReturn(List.of(pendingOrder));
        when(voucherOrderService.getById(1L)).thenReturn(dbOrder);
        when(seckillVoucherService.getById(3L)).thenReturn(new SeckillVoucher()
                .setVoucherId(3L)
                .setStock(9));

        SeckillOrderReconciliationJob.ReconciliationReport report =
                new SeckillOrderReconciliationJob.ReconciliationReport();
        reconciliationJob.reconcilePendingOrders(report);

        verify(consistencyService).warmupStockIfAbsent(3L, 9);
        verify(consistencyService).recordOrderInRedis(3L, 2L);
        verify(consistencyService).markPersisted(1L);
        verify(messageOutboxService, never()).findLatest(KafkaTopics.SECKILL_ORDER, "1");
        assertThat(report.persistedPendingRepaired).isEqualTo(1);
    }

    @Test
    void reconcilePendingOrdersShouldCompensateWhenDatabaseAndOutboxAreMissing() {
        SeckillOrderConsistencyService.PendingSeckillOrder pendingOrder =
                new SeckillOrderConsistencyService.PendingSeckillOrder(
                        "seckill:pending:order:1", 1L, 2L, 3L,
                        SeckillOrderConsistencyService.STATUS_PENDING, 100L);
        when(consistencyService.scanStalePendingOrders(600L, 1000, 500))
                .thenReturn(List.of(pendingOrder));
        when(voucherOrderService.getById(1L)).thenReturn(null);
        when(messageOutboxService.findLatest(KafkaTopics.SECKILL_ORDER, "1")).thenReturn(null);

        SeckillOrderReconciliationJob.ReconciliationReport report =
                new SeckillOrderReconciliationJob.ReconciliationReport();
        reconciliationJob.reconcilePendingOrders(report);

        verify(consistencyService).compensateReservation(3L, 2L, 1L, "RECONCILE_NO_DB_NO_OUTBOX");
        assertThat(report.pendingCompensated).isEqualTo(1);
    }

    @Test
    void reconcilePendingOrdersShouldRequeueUnsentOutboxWhenDatabaseOrderIsMissing() {
        SeckillOrderConsistencyService.PendingSeckillOrder pendingOrder =
                new SeckillOrderConsistencyService.PendingSeckillOrder(
                        "seckill:pending:order:1", 1L, 2L, 3L,
                        SeckillOrderConsistencyService.STATUS_PENDING, 100L);
        MessageOutbox outbox = new MessageOutbox()
                .setId(10L)
                .setTopic(KafkaTopics.SECKILL_ORDER)
                .setMessageKey("1")
                .setStatus(MessageOutboxStatus.FAILED);
        when(consistencyService.scanStalePendingOrders(600L, 1000, 500))
                .thenReturn(List.of(pendingOrder));
        when(voucherOrderService.getById(1L)).thenReturn(null);
        when(messageOutboxService.findLatest(KafkaTopics.SECKILL_ORDER, "1")).thenReturn(outbox);
        when(messageOutboxService.requeueNow(outbox)).thenReturn(true);

        SeckillOrderReconciliationJob.ReconciliationReport report =
                new SeckillOrderReconciliationJob.ReconciliationReport();
        reconciliationJob.reconcilePendingOrders(report);

        verify(messageOutboxService).requeueNow(outbox);
        verify(consistencyService, never()).compensateReservation(3L, 2L, 1L, "RECONCILE_NO_DB_NO_OUTBOX");
        assertThat(report.pendingOutboxRequeued).isEqualTo(1);
    }

    @Test
    void reconcilePendingOrdersShouldNotCompensateSentMessageStillWaitingForConsumption() {
        SeckillOrderConsistencyService.PendingSeckillOrder pendingOrder =
                new SeckillOrderConsistencyService.PendingSeckillOrder(
                        "seckill:pending:order:1", 1L, 2L, 3L,
                        SeckillOrderConsistencyService.STATUS_SENT, 100L);
        MessageOutbox outbox = new MessageOutbox()
                .setId(10L)
                .setTopic(KafkaTopics.SECKILL_ORDER)
                .setMessageKey("1")
                .setStatus(MessageOutboxStatus.SENT);
        when(consistencyService.scanStalePendingOrders(600L, 1000, 500))
                .thenReturn(List.of(pendingOrder));
        when(voucherOrderService.getById(1L)).thenReturn(null);
        when(messageOutboxService.findLatest(KafkaTopics.SECKILL_ORDER, "1")).thenReturn(outbox);

        SeckillOrderReconciliationJob.ReconciliationReport report =
                new SeckillOrderReconciliationJob.ReconciliationReport();
        reconciliationJob.reconcilePendingOrders(report);

        verify(consistencyService, never()).compensateReservation(
                anyLong(), anyLong(), anyLong(), anyString());
        verify(messageOutboxService, never()).requeueNow(outbox);
        assertThat(report.pendingAwaitingConsumption).isEqualTo(1);
    }

    @Test
    void reconcileStaleOutboxMessagesShouldRequeueMessages() {
        MessageOutbox outbox = new MessageOutbox()
                .setId(10L)
                .setTopic(KafkaTopics.SECKILL_ORDER)
                .setMessageKey("1")
                .setStatus(MessageOutboxStatus.SENDING);
        when(messageOutboxService.findStaleUnsentMessages(KafkaTopics.SECKILL_ORDER, 300L, 100))
                .thenReturn(List.of(outbox));
        when(messageOutboxService.requeueNow(outbox)).thenReturn(true);

        SeckillOrderReconciliationJob.ReconciliationReport report =
                new SeckillOrderReconciliationJob.ReconciliationReport();
        reconciliationJob.reconcileStaleOutboxMessages(report);

        verify(messageOutboxService).requeueNow(outbox);
        assertThat(report.staleOutboxRequeued).isEqualTo(1);
    }
}
