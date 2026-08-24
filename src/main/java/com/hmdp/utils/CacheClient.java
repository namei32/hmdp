package com.hmdp.utils;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONUtil;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

@Component
public class CacheClient {
    private final StringRedisTemplate stringRedisTemplate;

    public CacheClient(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    private void set(String key, Object value, Long time, TimeUnit timeUnit) {
        stringRedisTemplate.opsForValue().set(key, JSONUtil.toJsonStr(value), time, timeUnit);
    }

    /**
     * Reads a single value through Redis and caches a short-lived empty marker when the fallback returns {@code null}.
     */
    public <R, ID> R queryWithPassThrough(String keyPrefix, ID id, Class<R> type, Function<ID, R> dbFallback, Long time,
                                          TimeUnit timeUnit) {
        String key = keyPrefix + id;
        String json = stringRedisTemplate.opsForValue().get(key);

        if (StrUtil.isNotEmpty(json)) {
            return JSONUtil.toBean(json, type);
        }
        if (json != null) {
            return null;
        }

        R r = dbFallback.apply(id);
        if (r == null) {
            stringRedisTemplate.opsForValue().set(key, "", RedisConstants.CACHE_NULL_TTL, TimeUnit.MINUTES);
            return null;
        }

        set(key, r, time, timeUnit);
        return r;
    }

    /**
     * 通过互斥锁重建热点缓存。
     *
     * <p>锁获取成功后会再次读取缓存，避免等待锁的线程重复访问数据库；未查询到数据时写入空值缓存。
     * 该方法可与入口处的布隆过滤器组合，分别防护缓存击穿和缓存穿透。</p>
     */
    public <R, ID> R queryWithMutex(String keyPrefix, ID id, Class<R> type, Function<ID, R> dbFallback, Long time,
                                    TimeUnit timeUnit) {
        String key = keyPrefix + id;
        String json = stringRedisTemplate.opsForValue().get(key);
        if (json != null) {
            return deserialize(json, type);
        }

        String lockKey = RedisConstants.LOCK_CACHE_REBUILD_KEY + key;
        Boolean lockAcquired = stringRedisTemplate.opsForValue().setIfAbsent(
                lockKey,
                "1",
                RedisConstants.CACHE_REBUILD_LOCK_TTL,
                TimeUnit.SECONDS
        );
        if (!Boolean.TRUE.equals(lockAcquired)) {
            // 其他请求正在回填，读取最新缓存而不是回源数据库。
            return deserialize(stringRedisTemplate.opsForValue().get(key), type);
        }

        try {
            // 双重判定：竞争锁的时间窗口内缓存可能已被其他线程填充。
            String latestJson = stringRedisTemplate.opsForValue().get(key);
            if (latestJson != null) {
                return deserialize(latestJson, type);
            }

            R value = dbFallback.apply(id);
            if (value == null) {
                stringRedisTemplate.opsForValue().set(key, "", RedisConstants.CACHE_NULL_TTL, TimeUnit.MINUTES);
                return null;
            }
            set(key, value, time, timeUnit);
            return value;
        } finally {
            stringRedisTemplate.delete(lockKey);
        }
    }

    /**
     * Reads a list through Redis. An empty list is cached as a valid result; only a {@code null} fallback is negative-cached.
     */
    public <ID, E> List<E> queryWithPassThroughList(String keyPrefix, ID id, Class<E> elementType,
                                                    Function<ID, List<E>> dbFallback, Long time, TimeUnit timeUnit) {
        String key = keyPrefix + id;
        String json = stringRedisTemplate.opsForValue().get(key);

        if (StrUtil.isNotEmpty(json)) {
            return JSONUtil.toList(json, elementType);
        }
        if (json != null) {
            return null;
        }

        List<E> list = dbFallback.apply(id);
        if (list == null) {
            stringRedisTemplate.opsForValue().set(key, "", RedisConstants.CACHE_NULL_TTL, TimeUnit.MINUTES);
            return null;
        }

        set(key, list, time, timeUnit);
        return list;
    }

    private <R> R deserialize(String json, Class<R> type) {
        return StrUtil.isNotEmpty(json) ? JSONUtil.toBean(json, type) : null;
    }
}
