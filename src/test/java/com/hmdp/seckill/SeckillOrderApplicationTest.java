package com.hmdp.seckill;

import com.hmdp.dto.Result;
import com.hmdp.dto.SeckillOrderStatusDTO;
import com.hmdp.dto.UserDTO;
import com.hmdp.utils.UserHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.hmdp.seckill.SeckillOrderCache.Status;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SeckillOrderApplicationTest {
    private final SeckillOrderRepository repository = mock(SeckillOrderRepository.class);
    private final SeckillOrderTransaction transaction = mock(SeckillOrderTransaction.class);
    private final SeckillOrderCache cache = mock(SeckillOrderCache.class);
    private final SeckillOrderProperties properties = new SeckillOrderProperties();

    @AfterEach void clearUser() { UserHolder.removeUser(); }

    private SeckillOrderApplication app() {
        UserDTO user = new UserDTO(); user.setId(10L); UserHolder.saveUser(user);
        return new SeckillOrderApplication(repository, transaction, cache, properties, event -> {});
    }

    @Test void soldOutAndKnownBuyerNeverQueryDatabase() {
        var app = app();
        when(cache.inspect(20, 10, true)).thenReturn(new SeckillOrderCache.Decision(Status.SOLD_OUT, null));
        assertThat(app.place(20L, UUID.randomUUID().toString()).getSuccess()).isFalse();
        when(cache.inspect(20, 10, true)).thenReturn(new SeckillOrderCache.Decision(Status.PURCHASED, 9007199254740993L));
        assertThat(app.place(20L, UUID.randomUUID().toString()).getData()).isEqualTo("9007199254740993");
        verifyNoInteractions(repository, transaction);
    }

    @Test void redisFailureDoesNotFallThroughToUnboundedDatabaseWork() {
        var app = app();
        when(cache.inspect(20, 10, true)).thenThrow(new IllegalStateException("Redis unavailable"));
        assertThat(app.place(20L, null).getSuccess()).isFalse();
        verifyNoInteractions(repository, transaction);
    }

    @Test void missingResultIsUnknownAndForeignOrderIsHidden() {
        var app = app();
        assertThat(((SeckillOrderStatusDTO) app.resultByVoucher(20L).getData()).status()).isEqualTo("UNKNOWN");
        when(repository.purchase(7)).thenReturn(new SeckillOrderRepository.Purchase(7, 99, 20));
        assertThat(app.status(7L).getSuccess()).isFalse();
    }

    @Test void invalidRequestNeverTouchesInfrastructure() {
        var app = app();
        assertThat(app.place(20L, "bad-key").getSuccess()).isFalse();
        assertThat(app.place(-1L, null).getSuccess()).isFalse();
        UserHolder.removeUser();
        assertThat(app.place(20L, null).getSuccess()).isFalse();
        verifyNoInteractions(repository, transaction, cache);
    }

    @Test void saturatedAdmissionReturnsBusyWithoutWaitingForDatabaseConnection() throws Exception {
        properties.setMaxConcurrentOrders(1);
        var app = app();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(cache.inspect(anyLong(), anyLong(), anyBoolean()))
                .thenReturn(new SeckillOrderCache.Decision(Status.ALLOW, null));
        when(transaction.confirm(any())).thenAnswer(call -> {
            entered.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            return call.getArgument(0);
        });
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = executor.submit(() -> {
                UserDTO user = new UserDTO(); user.setId(11L); UserHolder.saveUser(user);
                try { return app.place(20L, null); } finally { UserHolder.removeUser(); }
            });
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                Result result = app.place(20L, null);
                assertThat(result.getSuccess()).isFalse();
                assertThat(result.getErrorMsg()).contains("繁忙");
                verify(transaction, times(1)).confirm(any());
            } finally { release.countDown(); }
            assertThat(first.get(5, TimeUnit.SECONDS).getSuccess()).isTrue();
        }
    }

    @Test void wakeupFailureCannotChangeCommittedSuccessToUnknown() {
        app();
        var app = new SeckillOrderApplication(repository, transaction, cache, properties,
                event -> { throw new IllegalStateException("executor full"); });
        when(cache.inspect(20, 10, true)).thenReturn(new SeckillOrderCache.Decision(Status.ALLOW, null));
        when(transaction.confirm(any())).thenReturn(new SeckillOrderRepository.Purchase(42, 10, 20));
        assertThat(app.place(20L, null).getData()).isEqualTo("42");
    }
}
