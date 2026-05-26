package com.hmdp.auth;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import jakarta.annotation.PostConstruct;
import java.time.Duration;

@Data
@Component
@ConfigurationProperties(prefix = "hmdp.jwt")
public class JwtProperties {

    private String secret;

    private String issuer = "hmdp";

    private Duration accessTokenTtl = Duration.ofMinutes(30);

    private Duration refreshTokenTtl = Duration.ofDays(7);

    @PostConstruct
    public void validate() {
        if (!StringUtils.hasText(secret) || secret.length() < 32) {
            throw new IllegalStateException("hmdp.jwt.secret must be at least 32 characters");
        }
    }
}
