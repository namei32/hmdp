package com.hmdp.cache;

import cn.hutool.json.JSONUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

@Slf4j
@Component
public class CacheInvalidationPublisher {

    private final StringRedisTemplate stringRedisTemplate;

    public CacheInvalidationPublisher(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    public void publishShopInvalidation(Long shopId, String reason) {
        publish(CacheInvalidationConstants.CACHE_SHOP, shopId, reason);
    }

    public void publishVoucherListInvalidation(Long shopId, String reason) {
        publish(CacheInvalidationConstants.CACHE_VOUCHER_LIST, shopId, reason);
    }

    private void publish(String cacheName, Long key, String reason) {
        if (key == null) {
            return;
        }
        CacheInvalidationMessage message = CacheInvalidationMessage.builder()
                .cacheName(cacheName)
                .key(key)
                .reason(reason)
                .publishedAt(System.currentTimeMillis())
                .build();
        try {
            stringRedisTemplate.convertAndSend(
                    CacheInvalidationConstants.CHANNEL,
                    JSONUtil.toJsonStr(message));
        } catch (RuntimeException e) {
            log.warn("publish cache invalidation failed, cacheName={}, key={}, reason={}",
                    cacheName, key, reason, e);
        }
    }
}
