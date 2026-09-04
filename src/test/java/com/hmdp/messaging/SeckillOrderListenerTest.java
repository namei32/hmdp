package com.hmdp.messaging;

import com.hmdp.entity.VoucherOrder;
import com.hmdp.service.ISeckillVoucherService;
import com.hmdp.service.IVoucherOrderService;
import com.hmdp.service.SeckillOrderConsistencyService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SeckillOrderListenerTest {

    @Mock
    private IVoucherOrderService voucherOrderService;
    @Mock
    private ISeckillVoucherService seckillVoucherService;
    @Mock
    private SeckillOrderConsistencyService consistencyService;

    private SeckillOrderListener listener;

    @BeforeEach
    void setUp() {
        listener = new SeckillOrderListener(voucherOrderService, seckillVoucherService, consistencyService);
    }

    @Test
    void duplicateDeliveryWithSameOrderShouldBeIdempotentSuccess() {
        VoucherOrder message = order(1001L, 10L, 20L);
        when(voucherOrderService.getById(1001L)).thenReturn(order(1001L, 10L, 20L));

        listener.handleSeckillOrder(message);

        verify(consistencyService).markPersistedAfterCommit(message);
        verify(seckillVoucherService, never()).decrementStock(any());
        verify(voucherOrderService, never()).save(any());
    }

    @Test
    void compensatedReservationShouldRejectLateKafkaMessage() {
        VoucherOrder message = order(1001L, 10L, 20L);
        when(voucherOrderService.getById(1001L)).thenReturn(null);
        when(consistencyService.getPendingOrder(1001L)).thenReturn(pending(
                message, SeckillOrderConsistencyService.STATUS_FAILED));

        listener.handleSeckillOrder(message);

        verify(seckillVoucherService, never()).decrementStock(any());
        verify(voucherOrderService, never()).save(any());
    }

    @Test
    void differentOrderForSameUserAndVoucherShouldCompensateExtraReservation() {
        VoucherOrder message = order(2002L, 10L, 20L);
        when(voucherOrderService.getById(2002L)).thenReturn(null);
        when(consistencyService.getPendingOrder(2002L)).thenReturn(pending(
                message, SeckillOrderConsistencyService.STATUS_SENT));
        when(voucherOrderService.findByUserIdAndVoucherId(10L, 20L))
                .thenReturn(order(1001L, 10L, 20L));

        listener.handleSeckillOrder(message);

        verify(consistencyService).compensateDuplicateReservation(
                20L, 10L, 2002L, "USER_VOUCHER_ALREADY_ORDERED");
        verify(seckillVoucherService, never()).decrementStock(any());
        verify(voucherOrderService, never()).save(any());
    }

    @Test
    void orderSaveReturningFalseShouldFailConsumption() {
        VoucherOrder message = order(1001L, 10L, 20L);
        when(voucherOrderService.getById(1001L)).thenReturn(null);
        when(consistencyService.getPendingOrder(1001L)).thenReturn(pending(
                message, SeckillOrderConsistencyService.STATUS_SENT));
        when(voucherOrderService.findByUserIdAndVoucherId(10L, 20L)).thenReturn(null);
        when(seckillVoucherService.decrementStock(20L)).thenReturn(true);
        when(voucherOrderService.save(message)).thenReturn(false);

        assertThatThrownBy(() -> listener.handleSeckillOrder(message))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("voucher order save returned false");

        verify(consistencyService, never()).markPersistedAfterCommit(message);
    }

    @Test
    void databaseStockFailureShouldCompensateRedisReservation() {
        VoucherOrder message = order(1001L, 10L, 20L);
        when(voucherOrderService.getById(1001L)).thenReturn(null);
        when(consistencyService.getPendingOrder(1001L)).thenReturn(pending(
                message, SeckillOrderConsistencyService.STATUS_SENT));
        when(voucherOrderService.findByUserIdAndVoucherId(10L, 20L)).thenReturn(null);
        when(seckillVoucherService.decrementStock(20L)).thenReturn(false);

        listener.handleSeckillOrder(message);

        verify(consistencyService).compensateReservation(20L, 10L, 1001L, "DB_STOCK_NOT_ENOUGH");
        verify(voucherOrderService, never()).save(any());
    }

    private VoucherOrder order(Long orderId, Long userId, Long voucherId) {
        return new VoucherOrder()
                .setId(orderId)
                .setUserId(userId)
                .setVoucherId(voucherId);
    }

    private SeckillOrderConsistencyService.PendingSeckillOrder pending(VoucherOrder order, String status) {
        return new SeckillOrderConsistencyService.PendingSeckillOrder(
                "seckill:pending:order:" + order.getId(),
                order.getId(),
                order.getUserId(),
                order.getVoucherId(),
                status,
                System.currentTimeMillis());
    }
}
