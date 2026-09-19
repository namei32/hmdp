package com.hmdp.purchase;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.common.config.TopicConfig;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.util.backoff.FixedBackOff;

import java.util.HashMap;

@Configuration
public class PurchaseKafkaConfiguration {
    @Bean("purchaseRequestContainer")
    public org.springframework.kafka.listener.ConcurrentMessageListenerContainer<String,String> requestContainer(
            @org.springframework.beans.factory.annotation.Qualifier("purchaseListenerFactory") ConcurrentKafkaListenerContainerFactory<String,String> factory,
            PurchaseConsumer consumer) {
        var container=factory.createContainer(PurchasePublisher.REQUESTS);
        container.setBeanName("purchaseRequests");
        container.getContainerProperties().setGroupId(PurchasePublisher.GROUP);
        container.setupMessageListener((org.springframework.kafka.listener.AcknowledgingMessageListener<String,String>)consumer::consume);
        return container;
    }
    @Bean("purchaseFailureContainer")
    public org.springframework.kafka.listener.ConcurrentMessageListenerContainer<String,String> failureContainer(
            @org.springframework.beans.factory.annotation.Qualifier("purchaseDltListenerFactory") ConcurrentKafkaListenerContainerFactory<String,String> factory,
            PurchaseConsumer consumer) {
        var container=factory.createContainer(PurchasePublisher.DLT);
        container.setBeanName("purchaseFailures");
        container.getContainerProperties().setGroupId("coupon-purchase-failures-v2");
        container.setupMessageListener((org.springframework.kafka.listener.AcknowledgingMessageListener<String,String>)consumer::quarantine);
        return container;
    }
    @Bean public KafkaAdmin.NewTopics purchaseTopics(PurchaseProperties p) {
        if (p.getPartitions()<1 || p.getReplicas()<1 || p.getMinInsyncReplicas()<1
                || p.getMinInsyncReplicas()>p.getReplicas() || p.getMaxQueueSeconds()<1)
            throw new IllegalArgumentException("Invalid purchase Kafka topology or queue deadline");
        return new KafkaAdmin.NewTopics(topic(PurchasePublisher.REQUESTS,p),topic(PurchasePublisher.DLT,p));
    }
    private org.apache.kafka.clients.admin.NewTopic topic(String name,PurchaseProperties p) {
        return TopicBuilder.name(name).partitions(p.getPartitions()).replicas(p.getReplicas())
                .config(TopicConfig.MIN_IN_SYNC_REPLICAS_CONFIG,Integer.toString(p.getMinInsyncReplicas()))
                .config(TopicConfig.UNCLEAN_LEADER_ELECTION_ENABLE_CONFIG,"false")
                .config(TopicConfig.CLEANUP_POLICY_CONFIG,"delete")
                .config(TopicConfig.RETENTION_MS_CONFIG,Long.toString(p.getRetentionMillis())).build();
    }
    @Bean("purchaseListenerFactory")
    public ConcurrentKafkaListenerContainerFactory<String,String> requests(KafkaProperties kafka,PurchaseProperties p,
                                                                          PurchasePublisher publisher) {
        var factory=factory(kafka,p);
        var errors=new DefaultErrorHandler(publisher::quarantine,
                new FixedBackOff(p.getRetryBackoffMillis(),p.getRetryAttempts()));
        errors.addNotRetryableExceptions(IllegalArgumentException.class);
        errors.setCommitRecovered(true);
        factory.setCommonErrorHandler(errors);
        return factory;
    }
    @Bean("purchaseDltListenerFactory")
    public ConcurrentKafkaListenerContainerFactory<String,String> dlt(KafkaProperties kafka,PurchaseProperties p) {
        var factory=factory(kafka,p);
        // A database outage must never cause DLT records to be logged and discarded.
        var errors=new DefaultErrorHandler(new FixedBackOff(1000,FixedBackOff.UNLIMITED_ATTEMPTS));
        errors.setClassifications(java.util.Map.of(Exception.class,true),true);
        factory.setCommonErrorHandler(errors);
        return factory;
    }
    private ConcurrentKafkaListenerContainerFactory<String,String> factory(KafkaProperties kafka,PurchaseProperties p) {
        var config=new HashMap<>(kafka.buildConsumerProperties());
        config.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG,false);
        config.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG,"none");
        config.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG,10);
        config.put(ConsumerConfig.MAX_POLL_INTERVAL_MS_CONFIG,300000);
        config.put(ConsumerConfig.ALLOW_AUTO_CREATE_TOPICS_CONFIG,false);
        var factory=new ConcurrentKafkaListenerContainerFactory<String,String>();
        factory.setConsumerFactory(new DefaultKafkaConsumerFactory<>(config,new StringDeserializer(),new StringDeserializer()));
        factory.setConcurrency(p.getConcurrency());
        factory.setAutoStartup(p.isListenerEnabled());
        factory.getContainerProperties().setAckMode(ContainerProperties.AckMode.MANUAL_IMMEDIATE);
        factory.getContainerProperties().setSyncCommits(true);
        factory.getContainerProperties().setAssignmentCommitOption(ContainerProperties.AssignmentCommitOption.NEVER);
        factory.getContainerProperties().setConsumerRebalanceListener(new org.springframework.kafka.listener.ConsumerAwareRebalanceListener() {
            @Override public void onPartitionsAssigned(org.apache.kafka.clients.consumer.Consumer<?,?> consumer,
                                                       java.util.Collection<org.apache.kafka.common.TopicPartition> partitions) {
                if (partitions.isEmpty()) return;
                var committed=consumer.committed(new java.util.HashSet<>(partitions));
                var starts=consumer.beginningOffsets(partitions);
                for (var partition:partitions) {
                    var offset=committed.get(partition);
                    if (offset==null) {
                        if (starts.get(partition)!=0L)
                            throw new IllegalStateException("No offset for retained purchase log; operator recovery required: "+partition);
                        consumer.seek(partition,0L);
                    } else if (offset.offset()<starts.get(partition)) {
                        throw new IllegalStateException("Purchase offset was removed by retention: "+partition);
                    }
                }
            }
        });
        return factory;
    }
    @Bean("purchaseScheduler") public ThreadPoolTaskScheduler scheduler() {
        var scheduler=new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(2); scheduler.setThreadNamePrefix("purchase-health-");
        scheduler.setRemoveOnCancelPolicy(true); return scheduler;
    }
}
