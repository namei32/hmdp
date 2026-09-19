package com.hmdp.seckill;

import com.hmdp.config.SchedulerProperties;
import com.hmdp.trade.CouponTradeProperties;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class SeckillWiringTest {
    @Test void lifecycleOutboxUsesDedicatedScheduler() {
        new ApplicationContextRunner()
                .withUserConfiguration(SeckillWorkerConfiguration.class, SeckillKafkaConfiguration.class,
                        SeckillOrderProperties.class, CouponTradeProperties.class, SchedulerProperties.class, SeckillOrderRepository.class,
                        SeckillOrderTransaction.class, SeckillOrderCache.class, SeckillOrderApplication.class,
                        SeckillOrderWorker.class)
                .withBean(com.hmdp.purchase.ReservationCoordinator.class, () -> mock(com.hmdp.purchase.ReservationCoordinator.class))
                .withBean(JdbcTemplate.class, () -> mock(JdbcTemplate.class))
                .withBean(StringRedisTemplate.class, () -> mock(StringRedisTemplate.class))
                .withBean(PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class))
                .withBean(KafkaTemplate.class, () -> mock(KafkaTemplate.class))
                .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
                .run(context -> {
                    assertThat(context).hasNotFailed().hasSingleBean(SeckillOrderWorker.class);
                    assertThat(context).doesNotHaveBean("seckillTaskWorker").doesNotHaveBean("seckillKafkaListenerFactory");
                    assertThat(context.getBean("taskScheduler")).isNotSameAs(context.getBean("seckillWorkerScheduler"));
                });
    }
}
