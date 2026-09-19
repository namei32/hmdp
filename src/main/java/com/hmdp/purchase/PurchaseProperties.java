package com.hmdp.purchase;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Data
@Component
@ConfigurationProperties("hmdp.purchase")
public class PurchaseProperties {
    private int partitions = 6;
    private int replicas = 1;
    private int minInsyncReplicas = 1;
    private int concurrency = 3;
    private int maxInFlight = 32;
    private int sendTimeoutMillis = 3000;
    private int maxQueueSeconds = 300;
    private long maxLag = 10000;
    private int healthMaxAgeMillis = 15000;
    private long retentionMillis = 604800000L;
    private int retryAttempts = 3;
    private long retryBackoffMillis = 1000;
    private boolean listenerEnabled = true;
    private long reservationLeaseMillis = 15000;
}
