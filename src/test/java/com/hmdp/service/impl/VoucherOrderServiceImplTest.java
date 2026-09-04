package com.hmdp.service.impl;

import com.hmdp.dto.Result;
import com.hmdp.dto.SeckillOrderStatusDTO;
import com.hmdp.dto.UserDTO;
import com.hmdp.entity.SeckillVoucher;
import com.hmdp.entity.VoucherOrder;
import com.hmdp.messaging.KafkaTopics;
import com.hmdp.service.ISeckillVoucherService;
import com.hmdp.service.MessageOutboxService;
import com.hmdp.service.SeckillOrderConsistencyService;
import com.hmdp.utils.RedisIdWorker;
import com.hmdp.utils.UserHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class VoucherOrderServiceImplTest {

    @Mock
    private ISeckillVoucherService seckillVoucherService;
    @Mock
    private RedisIdWorker redisIdWorker;
    @Mock
    private StringRedisTemplate stringRedisTemplate;
    @Mock
    private MessageOutboxService messageOutboxService;
    @Mock
    private SeckillOrderConsistencyService consistencyService;

    private VoucherOrderServiceImpl service;

    @BeforeEach
    void setUp() {
        service = spy(new VoucherOrderServiceImpl(
                seckillVoucherService,
                redisIdWorker,
                stringRedisTemplate,
                messageOutboxService,
                consistencyService));
        UserDTO user = new UserDTO();
        user.setId(10L);
        UserHolder.saveUser(user);
        lenient().when(consistencyService.pendingOrderKey(anyLong()))
                .thenAnswer(invocation -> "seckill:pending:order:" + invocation.getArgument(0));
    }

    @AfterEach
    void tearDown() {
        UserHolder.removeUser();
    }

    @Test
    @SuppressWarnings("unchecked")
    void addOrderShouldRejectVoucherThatHasNotStarted() {
        when(redisIdWorker.nextId("order")).thenReturn(1001L);
        when(stringRedisTemplate.execute(
                any(RedisScript.class), anyList(), any(), any(), any(), any(), any()))
                .thenReturn(4L);

        Result result = service.addOrder(20L);

        assertThat(result.getSuccess()).isFalse();
        assertThat(result.getErrorMsg()).isEqualTo("秒杀尚未开始");
        verify(messageOutboxService, never()).enqueue(any(), any(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void addOrderShouldWarmColdMetadataAndRetryLuaOnce() {
        when(redisIdWorker.nextId("order")).thenReturn(1001L);
        when(stringRedisTemplate.execute(
                any(RedisScript.class), anyList(), any(), any(), any(), any(), any()))
                .thenReturn(3L, 0L);
        SeckillVoucher voucher = new SeckillVoucher()
                .setVoucherId(20L)
                .setStock(5)
                .setBeginTime(LocalDateTime.now().minusMinutes(1))
                .setEndTime(LocalDateTime.now().plusMinutes(10));
        when(seckillVoucherService.getById(20L)).thenReturn(voucher);

        Result result = service.addOrder(20L);

        assertThat(result.getSuccess()).isTrue();
        assertThat(result.getData()).isEqualTo(1001L);
        verify(consistencyService).warmupVoucherIfAbsent(
                20L, 5, voucher.getBeginTime(), voucher.getEndTime());
        verify(messageOutboxService).enqueue(KafkaTopics.SECKILL_ORDER, "1001", order(1001L, 10L, 20L));
    }

    @Test
    void queryStatusShouldPreferPersistedDatabaseOrder() {
        doReturn(order(1001L, 10L, 20L)).when(service).getById(1001L);

        Result result = service.queryOrderStatus(1001L);

        assertThat(result.getSuccess()).isTrue();
        assertThat(result.getData()).isInstanceOf(SeckillOrderStatusDTO.class);
        SeckillOrderStatusDTO status = (SeckillOrderStatusDTO) result.getData();
        assertThat(status.status()).isEqualTo(SeckillOrderConsistencyService.STATUS_PERSISTED);
        verify(consistencyService, never()).getPendingOrder(1001L);
    }

    @Test
    void queryStatusShouldReturnPendingStateWhenDatabaseOrderIsMissing() {
        doReturn(null).when(service).getById(1001L);
        when(consistencyService.getPendingOrder(1001L)).thenReturn(
                new SeckillOrderConsistencyService.PendingSeckillOrder(
                        "seckill:pending:order:1001",
                        1001L,
                        10L,
                        20L,
                        SeckillOrderConsistencyService.STATUS_SENT,
                        System.currentTimeMillis()));

        Result result = service.queryOrderStatus(1001L);

        assertThat(result.getSuccess()).isTrue();
        SeckillOrderStatusDTO status = (SeckillOrderStatusDTO) result.getData();
        assertThat(status.status()).isEqualTo(SeckillOrderConsistencyService.STATUS_SENT);
    }

    private VoucherOrder order(Long orderId, Long userId, Long voucherId) {
        return new VoucherOrder()
                .setId(orderId)
                .setUserId(userId)
                .setVoucherId(voucherId);
    }
}
