package com.hmdp.service.impl;

import com.hmdp.dto.Result;
import com.hmdp.seckill.SeckillOrderApplication;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class VoucherOrderServiceImplTest {
    @Test void allOrderEntrypointsUseDurableProtocol() {
        var application=mock(com.hmdp.purchase.PurchaseApplication.class);
        var service=new VoucherOrderServiceImpl(mock(SeckillOrderApplication.class),application);
        when(application.place(20L,null)).thenReturn(Result.ok("1001"));
        assertThat(service.addOrder(20L).getData()).isEqualTo("1001");
        assertThat(service.createVoucherOrder(20L).getData()).isEqualTo("1001");
        verify(application,times(2)).place(20L,null);
        service.addOrder(20L,"request-key");
        verify(application).place(20L,"request-key");
    }
}
