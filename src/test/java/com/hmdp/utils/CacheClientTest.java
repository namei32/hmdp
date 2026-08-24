package com.hmdp.utils;

import cn.hutool.json.JSONUtil;
import com.hmdp.entity.Shop;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CacheClientTest {

    private CacheClient cacheClient;

    @Mock
    private StringRedisTemplate stringRedisTemplate;
    @Mock
    private ValueOperations<String, String> valueOperations;

    @BeforeEach
    void setUp() {
        cacheClient = new CacheClient(stringRedisTemplate);
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
    }

    @Test
    void queryWithMutex_shouldDoubleCheckCacheAfterLockBeforeLoadingDatabase() {
        String cacheKey = RedisConstants.CACHE_SHOP_KEY + 1L;
        String lockKey = RedisConstants.LOCK_CACHE_REBUILD_KEY + cacheKey;
        Shop shop = new Shop().setId(1L).setName("海底捞");
        AtomicInteger dbLoads = new AtomicInteger();

        when(valueOperations.get(cacheKey)).thenReturn(null, null);
        when(valueOperations.setIfAbsent(
                eq(lockKey),
                eq("1"),
                eq(RedisConstants.CACHE_REBUILD_LOCK_TTL),
                eq(TimeUnit.SECONDS))).thenReturn(true);

        Shop result = cacheClient.queryWithMutex(
                RedisConstants.CACHE_SHOP_KEY,
                1L,
                Shop.class,
                id -> {
                    dbLoads.incrementAndGet();
                    return shop;
                },
                RedisConstants.CACHE_SHOP_TTL,
                TimeUnit.MINUTES);

        assertThat(result).isSameAs(shop);
        assertThat(dbLoads).hasValue(1);
        verify(valueOperations, times(2)).get(cacheKey);
        verify(valueOperations).set(eq(cacheKey), eq(JSONUtil.toJsonStr(shop)),
                eq(RedisConstants.CACHE_SHOP_TTL), eq(TimeUnit.MINUTES));
        verify(stringRedisTemplate).delete(lockKey);
    }

    @Test
    void queryWithMutex_shouldReadCacheAgainWhenAnotherThreadIsRebuilding() {
        String cacheKey = RedisConstants.CACHE_SHOP_KEY + 2L;
        String lockKey = RedisConstants.LOCK_CACHE_REBUILD_KEY + cacheKey;
        Shop shop = new Shop().setId(2L).setName("喜茶");
        AtomicInteger dbLoads = new AtomicInteger();

        when(valueOperations.get(cacheKey)).thenReturn(null, JSONUtil.toJsonStr(shop));
        when(valueOperations.setIfAbsent(
                eq(lockKey),
                eq("1"),
                eq(RedisConstants.CACHE_REBUILD_LOCK_TTL),
                eq(TimeUnit.SECONDS))).thenReturn(false);

        Shop result = cacheClient.queryWithMutex(
                RedisConstants.CACHE_SHOP_KEY,
                2L,
                Shop.class,
                id -> {
                    dbLoads.incrementAndGet();
                    return new Shop().setId(id).setName("should-not-load");
                },
                RedisConstants.CACHE_SHOP_TTL,
                TimeUnit.MINUTES);

        assertThat(result.getId()).isEqualTo(2L);
        assertThat(result.getName()).isEqualTo("喜茶");
        assertThat(dbLoads).hasValue(0);
        verify(valueOperations, times(2)).get(cacheKey);
        verify(valueOperations, never()).set(eq(cacheKey), org.mockito.ArgumentMatchers.anyString(),
                eq(RedisConstants.CACHE_SHOP_TTL), eq(TimeUnit.MINUTES));
    }
}
