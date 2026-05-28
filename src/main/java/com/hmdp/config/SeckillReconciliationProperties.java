package com.hmdp.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Data
@Component
@ConfigurationProperties(prefix = "hmdp.seckill.reconciliation")
public class SeckillReconciliationProperties {

    private boolean enabled = true;

    private long fixedDelay = 60000L;

    private long pendingStaleSeconds = 600L;

    private long outboxStaleSeconds = 300L;

    private int scanCount = 500;

    private int maxPendingKeys = 1000;

    private int maxOutboxRows = 100;

    private int dbOrderCheckLimit = 500;
}
