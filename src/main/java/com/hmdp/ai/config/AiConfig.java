package com.hmdp.ai.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Data
@Component
@ConfigurationProperties(prefix = "hmdp.ai")
public class AiConfig {
    /** Whether the AI customer service endpoints are enabled. */
    private boolean enabled = false;

    /** Max messages to keep in context window */
    private int contextMaxMessages = 20;

    /** Conversation TTL in Redis (seconds) */
    private int conversationTtl = 1800;
}
