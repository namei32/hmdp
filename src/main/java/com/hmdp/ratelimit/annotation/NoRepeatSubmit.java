package com.hmdp.ratelimit.annotation;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.concurrent.TimeUnit;

@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface NoRepeatSubmit {

    /**
     * SpEL expression for the business key, for example "'seckill:' + #voucherId".
     */
    String key() default "";

    long interval() default 3L;

    TimeUnit timeUnit() default TimeUnit.SECONDS;

    String message() default "请勿重复提交";

    /**
     * Whether an exception is known to be safe to retry immediately.
     *
     * <p>The default is conservative: an exception can happen after an
     * external side effect has been committed, so the aspect keeps a short
     * uncertainty marker instead of immediately allowing a second request.
     * Set this to {@code true} only when the surrounding business operation
     * guarantees that the exception means a complete rollback.</p>
     */
    boolean releaseOnException() default false;
}
