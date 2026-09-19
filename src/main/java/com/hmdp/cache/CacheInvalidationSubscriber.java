package com.hmdp.cache;

import cn.hutool.json.JSONUtil;
import com.github.benmanes.caffeine.cache.Cache;
import com.hmdp.entity.Shop;
import com.hmdp.entity.Voucher;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.connection.SubscriptionListener;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;
import java.util.List;

@Slf4j
@Component
public class CacheInvalidationSubscriber implements MessageListener, SubscriptionListener {

    private final Cache<Long, Shop> shopLocalCache;
    private final Cache<Long, List<Voucher>> voucherListLocalCache;
    private final CacheInvalidationPublisher publisher;

    public CacheInvalidationSubscriber(
            @Qualifier("shopLocalCache") Cache<Long, Shop> shopLocalCache,
            @Qualifier("voucherListLocalCache") Cache<Long, List<Voucher>> voucherListLocalCache, CacheInvalidationPublisher publisher) {
        this.shopLocalCache = shopLocalCache;
        this.voucherListLocalCache = voucherListLocalCache;
        this.publisher = publisher;
    }

    @Override
    public void onChannelSubscribed(byte[] channel,long count) {
        publisher.invalidateLocal(() -> { shopLocalCache.invalidateAll(); voucherListLocalCache.invalidateAll(); });
    }

    @Override
    public void onMessage(Message message, byte[] pattern) {
        String body = new String(message.getBody(), StandardCharsets.UTF_8);
        try {
            CacheInvalidationMessage event = JSONUtil.toBean(body, CacheInvalidationMessage.class);
            invalidate(event);
        } catch (RuntimeException e) {
            log.warn("ignore invalid cache invalidation message: {}", body, e);
        }
    }

    void invalidate(CacheInvalidationMessage event) {
        if (event == null || !StringUtils.hasText(event.getCacheName()) || event.getKey() == null) {
            return;
        }
        switch (event.getCacheName()) {
            case CacheInvalidationConstants.CACHE_SHOP -> {
                publisher.invalidateLocal(() -> shopLocalCache.invalidate(event.getKey()));
                log.debug("shop local cache invalidated by broadcast, shopId={}, reason={}",
                        event.getKey(), event.getReason());
            }
            case CacheInvalidationConstants.CACHE_VOUCHER_LIST -> {
                publisher.invalidateLocal(() -> voucherListLocalCache.invalidate(event.getKey()));
                log.debug("voucher list local cache invalidated by broadcast, shopId={}, reason={}",
                        event.getKey(), event.getReason());
            }
            default -> log.debug("ignore unknown cache invalidation event, cacheName={}, key={}",
                    event.getCacheName(), event.getKey());
        }
    }
}
