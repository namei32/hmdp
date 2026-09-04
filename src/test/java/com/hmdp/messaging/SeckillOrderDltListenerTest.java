package com.hmdp.messaging;

import com.hmdp.entity.VoucherOrder;
import com.hmdp.service.IVoucherOrderService;
import com.hmdp.service.SeckillOrderConsistencyService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SeckillOrderDltListenerTest {

    @Mock
    private SeckillOrderConsistencyService consistencyService;
    @Mock
    private IVoucherOrderService voucherOrderService;

    private SeckillOrderDltListener listener;

    @BeforeEach
    void setUp() {
        listener = new SeckillOrderDltListener(consistencyService, voucherOrderService);
    }

    @Test
    void persistedOrderMustNeverBeCompensated() {
        VoucherOrder message = order(1001L, 10L, 20L);
        when(voucherOrderService.getById(1001L)).thenReturn(order(1001L, 10L, 20L));

        listener.handleDeadLetter(message);

        verify(consistencyService).recordOrderInRedis(20L, 10L);
        verify(consistencyService).markPersisted(1001L);
        verify(consistencyService, never()).compensateReservation(20L, 10L, 1001L, "CONSUMER_DLT");
    }

    @Test
    void missingDatabaseOrderShouldCompensate() {
        VoucherOrder message = order(1001L, 10L, 20L);
        when(voucherOrderService.getById(1001L)).thenReturn(null);
        when(voucherOrderService.findByUserIdAndVoucherId(10L, 20L)).thenReturn(null);

        listener.handleDeadLetter(message);

        verify(consistencyService).compensateReservation(20L, 10L, 1001L, "CONSUMER_DLT");
    }

    @Test
    void anotherValidUserOrderShouldKeepPurchaseMarker() {
        VoucherOrder message = order(2002L, 10L, 20L);
        when(voucherOrderService.getById(2002L)).thenReturn(null);
        when(voucherOrderService.findByUserIdAndVoucherId(10L, 20L))
                .thenReturn(order(1001L, 10L, 20L));

        listener.handleDeadLetter(message);

        verify(consistencyService).compensateDuplicateReservation(
                20L, 10L, 2002L, "CONSUMER_DLT_DUPLICATE_USER_VOUCHER");
    }

    private VoucherOrder order(Long orderId, Long userId, Long voucherId) {
        return new VoucherOrder()
                .setId(orderId)
                .setUserId(userId)
                .setVoucherId(voucherId);
    }
}
