package com.hmdp.ratelimit.aspect;

import com.hmdp.dto.Result;
import com.hmdp.dto.UserDTO;
import com.hmdp.ratelimit.annotation.NoRepeatSubmit;
import com.hmdp.utils.UserHolder;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.reflect.MethodSignature;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.redisson.api.RBucket;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;

import java.lang.reflect.Method;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class NoRepeatSubmitAspectTest {

    private NoRepeatSubmitAspect aspect;

    @Mock
    private RedissonClient redissonClient;
    @Mock
    private RBucket<String> bucket;
    @Mock
    private RLock lock;
    @Mock
    private ProceedingJoinPoint joinPoint;
    @Mock
    private MethodSignature signature;

    private Method method;
    private NoRepeatSubmit annotation;

    @BeforeEach
    void setUp() throws NoSuchMethodException {
        aspect = new NoRepeatSubmitAspect(redissonClient);
        method = DemoController.class.getDeclaredMethod("submit", Long.class);
        annotation = method.getAnnotation(NoRepeatSubmit.class);
        UserDTO user = new UserDTO();
        user.setId(7L);
        UserHolder.saveUser(user);

        when(joinPoint.getSignature()).thenReturn(signature);
        when(joinPoint.getArgs()).thenReturn(new Object[]{100L});
        when(signature.getMethod()).thenReturn(method);
        lenient().when(signature.getReturnType()).thenReturn(Result.class);
        lenient().when(redissonClient.<String>getBucket(anyString())).thenReturn(bucket);
        lenient().when(redissonClient.getLock(anyString())).thenReturn(lock);
        lenient().when(bucket.isExists()).thenReturn(false);
        lenient().when(lock.isHeldByCurrentThread()).thenReturn(true);
    }

    @AfterEach
    void tearDown() {
        UserHolder.removeUser();
    }

    @Test
    void around_shouldProceedAndWriteSuccessMarker() throws Throwable {
        Result expected = Result.ok(1L);
        when(lock.tryLock()).thenReturn(true);
        when(joinPoint.proceed()).thenReturn(expected);

        Object result = aspect.around(joinPoint, annotation);

        assertThat(result).isSameAs(expected);
        verify(redissonClient).getLock("repeat:submit:user:7:seckill:100:processing");
        verify(joinPoint).proceed();
        verify(bucket).set(anyString(), eq(3L), eq(TimeUnit.SECONDS));
        verify(lock).unlock();
    }

    @Test
    void around_shouldRejectWhenSuccessMarkerExists() throws Throwable {
        when(bucket.isExists()).thenReturn(true);

        Object result = aspect.around(joinPoint, annotation);

        assertThat(result).isInstanceOf(Result.class);
        Result response = (Result) result;
        assertThat(response.getSuccess()).isFalse();
        assertThat(response.getErrorMsg()).isEqualTo("请勿重复点击下单");
        verify(redissonClient, never()).getLock(anyString());
        verify(joinPoint, never()).proceed();
    }

    @Test
    void around_shouldRejectWhenProcessingLockIsBusy() throws Throwable {
        when(lock.tryLock()).thenReturn(false);

        Object result = aspect.around(joinPoint, annotation);

        assertThat(result).isInstanceOf(Result.class);
        Result response = (Result) result;
        assertThat(response.getSuccess()).isFalse();
        assertThat(response.getErrorMsg()).isEqualTo("请勿重复点击下单");
        verify(joinPoint, never()).proceed();
        verify(lock, never()).unlock();
    }

    @Test
    void around_shouldReleaseProcessingLockForBusinessFailure() throws Throwable {
        when(lock.tryLock()).thenReturn(true);
        when(joinPoint.proceed()).thenReturn(Result.fail("库存不足"));

        Object result = aspect.around(joinPoint, annotation);

        assertThat(result).isInstanceOf(Result.class);
        verify(bucket, never()).set(anyString(), eq(3L), eq(TimeUnit.SECONDS));
        verify(lock).unlock();
    }

    @Test
    void around_shouldKeepUncertaintyMarkerWhenExceptionIsThrown() throws Throwable {
        when(lock.tryLock()).thenReturn(true);
        when(joinPoint.proceed()).thenThrow(new IllegalStateException("unknown result"));

        assertThatThrownBy(() -> aspect.around(joinPoint, annotation))
                .isInstanceOf(IllegalStateException.class);

        verify(bucket).set(anyString(), eq(3L), eq(TimeUnit.SECONDS));
        verify(lock).unlock();
    }

    @Test
    void around_shouldReleaseImmediatelyWhenExceptionIsConfiguredRetryable() throws Throwable {
        Method retryableMethod = DemoController.class.getDeclaredMethod("retryableSubmit", Long.class);
        NoRepeatSubmit retryableAnnotation = retryableMethod.getAnnotation(NoRepeatSubmit.class);
        when(signature.getMethod()).thenReturn(retryableMethod);
        when(lock.tryLock()).thenReturn(true);
        when(joinPoint.proceed()).thenThrow(new IllegalStateException("rolled back"));

        assertThatThrownBy(() -> aspect.around(joinPoint, retryableAnnotation))
                .isInstanceOf(IllegalStateException.class);

        verify(bucket, never()).set(anyString(), eq(3L), eq(TimeUnit.SECONDS));
        verify(lock).unlock();
    }

    static class DemoController {
        @NoRepeatSubmit(key = "'seckill:' + #voucherId", interval = 3, message = "请勿重复点击下单")
        Result submit(Long voucherId) {
            return Result.ok(voucherId);
        }

        @NoRepeatSubmit(key = "'seckill:' + #voucherId", interval = 3,
                message = "请勿重复点击下单", releaseOnException = true)
        Result retryableSubmit(Long voucherId) {
            return Result.ok(voucherId);
        }
    }
}
