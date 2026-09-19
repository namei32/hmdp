package com.hmdp.purchase;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.support.Acknowledgment;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class PurchaseConsumerTest {
    @Test void failedTransactionCannotCommitOffset() throws Exception {
        var processor=mock(PurchaseProcessor.class);
        var failures=mock(PurchaseFailures.class);
        var mapper=new ObjectMapper();
        var listener=new PurchaseConsumer(mapper,processor,failures,new SimpleMeterRegistry());
        var message=new PurchaseMessage(2,java.util.UUID.randomUUID().toString(),10,20,System.currentTimeMillis());
        when(processor.process(message)).thenThrow(new IllegalStateException("database offline"));
        var ack=mock(Acknowledgment.class);
        var record=new ConsumerRecord<>(PurchasePublisher.REQUESTS,0,0L,"10:20",mapper.writeValueAsString(message));
        assertThatThrownBy(()->listener.consume(record,ack)).hasMessage("database offline");
        verifyNoInteractions(ack);
    }
    @Test void offsetFollowsCompletedTransactionAndDltFollowsDurableSave() throws Exception {
        var processor=mock(PurchaseProcessor.class);var failures=mock(PurchaseFailures.class);
        var mapper=new ObjectMapper();var listener=new PurchaseConsumer(mapper,processor,failures,new SimpleMeterRegistry());
        var message=new PurchaseMessage(2,java.util.UUID.randomUUID().toString(),10,20,System.currentTimeMillis());
        when(processor.process(message)).thenReturn(PurchaseResult.success(message.requestId(),99));
        var ack=mock(Acknowledgment.class);
        var record=new ConsumerRecord<>(PurchasePublisher.REQUESTS,0,0L,"10:20",mapper.writeValueAsString(message));
        listener.consume(record,ack);
        var order=inOrder(processor,ack);order.verify(processor).process(message);order.verify(ack).acknowledge();
        var dltAck=mock(Acknowledgment.class);
        doThrow(new IllegalStateException("audit db offline")).when(failures).store(record);
        assertThatThrownBy(()->listener.quarantine(record,dltAck)).hasMessage("audit db offline");
        verifyNoInteractions(dltAck);
    }
    @Test void failedDltPublicationIsNotTreatedAsRecovery() {
        var publisher=mock(PurchasePublisher.class);
        doThrow(new IllegalStateException("broker offline")).when(publisher).quarantine(any(),any());
        var properties=new PurchaseProperties();properties.setRetryAttempts(0);
        var factory=new PurchaseKafkaConfiguration().requests(new org.springframework.boot.autoconfigure.kafka.KafkaProperties(),properties,publisher);
        var handler=(org.springframework.kafka.listener.DefaultErrorHandler)factory.createContainer(PurchasePublisher.REQUESTS).getCommonErrorHandler();
        var record=new ConsumerRecord<>(PurchasePublisher.REQUESTS,0,0L,"k","body");
        assertThat(handler.handleOne(new IllegalStateException("db failed"),record,
                mock(org.apache.kafka.clients.consumer.Consumer.class),mock(org.springframework.kafka.listener.MessageListenerContainer.class))).isFalse();
    }
}
