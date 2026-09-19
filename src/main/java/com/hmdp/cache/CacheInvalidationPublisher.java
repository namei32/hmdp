package com.hmdp.cache;

import cn.hutool.json.JSONUtil;
import com.hmdp.utils.CacheClient;
import com.hmdp.utils.RedisConstants;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;
import java.util.List;

@Component
public class CacheInvalidationPublisher {
    private final StringRedisTemplate redis;
    private long epoch;
    private static final DefaultRedisScript<Long> INVALIDATE=new DefaultRedisScript<>(
            "redis.call('incr',KEYS[2]); return redis.call('del',KEYS[1])",Long.class);
    public CacheInvalidationPublisher(StringRedisTemplate redis) { this.redis=redis; }
    public synchronized long epoch() { return epoch; }
    public synchronized void putIfUnchanged(long stamp,Runnable put) { if(epoch==stamp) put.run(); }
    public synchronized void invalidateLocal(Runnable invalidation) { epoch++;invalidation.run(); }

    public void publishShopInvalidation(Long id,String reason) {
        publish(CacheInvalidationConstants.CACHE_SHOP,RedisConstants.CACHE_SHOP_KEY,id,reason);
    }
    public void publishVoucherListInvalidation(Long id,String reason) {
        publish(CacheInvalidationConstants.CACHE_VOUCHER_LIST,RedisConstants.CACHE_VOUCHER_LIST_KEY,id,reason);
    }
    private void publish(String cache,String prefix,Long id,String reason) {
        if(id==null) return;
        String key=prefix+id;
        if(redis.execute(INVALIDATE,List.of(key,CacheClient.generationKey(key)))==null)
            throw new IllegalStateException("cache invalidation result unknown");
        var message=CacheInvalidationMessage.builder().cacheName(cache).key(id).reason(reason)
                .publishedAt(System.currentTimeMillis()).build();
        redis.convertAndSend(CacheInvalidationConstants.CHANNEL,JSONUtil.toJsonStr(message));
    }
}
