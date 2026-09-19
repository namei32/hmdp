package com.hmdp.seckill;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration
public class SeckillWorkerConfiguration {
    @Bean("taskScheduler")
    public ThreadPoolTaskScheduler defaultScheduler() {
        ThreadPoolTaskScheduler scheduler=new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(2);
        scheduler.setThreadNamePrefix("application-schedule-");
        return scheduler;
    }
    @Bean("seckillWorkerScheduler")
    public ThreadPoolTaskScheduler scheduler() {
        ThreadPoolTaskScheduler scheduler=new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(3);
        scheduler.setThreadNamePrefix("seckill-schedule-");
        scheduler.setRemoveOnCancelPolicy(true);
        return scheduler;
    }
    @Bean("seckillWakeupExecutor")
    public ThreadPoolTaskExecutor executor() {
        ThreadPoolTaskExecutor executor=new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(1);
        executor.setThreadNamePrefix("seckill-wakeup-");
        return executor;
    }
}
