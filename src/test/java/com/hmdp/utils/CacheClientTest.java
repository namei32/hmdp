package com.hmdp.utils;

import com.hmdp.cache.CacheBusyException;
import com.hmdp.entity.Shop;
import com.hmdp.monitoring.HmdpMetrics;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class CacheClientTest {
    @Test @SuppressWarnings("unchecked")
    void timeoutMustNotReportAnExistingShopAsMissing() {
        var redis=mock(StringRedisTemplate.class);
        ValueOperations<String,String> values=mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.setIfAbsent(anyString(),anyString(),anyLong(),any())).thenReturn(false);
        var fallback=mock(java.util.function.Function.class);
        var cache=new CacheClient(redis,mock(HmdpMetrics.class));
        assertThatThrownBy(()->cache.queryWithMutex("cache:shop:",1L,Shop.class,fallback,30L,TimeUnit.MINUTES))
                .isInstanceOf(CacheBusyException.class);
        verifyNoInteractions(fallback);
    }
    @Test @SuppressWarnings("unchecked")
    void onlyAnExplicitNegativeCacheMeansNotFound() {
        var redis=mock(StringRedisTemplate.class);
        ValueOperations<String,String> values=mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.get("cache:shop:1")).thenReturn("");
        var cache=new CacheClient(redis,mock(HmdpMetrics.class));
        assertThat(cache.queryWithMutex("cache:shop:",1L,Shop.class,id->{throw new AssertionError("unexpected DB");},30L,TimeUnit.MINUTES)).isNull();
    }
}
