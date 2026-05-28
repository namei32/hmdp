package com.hmdp.config;

import com.hmdp.cache.CacheInvalidationConstants;
import com.hmdp.cache.CacheInvalidationSubscriber;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

@Configuration
public class CacheInvalidationConfig {

    @Bean
    public RedisMessageListenerContainer cacheInvalidationRedisMessageListenerContainer(
            RedisConnectionFactory redisConnectionFactory,
            CacheInvalidationSubscriber cacheInvalidationSubscriber) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(redisConnectionFactory);
        container.addMessageListener(
                cacheInvalidationSubscriber,
                new ChannelTopic(CacheInvalidationConstants.CHANNEL));
        return container;
    }
}
