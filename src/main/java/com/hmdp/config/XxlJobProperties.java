package com.hmdp.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Data
@Component
@ConfigurationProperties(prefix = "xxl.job")
public class XxlJobProperties {

    private boolean enabled = false;

    private Admin admin = new Admin();

    private String accessToken = "";

    private Executor executor = new Executor();

    @Data
    public static class Admin {
        private String addresses = "http://127.0.0.1:8080/xxl-job-admin";
    }

    @Data
    public static class Executor {
        private String appName = "hmdp-job-executor";
        private String address = "";
        private String ip = "";
        private int port = 9999;
        private String logPath = "./logs/xxl-job";
        private int logRetentionDays = 30;
    }
}
