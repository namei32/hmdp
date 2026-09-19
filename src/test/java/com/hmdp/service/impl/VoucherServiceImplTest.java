package com.hmdp.service.impl;

import com.github.benmanes.caffeine.cache.Cache;
import com.hmdp.cache.CacheInvalidationPublisher;
import com.hmdp.entity.SeckillVoucher;
import com.hmdp.entity.Voucher;
import com.hmdp.mapper.VoucherMapper;
import com.hmdp.service.ISeckillVoucherService;
import com.hmdp.service.validation.SeckillVoucherCreateValidationChain;
import com.hmdp.service.validation.SeckillVoucherRequiredValidator;
import com.hmdp.service.validation.SeckillVoucherStockValidator;
import com.hmdp.service.validation.SeckillVoucherTimeValidator;
import com.hmdp.utils.CacheClient;
import com.hmdp.utils.RedisConstants;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class VoucherServiceImplTest {

    private VoucherServiceImpl voucherService;

    @Mock
    private VoucherMapper voucherMapper;
    @Mock
    private ISeckillVoucherService seckillVoucherService;
    @Mock
    private StringRedisTemplate stringRedisTemplate;
    @Mock
    private CacheClient cacheClient;
    @Mock
    private Cache<Long, List<Voucher>> voucherListLocalCache;
    @Mock
    private CacheInvalidationPublisher cacheInvalidationPublisher;

    @BeforeEach
    void setUp() {
        org.mockito.Mockito.lenient().doAnswer(call -> { ((Runnable)call.getArgument(0)).run(); return null; })
                .when(cacheInvalidationPublisher).invalidateLocal(org.mockito.ArgumentMatchers.any());
        org.mockito.Mockito.lenient().doAnswer(call -> { ((Runnable)call.getArgument(1)).run(); return null; })
                .when(cacheInvalidationPublisher).putIfUnchanged(org.mockito.ArgumentMatchers.anyLong(),org.mockito.ArgumentMatchers.any());
        SeckillVoucherCreateValidationChain validationChain = new SeckillVoucherCreateValidationChain(List.of(
                new SeckillVoucherRequiredValidator(),
                new SeckillVoucherStockValidator(),
                new SeckillVoucherTimeValidator()));
        voucherService = org.mockito.Mockito.spy(new VoucherServiceImpl(
                seckillVoucherService,
                stringRedisTemplate,
                cacheClient,
                voucherListLocalCache,
                validationChain,
                cacheInvalidationPublisher, org.mockito.Mockito.mock(com.hmdp.merchant.MerchantAccess.class), org.mockito.Mockito.mock(com.hmdp.cache.CatalogCacheTasks.class)));
        ReflectionTestUtils.setField(voucherService, "baseMapper", voucherMapper);
    }

    @Test
    void save_shouldEvictVoucherListCacheAfterSuccessfulSave() {
        Voucher voucher = buildVoucher();
        when(voucherMapper.insert(any(Voucher.class))).thenReturn(1);

        boolean saved = voucherService.save(voucher);

        assertThat(saved).isTrue();

        verify(voucherListLocalCache).invalidate(voucher.getShopId());
        verify(cacheInvalidationPublisher).publishVoucherListInvalidation(voucher.getShopId(), "voucher_list_changed");
    }

    @Test
    void addSeckillVoucher_shouldThrowWhenVoucherSaveFails() {
        Voucher voucher = buildVoucher();
        doReturn(false).when(voucherService).save(voucher);

        assertThatThrownBy(() -> voucherService.addSeckillVoucher(voucher))
                .isInstanceOf(RuntimeException.class)
                .hasMessage("voucher save failed");

        verifyNoInteractions(seckillVoucherService);
    }

    @Test
    void addSeckillVoucher_shouldThrowWhenSeckillVoucherSaveFails() {
        Voucher voucher = buildVoucher();
        doReturn(true).when(voucherService).save(voucher);
        when(seckillVoucherService.save(any(SeckillVoucher.class))).thenReturn(false);

        assertThatThrownBy(() -> voucherService.addSeckillVoucher(voucher))
                .isInstanceOf(RuntimeException.class)
                .hasMessage("seckill voucher save failed");
    }

    @Test
    void addSeckillVoucher_shouldThrowWhenVoucherArgumentsInvalid() {
        Voucher voucher = buildVoucher();
        voucher.setStock(0);

        assertThatThrownBy(() -> voucherService.addSeckillVoucher(voucher))
                .isInstanceOf(RuntimeException.class)
                .hasMessage("invalid seckill voucher arguments");

        verifyNoInteractions(seckillVoucherService);
    }

    private Voucher buildVoucher() {
        Voucher voucher = new Voucher();
        voucher.setId(1L);
        voucher.setShopId(1L);
        voucher.setStock(10);
        voucher.setTitle("测试券");
        voucher.setPayValue(500L);
        voucher.setActualValue(1000L);
        voucher.setBeginTime(LocalDateTime.now().plusHours(1));
        voucher.setEndTime(LocalDateTime.now().plusHours(2));
        return voucher;
    }
}
