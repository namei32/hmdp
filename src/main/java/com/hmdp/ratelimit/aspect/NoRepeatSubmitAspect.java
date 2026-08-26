package com.hmdp.ratelimit.aspect;

import com.hmdp.dto.Result;
import com.hmdp.dto.UserDTO;
import com.hmdp.ratelimit.annotation.NoRepeatSubmit;
import com.hmdp.ratelimit.util.ClientIpUtils;
import com.hmdp.utils.UserHolder;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.redisson.api.RBucket;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.context.expression.MethodBasedEvaluationContext;
import org.springframework.core.DefaultParameterNameDiscoverer;
import org.springframework.core.ParameterNameDiscoverer;
import org.springframework.expression.EvaluationContext;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.lang.reflect.Method;
import java.util.UUID;

@Aspect
@Component
@Slf4j
public class NoRepeatSubmitAspect {
    private static final String KEY_PREFIX = "repeat:submit:";
    private static final String PROCESSING_SUFFIX = ":processing";
    private static final String SUCCESS_SUFFIX = ":success";
    private static final String UNCERTAIN_SUFFIX = ":uncertain";

    private final RedissonClient redissonClient;
    private final SpelExpressionParser parser = new SpelExpressionParser();
    private final ParameterNameDiscoverer parameterNameDiscoverer = new DefaultParameterNameDiscoverer();

    public NoRepeatSubmitAspect(RedissonClient redissonClient) {
        this.redissonClient = redissonClient;
    }

    @Around("@annotation(noRepeatSubmit)")
    public Object around(ProceedingJoinPoint joinPoint, NoRepeatSubmit noRepeatSubmit) throws Throwable {
        MethodSignature signature = (MethodSignature) joinPoint.getSignature();
        Method method = signature.getMethod();
        String baseKey = buildRedisKey(joinPoint, method, noRepeatSubmit);
        RBucket<String> successBucket = redissonClient.getBucket(baseKey + SUCCESS_SUFFIX);
        RBucket<String> uncertainBucket = redissonClient.getBucket(baseKey + UNCERTAIN_SUFFIX);

        if (successBucket.isExists() || uncertainBucket.isExists()) {
            return reject(signature, noRepeatSubmit.message());
        }

        RLock processingLock = redissonClient.getLock(baseKey + PROCESSING_SUFFIX);
        boolean locked = false;
        try {
            /*
             * No lease time is supplied intentionally. Redisson's watchdog
             * renews the lock while the current JVM is alive, so a request
             * taking longer than the old fixed TTL cannot silently release
             * the processing guard halfway through execution.
             */
            locked = processingLock.tryLock();
            if (!locked) {
                return reject(signature, noRepeatSubmit.message());
            }

            // Another request may have completed between the first check and
            // lock acquisition, so always check the terminal markers again.
            if (successBucket.isExists() || uncertainBucket.isExists()) {
                return reject(signature, noRepeatSubmit.message());
            }

            Object result;
            try {
                result = joinPoint.proceed();
            } catch (Throwable ex) {
                handleException(uncertainBucket, noRepeatSubmit, baseKey);
                throw ex;
            }

            // A business failure returned as Result.fail is retryable by
            // default: only successful submissions create the dedup marker.
            if (isSuccessful(result)) {
                try {
                    successBucket.set(UUID.randomUUID().toString(),
                            noRepeatSubmit.interval(), noRepeatSubmit.timeUnit());
                } catch (RuntimeException markerFailure) {
                    // The business result is already successful. Do not turn
                    // a marker-write outage into a false business failure;
                    // the service/DB idempotency constraint remains the final
                    // correctness guard.
                    log.error("write no-repeat success marker failed, key={}", baseKey, markerFailure);
                }
            }
            return result;
        } finally {
            if (locked) {
                try {
                    if (processingLock.isHeldByCurrentThread()) {
                        processingLock.unlock();
                    }
                } catch (RuntimeException unlockFailure) {
                    // If Redis is temporarily unavailable, the Redisson
                    // watchdog/lock lease is still the fallback. Never mask
                    // the original controller result or exception here.
                    log.error("release no-repeat processing lock failed, key={}", baseKey, unlockFailure);
                }
            }
        }
    }

    private void handleException(RBucket<String> uncertainBucket,
                                 NoRepeatSubmit noRepeatSubmit,
                                 String baseKey) {
        if (noRepeatSubmit.releaseOnException()) {
            return;
        }

        // An exception does not always mean the business operation rolled
        // back. Keep a short uncertainty marker to avoid an immediate replay;
        // a business reconciliation/idempotency check should resolve longer
        // running operations.
        try {
            uncertainBucket.set(UUID.randomUUID().toString(),
                    noRepeatSubmit.interval(), noRepeatSubmit.timeUnit());
        } catch (RuntimeException markerFailure) {
            log.error("write no-repeat uncertainty marker failed, key={}", baseKey, markerFailure);
        }
    }

    private boolean isSuccessful(Object result) {
        if (result instanceof Result response) {
            return Boolean.TRUE.equals(response.getSuccess());
        }
        return true;
    }

    private Object reject(MethodSignature signature, String message) {
        if (Result.class.isAssignableFrom(signature.getReturnType())) {
            return Result.fail(message);
        }
        throw new RuntimeException(message);
    }

    private String buildRedisKey(ProceedingJoinPoint joinPoint, Method method, NoRepeatSubmit noRepeatSubmit) {
        String userKey = resolveUserKey();
        String businessKey = resolveBusinessKey(joinPoint, method, noRepeatSubmit.key());
        return KEY_PREFIX + userKey + ":" + businessKey;
    }

    private String resolveBusinessKey(ProceedingJoinPoint joinPoint, Method method, String keyExpression) {
        if (keyExpression == null || keyExpression.isBlank()) {
            return method.getDeclaringClass().getName() + "#" + method.getName();
        }
        EvaluationContext context = new MethodBasedEvaluationContext(null, method, joinPoint.getArgs(),
                parameterNameDiscoverer);
        Object value = parser.parseExpression(keyExpression).getValue(context);
        return value == null ? "null" : value.toString();
    }

    private String resolveUserKey() {
        UserDTO user = UserHolder.getUser();
        if (user != null && user.getId() != null) {
            return "user:" + user.getId();
        }

        HttpServletRequest request = currentRequest();
        if (request != null) {
            return "ip:" + ClientIpUtils.resolveClientIp(request);
        }
        return "anonymous";
    }

    private HttpServletRequest currentRequest() {
        RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
        if (attributes instanceof ServletRequestAttributes servletRequestAttributes) {
            return servletRequestAttributes.getRequest();
        }
        return null;
    }
}
