package com.hmdp.purchase;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

@Component
public class PurchasePublisher implements DisposableBean {
    public static final String REQUESTS="coupon.purchase.request.v2";
    public static final String DLT=REQUESTS+".dlt";
    public static final String GROUP="coupon-order-create-v2";
    private final DefaultKafkaProducerFactory<String,String> factory;
    private final KafkaTemplate<String,String> template;
    private final ObjectMapper mapper;
    private final PurchaseProperties properties;

    public PurchasePublisher(KafkaProperties kafka, ObjectMapper mapper, PurchaseProperties properties) {
        this.mapper=mapper; this.properties=properties;
        var config=new HashMap<>(kafka.buildProducerProperties());
        config.put(ProducerConfig.ACKS_CONFIG,"all");
        config.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG,true);
        config.put(ProducerConfig.RETRIES_CONFIG,Integer.MAX_VALUE);
        config.put(ProducerConfig.MAX_IN_FLIGHT_REQUESTS_PER_CONNECTION,5);
        config.put(ProducerConfig.MAX_BLOCK_MS_CONFIG,properties.getSendTimeoutMillis());
        config.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG,Math.max(10000,properties.getSendTimeoutMillis()*2));
        config.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG,Math.max(3000,properties.getSendTimeoutMillis()));
        factory=new DefaultKafkaProducerFactory<>(config,new StringSerializer(),new StringSerializer());
        template=new KafkaTemplate<>(factory);
    }
    public CompletableFuture<SendResult<String,String>> send(PurchaseMessage message) {
        try { return sendRaw(message.userId()+":"+message.voucherId(),mapper.writeValueAsString(message)); }
        catch (JsonProcessingException error) { throw new IllegalArgumentException("Cannot serialize purchase",error); }
    }
    public CompletableFuture<SendResult<String,String>> sendRaw(String key, String body) {
        return template.send(REQUESTS,key,body);
    }
    public void quarantine(ConsumerRecord<?,?> record, Exception error) {
        var headers=new RecordHeaders();
        header(headers,"purchase-source-topic",record.topic());
        header(headers,"purchase-source-partition",Integer.toString(record.partition()));
        header(headers,"purchase-source-offset",Long.toString(record.offset()));
        Throwable cause=error;
        while(cause.getCause()!=null && cause.getCause()!=cause) cause=cause.getCause();
        header(headers,"purchase-error",cause.getClass().getSimpleName());
        // Preserve malformed JSON verbatim; the DLT consumer must not depend on deserialization.
        var message=new ProducerRecord<String,String>(DLT,record.partition(),null,
                record.key()==null?null:record.key().toString(),record.value()==null?null:record.value().toString(),headers);
        try { template.send(message).get(properties.getSendTimeoutMillis(),TimeUnit.MILLISECONDS); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IllegalStateException(interrupted); }
        catch (Exception failure) { throw new IllegalStateException("DLT publication was not confirmed; retain source offset",failure); }
    }
    private static void header(RecordHeaders headers,String key,String value) {
        headers.add(key,value.getBytes(StandardCharsets.UTF_8));
    }
    @Override public void destroy() { factory.destroy(); }
}
