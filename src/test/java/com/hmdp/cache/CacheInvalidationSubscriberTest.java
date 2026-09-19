package com.hmdp.cache;

import com.github.benmanes.caffeine.cache.Cache;
import com.hmdp.entity.Shop;
import com.hmdp.entity.Voucher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class CacheInvalidationSubscriberTest {

    private CacheInvalidationSubscriber subscriber;

    @Mock
    private Cache<Long, Shop> shopLocalCache;
    @Mock
    private Cache<Long, List<Voucher>> voucherListLocalCache;

    @BeforeEach
    void setUp() {
        subscriber = new CacheInvalidationSubscriber(shopLocalCache, voucherListLocalCache, new CacheInvalidationPublisher(org.mockito.Mockito.mock(org.springframework.data.redis.core.StringRedisTemplate.class)));
    }

    @Test
    void invalidateShouldEvictShopLocalCache() {
        subscriber.invalidate(CacheInvalidationMessage.builder()
                .cacheName(CacheInvalidationConstants.CACHE_SHOP)
                .key(1L)
                .reason("shop_updated")
                .build());

        verify(shopLocalCache).invalidate(1L);
        verify(voucherListLocalCache, never()).invalidate(1L);
    }

    @Test
    void invalidateShouldEvictVoucherListLocalCache() {
        subscriber.invalidate(CacheInvalidationMessage.builder()
                .cacheName(CacheInvalidationConstants.CACHE_VOUCHER_LIST)
                .key(2L)
                .reason("voucher_list_changed")
                .build());

        verify(voucherListLocalCache).invalidate(2L);
        verify(shopLocalCache, never()).invalidate(2L);
    }
}
