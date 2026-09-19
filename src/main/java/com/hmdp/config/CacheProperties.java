package com.hmdp.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties(prefix = "hmdp.cache")
public class CacheProperties {

    /**
     * Enables the in-process Caffeine tier. This switch also makes it possible
     * to compare Redis-only and two-level cache behavior with the same binary.
     */
    private boolean localEnabled = true;

    public boolean isLocalEnabled() {
        return localEnabled;
    }

    public void setLocalEnabled(boolean localEnabled) {
        this.localEnabled = localEnabled;
    }
}
