package com.hmdp.cache;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CacheInvalidationMessage {
    private String cacheName;
    private Long key;
    private String reason;
    private long publishedAt;
}
