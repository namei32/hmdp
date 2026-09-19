package com.hmdp.trade;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Data
@Component
@ConfigurationProperties(prefix = "hmdp.trade")
public class CouponTradeProperties {
    private int paymentSeconds = 900;
    private int batchSize = 100;
    private int leaseSeconds = 30;
    private boolean mockPaymentEnabled = false;
    private String mockCallbackSecret = "";
    public int batchSize() { return Math.max(1, Math.min(batchSize, 500)); }
}
