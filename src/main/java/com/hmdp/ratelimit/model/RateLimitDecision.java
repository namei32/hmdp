package com.hmdp.ratelimit.model;

import lombok.AllArgsConstructor;
import lombok.Data;

@Data
@AllArgsConstructor
public class RateLimitDecision {
    private boolean allowed;
    private boolean blacklistHit;
    private String message;
    private boolean infrastructureError;
    private Long retryAfterSeconds;

    public RateLimitDecision(boolean allowed, boolean blacklistHit, String message) {
        this(allowed, blacklistHit, message, false, null);
    }

    public static RateLimitDecision infrastructureFailure(String message) {
        return new RateLimitDecision(false, false, message, true, 1L);
    }

    public static RateLimitDecision limited(String message, long retryAfterSeconds) {
        return new RateLimitDecision(false, false, message, false, retryAfterSeconds);
    }
}
