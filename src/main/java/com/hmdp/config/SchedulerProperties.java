package com.hmdp.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Data
@Component
@ConfigurationProperties(prefix = "hmdp.scheduler")
public class SchedulerProperties {

    /**
     * Keep Spring @Scheduled jobs enabled by default for local development.
     * Disable this when the same jobs are triggered by XXL-JOB.
     */
    private boolean localEnabled = true;
}
