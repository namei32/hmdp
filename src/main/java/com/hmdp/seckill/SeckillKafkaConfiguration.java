package com.hmdp.seckill;

import com.hmdp.messaging.KafkaTopics;
import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

@Configuration
public class SeckillKafkaConfiguration {
    @Bean
    public NewTopic seckillOrderCreatedTopic(@Value("${hmdp.seckill.order.kafka-replicas:1}") int replicas,
                                           @Value("${hmdp.purchase.min-insync-replicas:1}") int minIsr) {
        return TopicBuilder.name(KafkaTopics.COUPON_ORDER_EVENTS).partitions(3).replicas(replicas)
                .config("min.insync.replicas",Integer.toString(minIsr))
                .config("unclean.leader.election.enable","false").config("cleanup.policy","delete").build();
    }
}
