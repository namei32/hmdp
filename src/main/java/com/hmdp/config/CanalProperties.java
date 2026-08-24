package com.hmdp.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Getter
@Setter
@ConfigurationProperties(prefix = "hmdp.canal")
public class CanalProperties {
    private boolean enabled = false;
    private String host = "127.0.0.1";
    private int port = 11111;
    private String destination = "example";
    private String username = "";
    private String password = "";
    private String filter = "hmdp\\.tb_(shop|voucher)";
    private int batchSize = 100;
    private long reconnectDelayMillis = 5000L;
}
