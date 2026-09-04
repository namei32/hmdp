package com.hmdp.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.util.List;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SeckillOrderConsistencyServiceTest {

    @Mock
    private StringRedisTemplate stringRedisTemplate;

    private SeckillOrderConsistencyService service;

    @BeforeEach
    void setUp() {
        service = new SeckillOrderConsistencyService(stringRedisTemplate);
    }

    @Test
    @SuppressWarnings("unchecked")
    void illegalPendingStateTransitionShouldBeRejected() {
        when(stringRedisTemplate.execute(
                any(RedisScript.class), anyList(), any(Object[].class)))
                .thenReturn(-3L);

        boolean changed = service.markSent(1001L);

        assertThat(changed).isFalse();
    }

    @Test
    @SuppressWarnings("unchecked")
    void compensationShouldCarryOrderIdentityAndRefusePersistedOrder() {
        AtomicReference<Object[]> scriptArguments = new AtomicReference<>();
        when(stringRedisTemplate.execute(
                any(RedisScript.class), anyList(), any(Object[].class)))
                .thenAnswer(invocation -> {
                    Object[] allArguments = invocation.getArguments();
                    scriptArguments.set(Arrays.copyOfRange(allArguments, 2, allArguments.length));
                    return 2L;
                });

        boolean compensated = service.compensateReservation(20L, 10L, 1001L, "TEST");

        assertThat(compensated).isFalse();
        assertThat(List.of(scriptArguments.get()))
                .containsSubsequence("10", "20", "1001", "TEST");
    }
}
