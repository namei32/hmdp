package com.hmdp.seckill;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Data
@Component
@ConfigurationProperties(prefix = "hmdp.seckill.order")
public class SeckillOrderProperties {
    private int maxConcurrentOrders = 8;
    private int maxConcurrentQueries = 2;
    private int transactionTimeoutSeconds = 3;
    private int admissionBurst = 40;
    private double admissionRate = 200;
    private int metadataTtlSeconds = 3;
    private int buyerTtlSeconds = 86400;
    private int batchSize = 100;
    private int maxPublishInFlight = 32;
    private int leaseSeconds = 120;
    private int retryMaxSeconds = 30;

    public int batchSize() { return Math.max(1, Math.min(batchSize, 1000)); }

    public long retrySeconds(int attempts) {
        return Math.min(Math.max(1, retryMaxSeconds), 1L << Math.min(Math.max(0, attempts), 10));
    }
}
