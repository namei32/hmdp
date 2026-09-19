package com.hmdp.service.impl;

import com.github.benmanes.caffeine.cache.Cache;
import com.hmdp.cache.CacheInvalidationPublisher;
import com.hmdp.config.CacheProperties;
import com.hmdp.dto.Result;
import com.hmdp.entity.Shop;
import com.hmdp.monitoring.HmdpMetrics;
import com.hmdp.utils.CacheClient;
import com.hmdp.utils.RedisConstants;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentMatchers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.redisson.api.RBloomFilter;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ShopServiceImplTest {

    private ShopServiceImpl shopService;

    @Mock
    private StringRedisTemplate stringRedisTemplate;
    @Mock
    private CacheClient cacheClient;
    @Mock
    private RedissonClient redissonClient;
    @Mock
    private Cache<Long, Shop> shopLocalCache;
    @Mock
    private RBloomFilter<Long> bloomFilter;
    @Mock
    private CacheInvalidationPublisher cacheInvalidationPublisher;
    @Mock
    private CacheProperties cacheProperties;
    @Mock
    private HmdpMetrics hmdpMetrics;

    @BeforeEach
    void setUp() {
        org.mockito.Mockito.lenient().doAnswer(call -> { ((Runnable)call.getArgument(0)).run(); return null; })
                .when(cacheInvalidationPublisher).invalidateLocal(org.mockito.ArgumentMatchers.any());
        org.mockito.Mockito.lenient().doAnswer(call -> { ((Runnable)call.getArgument(1)).run(); return null; })
                .when(cacheInvalidationPublisher).putIfUnchanged(org.mockito.ArgumentMatchers.anyLong(),org.mockito.ArgumentMatchers.any());
        shopService = org.mockito.Mockito.spy(new ShopServiceImpl(
                stringRedisTemplate,
                cacheClient,
                redissonClient,
                shopLocalCache,
                cacheInvalidationPublisher,
                cacheProperties,
                hmdpMetrics, org.mockito.Mockito.mock(com.hmdp.merchant.MerchantAccess.class), org.mockito.Mockito.mock(com.hmdp.cache.CatalogCacheTasks.class)));

        lenient().when(redissonClient.<Long>getBloomFilter(RedisConstants.SHOP_ID_BLOOM_FILTER_KEY))
                .thenReturn(bloomFilter);
        lenient().when(bloomFilter.isExists()).thenReturn(true);
        lenient().when(cacheProperties.isLocalEnabled()).thenReturn(true);
    }

    @Test
    void queryShopById_shouldReturnLocalCacheBeforeRedis() {
        Shop shop = new Shop();
        shop.setId(1L);
        when(shopLocalCache.getIfPresent(1L)).thenReturn(shop);

        Result result = shopService.queryShopById(1L);

        assertThat(result.getSuccess()).isTrue();
        assertThat(result.getData()).isSameAs(shop);
        verifyNoInteractions(cacheClient, redissonClient, bloomFilter);
    }

    @Test
    void queryShopById_shouldBypassLocalCacheWhenDisabled() {
        Shop shop = new Shop();
        shop.setId(1L);
        when(cacheProperties.isLocalEnabled()).thenReturn(false);
        when(bloomFilter.contains(1L)).thenReturn(true);
        when(cacheClient.queryWithMutex(
                eq(RedisConstants.CACHE_SHOP_KEY),
                eq(1L),
                eq(Shop.class),
                ArgumentMatchers.<Function<Long, Shop>>any(),
                eq(RedisConstants.CACHE_SHOP_TTL),
                eq(TimeUnit.MINUTES)
        )).thenReturn(shop);

        Result result = shopService.queryShopById(1L);

        assertThat(result.getSuccess()).isTrue();
        assertThat(result.getData()).isSameAs(shop);
        verifyNoInteractions(shopLocalCache);
    }

    @Test
    void queryShopById_shouldBackfillLocalCacheAfterRedisHit() {
        Shop shop = new Shop();
        shop.setId(1L);
        when(bloomFilter.contains(1L)).thenReturn(true);
        when(shopLocalCache.getIfPresent(1L)).thenReturn(null);
        when(cacheClient.queryWithMutex(
                eq(RedisConstants.CACHE_SHOP_KEY),
                eq(1L),
                eq(Shop.class),
                ArgumentMatchers.<Function<Long, Shop>>any(),
                eq(RedisConstants.CACHE_SHOP_TTL),
                eq(TimeUnit.MINUTES)
        )).thenReturn(shop);

        Result result = shopService.queryShopById(1L);

        assertThat(result.getSuccess()).isTrue();
        assertThat(result.getData()).isSameAs(shop);
        verify(shopLocalCache).put(1L, shop);
    }

    @Test
    void update_shouldInvalidateRedisAndLocalCache() {
        Shop shop = new Shop();
        shop.setId(1L);
        doReturn(true).when(shopService).updateById(shop);

        Result result = shopService.update(shop);

        assertThat(result.getSuccess()).isTrue();
        verify(shopLocalCache).invalidate(1L);

        verify(cacheInvalidationPublisher).publishShopInvalidation(1L, "shop_updated");
    }
}
