package com.hmdp.purchase;

import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.common.TopicPartition;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.concurrent.TimeUnit;

@Component
public class PurchaseKafkaHealth implements DisposableBean {
    private final Admin admin;
    private final PurchaseProperties properties;
    private volatile long checkedAt,lag=-1;
    private volatile boolean healthy;
    public PurchaseKafkaHealth(KafkaProperties kafka,PurchaseProperties properties,MeterRegistry metrics) {
        this.properties=properties;
        var config=new HashMap<>(kafka.buildAdminProperties(null));
        config.put("default.api.timeout.ms",3000); config.put("request.timeout.ms",3000);
        admin=Admin.create(config);
        metrics.gauge("hmdp.purchase.kafka.lag",this,h->h.lag);
        metrics.gauge("hmdp.purchase.kafka.ready",this,h->h.ready()?1:0);
    }
    public boolean ready() {
        return healthy && System.currentTimeMillis()-checkedAt<properties.getHealthMaxAgeMillis()
                && lag<properties.getMaxLag();
    }
    @Scheduled(fixedDelayString="${hmdp.purchase.health-delay-ms:3000}",scheduler="purchaseScheduler")
    public void refresh() {
        try {
            var topic=admin.describeTopics(java.util.List.of(PurchasePublisher.REQUESTS)).allTopicNames()
                    .get(3,TimeUnit.SECONDS).get(PurchasePublisher.REQUESTS);
            var resource=new org.apache.kafka.common.config.ConfigResource(
                    org.apache.kafka.common.config.ConfigResource.Type.TOPIC,PurchasePublisher.REQUESTS);
            var configuration=admin.describeConfigs(java.util.List.of(resource)).all().get(3,TimeUnit.SECONDS).get(resource);
            long retention=Long.parseLong(configuration.get("retention.ms").value());
            if (Integer.parseInt(configuration.get("min.insync.replicas").value())<properties.getMinInsyncReplicas()
                    || !"delete".equals(configuration.get("cleanup.policy").value())
                    || !"false".equals(configuration.get("unclean.leader.election.enable").value())
                    || (retention>=0 && retention<properties.getRetentionMillis())) { healthy=false; return; }
            var ends=new HashMap<TopicPartition,OffsetSpec>();
            var starts=new HashMap<TopicPartition,OffsetSpec>();
            for (var partition:topic.partitions()) {
                if (partition.isr().size()<properties.getMinInsyncReplicas()
                        || partition.replicas().size()<properties.getReplicas()) { healthy=false; return; }
                var key=new TopicPartition(topic.name(),partition.partition());
                ends.put(key,OffsetSpec.latest()); starts.put(key,OffsetSpec.earliest());
            }
            var latest=admin.listOffsets(ends).all().get(3,TimeUnit.SECONDS);
            var earliest=admin.listOffsets(starts).all().get(3,TimeUnit.SECONDS);
            var committed=admin.listConsumerGroupOffsets(PurchasePublisher.GROUP).partitionsToOffsetAndMetadata().get(3,TimeUnit.SECONDS);
            long total=0;
            for (var entry:latest.entrySet()) {
                long start=earliest.get(entry.getKey()).offset();
                var offset=committed.get(entry.getKey());
                if ((offset==null && start>0) || (offset!=null && offset.offset()<start)) { healthy=false; return; }
                total+=Math.max(0,entry.getValue().offset()-(offset==null?start:offset.offset()));
            }
            lag=total; checkedAt=System.currentTimeMillis(); healthy=true;
        } catch (Exception error) { healthy=false; if (error instanceof InterruptedException) Thread.currentThread().interrupt(); }
    }
    @Override public void destroy() { admin.close(java.time.Duration.ofSeconds(2)); }
}
