package com.hmdp.ratelimit.service;

import com.hmdp.ratelimit.annotation.RateLimit;
import com.hmdp.ratelimit.enums.RateLimitAlgorithm;
import com.hmdp.ratelimit.model.RateLimitDecision;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;

@Slf4j
@Service
public class RateLimitEngine {

    private final DefaultRedisScript<Long> tokenBucketScript;
    private final DefaultRedisScript<Long> slidingWindowScript;
    private final DefaultRedisScript<Long> compositeRateLimitScript;
    private final StringRedisTemplate stringRedisTemplate;
    private final BlacklistService blacklistService;

    public RateLimitEngine(
            @Qualifier("tokenBucketScript") DefaultRedisScript<Long> tokenBucketScript,
            @Qualifier("slidingWindowScript") DefaultRedisScript<Long> slidingWindowScript,
            @Qualifier("compositeRateLimitScript") DefaultRedisScript<Long> compositeRateLimitScript,
            StringRedisTemplate stringRedisTemplate,
            BlacklistService blacklistService) {
        this.tokenBucketScript = tokenBucketScript;
        this.slidingWindowScript = slidingWindowScript;
        this.compositeRateLimitScript = compositeRateLimitScript;
        this.stringRedisTemplate = stringRedisTemplate;
        this.blacklistService = blacklistService;
    }

    public RateLimitDecision check(String identifier, RateLimit rateLimit) {
        try {
            if (blacklistService.isBlocked(identifier)) {
                return new RateLimitDecision(false, true, "访问已被临时封禁，请稍后再试",
                        false, (long) rateLimit.blacklistSeconds());
            }
        } catch (RuntimeException ex) {
            return infrastructureFailure(identifier, rateLimit, ex);
        }

        RateLimitAlgorithm algorithm = rateLimit.algorithm();
        boolean allowed;
        try {
            allowed = switch (algorithm) {
                case TOKEN_BUCKET -> allowByTokenBucket(identifier, rateLimit);
                case SLIDING_WINDOW -> allowBySlidingWindow(identifier, rateLimit);
                case COMPOSITE -> allowByComposite(identifier, rateLimit);
            };
        } catch (RuntimeException ex) {
            return infrastructureFailure(identifier, rateLimit, ex);
        }

        if (allowed) {
            return new RateLimitDecision(true, false, null);
        }

        long violationTimes;
        try {
            violationTimes = blacklistService.recordViolation(identifier,
                    rateLimit.blacklistThreshold(),
                    rateLimit.blacklistSeconds());
        } catch (RuntimeException ex) {
            // The request has already exceeded the limiter. Keep rejecting it
            // even if persisting the violation/blacklist counter failed, but
            // do not turn the original 429 into a 500.
            log.error("record rate-limit violation failed, identifier={}, keyPrefix={}",
                    identifier, rateLimit.keyPrefix(), ex);
            violationTimes = -1L;
        }
        log.warn("Rate limit rejected, identifier={}, keyPrefix={}, violations={}",
                identifier, rateLimit.keyPrefix(), violationTimes);
        return RateLimitDecision.limited(rateLimit.message(),
                Math.max(1L, rateLimit.windowSeconds()));
    }

    private boolean allowByTokenBucket(String identifier, RateLimit rateLimit) {
        String key = buildKey("tb", rateLimit.keyPrefix(), identifier);
        Long result = stringRedisTemplate.execute(tokenBucketScript,
                List.of(key),
                String.valueOf(rateLimit.bucketCapacity()),
                String.valueOf(rateLimit.replenishRate()),
                String.valueOf(System.currentTimeMillis()),
                String.valueOf(rateLimit.tokensPerRequest()));
        return requireResult(result, key);
    }

    private boolean allowBySlidingWindow(String identifier, RateLimit rateLimit) {
        String key = buildKey("sw", rateLimit.keyPrefix(), identifier);
        String member = System.currentTimeMillis() + "-" + UUID.randomUUID().toString();
        Long result = stringRedisTemplate.execute(slidingWindowScript,
                List.of(key),
                String.valueOf(System.currentTimeMillis()),
                String.valueOf(rateLimit.windowSeconds() * 1000L),
                String.valueOf(rateLimit.windowThreshold()),
                member);
        return requireResult(result, key);
    }

    private boolean allowByComposite(String identifier, RateLimit rateLimit) {
        String tokenBucketKey = buildKey("tb", rateLimit.keyPrefix(), identifier);
        String slidingWindowKey = buildKey("sw", rateLimit.keyPrefix(), identifier);
        long now = System.currentTimeMillis();
        String member = now + "-" + UUID.randomUUID();
        Long result = stringRedisTemplate.execute(
                compositeRateLimitScript,
                List.of(tokenBucketKey, slidingWindowKey),
                String.valueOf(rateLimit.bucketCapacity()),
                String.valueOf(rateLimit.replenishRate()),
                String.valueOf(now),
                String.valueOf(rateLimit.tokensPerRequest()),
                String.valueOf(rateLimit.windowSeconds() * 1000L),
                String.valueOf(rateLimit.windowThreshold()),
                member);
        return requireResult(result, tokenBucketKey + "," + slidingWindowKey);
    }

    private boolean requireResult(Long result, String key) {
        if (result == null) {
            throw new IllegalStateException("rate-limit script returned null, key=" + key);
        }
        return result == 1L;
    }

    private RateLimitDecision infrastructureFailure(String identifier, RateLimit rateLimit, RuntimeException ex) {
        log.error("rate-limit backend unavailable, identifier={}, keyPrefix={}",
                identifier, rateLimit.keyPrefix(), ex);
        return RateLimitDecision.infrastructureFailure("限流服务暂不可用，请稍后再试");
    }

    private String buildKey(String algorithmPrefix, String keyPrefix, String identifier) {
        return "rate:limit:" + algorithmPrefix + ":" + keyPrefix + ":" + identifier;
    }
}
