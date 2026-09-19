package com.hmdp.utils;

import cn.hutool.json.JSONUtil;
import com.hmdp.cache.CacheBusyException;
import com.hmdp.monitoring.HmdpMetrics;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;

@Component
public class CacheClient {
    private final StringRedisTemplate redis;
    private final HmdpMetrics metrics;
    private final Semaphore loaders=new Semaphore(16);
    private static final DefaultRedisScript<Long> RELEASE=new DefaultRedisScript<>(
            "if redis.call('get',KEYS[1]) == ARGV[1] then return redis.call('del',KEYS[1]) end return 0",Long.class);
    private static final DefaultRedisScript<Long> FILL=new DefaultRedisScript<>("""
            if redis.call('get',KEYS[2]) ~= ARGV[1] then return 0 end
            if (redis.call('get',KEYS[3]) or '0') ~= ARGV[2] then return 0 end
            redis.call('psetex',KEYS[1],ARGV[3],ARGV[4])
            return 1
            """,Long.class);

    public CacheClient(StringRedisTemplate redis,HmdpMetrics metrics) { this.redis=redis;this.metrics=metrics; }
    public static String generationKey(String key) { return "cache:generation:{"+key+"}"; }
    public static String lockKey(String key) { return RedisConstants.LOCK_CACHE_REBUILD_KEY+"{"+key+"}"; }

    public <R,ID> R queryWithMutex(String prefix,ID id,Class<R> type,Function<ID,R> fallback,Long ttl,TimeUnit unit) {
        return load(prefix+id,json->JSONUtil.toBean(json,type),()->fallback.apply(id),ttl,unit);
    }
    public <R,ID> R queryWithPassThrough(String prefix,ID id,Class<R> type,Function<ID,R> fallback,Long ttl,TimeUnit unit) {
        return queryWithMutex(prefix,id,type,fallback,ttl,unit);
    }
    public <ID,E> List<E> queryWithPassThroughList(String prefix,ID id,Class<E> type,Function<ID,List<E>> fallback,Long ttl,TimeUnit unit) {
        return load(prefix+id,json->JSONUtil.toList(json,type),()->fallback.apply(id),ttl,unit);
    }
    private <R> R decode(String json,Function<String,R> decoder) { return json.isEmpty()?null:decoder.apply(json); }
    private <R> R load(String key,Function<String,R> decoder,Supplier<R> fallback,long ttl,TimeUnit unit) {
        String json=redis.opsForValue().get(key);
        if(json!=null) { record(key,json.isEmpty()?"redis_null":"redis"); return decode(json,decoder); }
        String token=UUID.randomUUID().toString();
        String lock=lockKey(key);
        if(!Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(lock,token,RedisConstants.CACHE_REBUILD_LOCK_TTL,TimeUnit.SECONDS)))
            return waitForValue(key,decoder);
        boolean acquired=false;
        try {
            json=redis.opsForValue().get(key);
            if(json!=null) { record(key,json.isEmpty()?"redis_null":"redis"); return decode(json,decoder); }
            acquired=loaders.tryAcquire();
            if(!acquired) throw new CacheBusyException();
            String generation=redis.opsForValue().get(generationKey(key));
            record(key,"database");
            R value=fallback.get();
            long ttlMillis=value==null?TimeUnit.MINUTES.toMillis(RedisConstants.CACHE_NULL_TTL):unit.toMillis(ttl);
            Long written=redis.execute(FILL,List.of(key,lock,generationKey(key)),token,generation==null?"0":generation,
                    Long.toString(ttlMillis),value==null?"":JSONUtil.toJsonStr(value));
            if(!Long.valueOf(1).equals(written)) {
                // A concurrent invalidation or expired lease forbids publishing this potentially stale result.
                json=redis.opsForValue().get(key);
                if(json!=null) return decode(json,decoder);
                throw new CacheBusyException();
            }
            return value;
        } finally {
            if(acquired) loaders.release();
            try { redis.execute(RELEASE,List.of(lock),token); }
            catch(RuntimeException ignored) { record(key,"lock_release_error"); }
        }
    }
    private <R> R waitForValue(String key,Function<String,R> decoder) {
        long deadline=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(RedisConstants.CACHE_REBUILD_WAIT_TIMEOUT_MILLIS);
        do {
            String json=redis.opsForValue().get(key);
            if(json!=null) { record(key,json.isEmpty()?"rebuild_wait_null":"rebuild_wait_hit"); return decode(json,decoder); }
            try { Thread.sleep(RedisConstants.CACHE_REBUILD_POLL_INTERVAL_MILLIS); }
            catch(InterruptedException interrupted) { Thread.currentThread().interrupt();throw new CacheBusyException(); }
        } while(System.nanoTime()<deadline);
        record(key,"rebuild_wait_timeout");
        throw new CacheBusyException();
    }
    private void record(String key,String tier) {
        if(key.startsWith(RedisConstants.CACHE_SHOP_KEY)) metrics.recordShopCacheLookup(tier);
    }
}
