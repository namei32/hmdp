package com.hmdp.service;

import com.hmdp.entity.MessageOutbox;
import com.hmdp.messaging.MessageOutboxStatus;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

class MessageOutboxServiceTest {

    @Test
    void enqueueShouldFailWhenDatabaseInsertReturnsFalse() {
        MessageOutboxService service = spy(new MessageOutboxService());
        doReturn(false).when(service).save(any(MessageOutbox.class));

        assertThatThrownBy(() -> service.enqueue("seckill.order", "1001", new Object()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("outbox save returned false");
    }

    @Test
    void enqueueShouldCreateRetryableInitMessage() {
        MessageOutboxService service = spy(new MessageOutboxService());
        doReturn(true).when(service).save(any(MessageOutbox.class));

        service.enqueue("seckill.order", "1001", new Object());

        ArgumentCaptor<MessageOutbox> captor = ArgumentCaptor.forClass(MessageOutbox.class);
        verify(service).save(captor.capture());
        assertThat(captor.getValue().getStatus()).isEqualTo("INIT");
        assertThat(captor.getValue().getRetryCount()).isZero();
        assertThat(captor.getValue().getNextRetryTime()).isNotNull();
    }

    @Test
    void failureShouldBecomeDeadAfterMaximumRetries() {
        assertThat(MessageOutboxService.statusAfterFailure(MessageOutboxService.MAX_RETRY_COUNT - 1))
                .isEqualTo(MessageOutboxStatus.FAILED);
        assertThat(MessageOutboxService.statusAfterFailure(MessageOutboxService.MAX_RETRY_COUNT))
                .isEqualTo(MessageOutboxStatus.DEAD);
    }
}
