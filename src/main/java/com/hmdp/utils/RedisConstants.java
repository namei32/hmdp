package com.hmdp.utils;

public final class RedisConstants {
    public static final String LOGIN_CODE_KEY = "login:code:";
    public static final Long LOGIN_CODE_TTL = 2L;
    public static final String JWT_REFRESH_TOKEN_KEY = "jwt:refresh:";
    public static final String JWT_BLACKLIST_KEY = "jwt:blacklist:";

    public static final Long CACHE_NULL_TTL = 2L;

    public static final Long CACHE_SHOP_TTL = 30L;
    public static final String CACHE_SHOP_KEY = "cache:shop:";
    /** 缓存重建锁前缀，实际键会继续拼接业务缓存键。 */
    public static final String LOCK_CACHE_REBUILD_KEY = "lock:cache:rebuild:";
    public static final Long CACHE_REBUILD_LOCK_TTL = 10L;
    public static final long CACHE_REBUILD_WAIT_TIMEOUT_MILLIS = 500L;
    public static final long CACHE_REBUILD_POLL_INTERVAL_MILLIS = 10L;
    public static final Long LOCAL_SHOP_CACHE_TTL = 10L;
    public static final long LOCAL_SHOP_CACHE_MAX_SIZE = 10_000L;

    public static final Long CACHE_VOUCHER_LIST_TTL = 30L;
    public static final Long CACHE_VOUCHER_LIST_TTL_JITTER = 5L;
    public static final String CACHE_VOUCHER_LIST_KEY = "cache:voucher:list:";
    public static final Long LOCAL_VOUCHER_LIST_CACHE_TTL = 5L;
    public static final long LOCAL_VOUCHER_LIST_CACHE_MAX_SIZE = 10_000L;
    public static final String CACHE_SHOP_TYPE_KEY = "cache:shop:types";
    public static final Long CACHE_SHOP_TYPE_TTL = 30L;

    public static final String SHOP_ID_BLOOM_FILTER_KEY = "shopId";

    public static final String SECKILL_STOCK_KEY = "seckill:stock:";
    public static final String SECKILL_META_KEY = "seckill:meta:";
    public static final String SECKILL_META_BEGIN_TIME_FIELD = "beginTime";
    public static final String SECKILL_META_END_TIME_FIELD = "endTime";
    public static final String SECKILL_ORDER_KEY = "seckill:order:";
    public static final String SECKILL_PENDING_ORDER_KEY = "seckill:pending:order:";
    public static final Long SECKILL_PENDING_ORDER_TTL = 30L;
    public static final String BLOG_LIKED_KEY = "blog:liked:";
    public static final String FEED_KEY = "feed:";
    public static final String SHOP_GEO_KEY = "shop:geo:";
    public static final String USER_SIGN_KEY = "sign:";

    private RedisConstants() {
    }
}
