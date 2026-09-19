package com.hmdp.purchase;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class PurchaseConsumer {
    private final ObjectMapper mapper;
    private final PurchaseProcessor processor;
    private final PurchaseFailures failures;
    private final MeterRegistry metrics;

    public void consume(ConsumerRecord<String,String> record,Acknowledgment acknowledgment) {
        final PurchaseMessage message;
        try { message=mapper.readValue(record.value(),PurchaseMessage.class); }
        catch (JsonProcessingException error) { throw new IllegalArgumentException("Malformed purchase JSON",error); }
        if (message==null) throw new IllegalArgumentException("Null purchase message");
        PurchaseResult result=processor.process(message);
        metrics.summary("hmdp.purchase.queue.age.ms").record(Math.max(0,System.currentTimeMillis()-message.admittedAt()));
        metrics.counter("hmdp.purchase.processed","status",result.status()).increment();
        // Processor's TransactionTemplate has already committed. Never acknowledge in its transaction.
        acknowledgment.acknowledge();
    }
    public void quarantine(ConsumerRecord<String,String> record,Acknowledgment acknowledgment) {
        failures.store(record);
        metrics.counter("hmdp.purchase.quarantined").increment();
        acknowledgment.acknowledge();
    }
}
