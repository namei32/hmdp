package com.hmdp.auth;

import cn.hutool.core.exceptions.ValidateException;
import cn.hutool.jwt.JWT;
import cn.hutool.jwt.JWTUtil;
import cn.hutool.jwt.JWTValidator;
import cn.hutool.jwt.RegisteredPayload;
import com.hmdp.dto.UserDTO;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

@Service
public class JwtTokenService {

    private static final String CLAIM_NICK_NAME = "nickName";
    private static final String CLAIM_ICON = "icon";
    private static final String BEARER_PREFIX = "Bearer ";

    private final JwtProperties properties;
    private final byte[] secretKey;

    public JwtTokenService(JwtProperties properties) {
        this.properties = properties;
        this.secretKey = properties.getSecret().getBytes(StandardCharsets.UTF_8);
    }

    public String createAccessToken(UserDTO user) {
        Instant now = Instant.now();
        Map<String, Object> payload = new HashMap<>();
        payload.put(RegisteredPayload.ISSUER, properties.getIssuer());
        payload.put(RegisteredPayload.SUBJECT, String.valueOf(user.getId()));
        payload.put(RegisteredPayload.ISSUED_AT, Date.from(now));
        payload.put(RegisteredPayload.EXPIRES_AT, Date.from(now.plus(properties.getAccessTokenTtl())));
        payload.put(RegisteredPayload.JWT_ID, UUID.randomUUID().toString());
        payload.put(CLAIM_NICK_NAME, user.getNickName());
        payload.put(CLAIM_ICON, user.getIcon());
        return JWTUtil.createToken(payload, secretKey);
    }

    public UserDTO parseUser(String token) {
        JWT jwt = parseAndValidate(token);
        UserDTO user = new UserDTO();
        user.setId(Long.valueOf(String.valueOf(jwt.getPayload(RegisteredPayload.SUBJECT))));
        user.setNickName(toString(jwt.getPayload(CLAIM_NICK_NAME)));
        user.setIcon(toString(jwt.getPayload(CLAIM_ICON)));
        return user;
    }

    public String parseTokenId(String token) {
        JWT jwt = parseAndValidate(token);
        return toString(jwt.getPayload(RegisteredPayload.JWT_ID));
    }

    public long getRemainingSeconds(String token) {
        JWT jwt = parseAndValidate(token);
        Instant expiresAt = toInstant(jwt.getPayload(RegisteredPayload.EXPIRES_AT));
        long seconds = Duration.between(Instant.now(), expiresAt).getSeconds();
        return Math.max(seconds, 0L);
    }

    public long getAccessTokenTtlSeconds() {
        return properties.getAccessTokenTtl().toSeconds();
    }

    public long getRefreshTokenTtlSeconds() {
        return properties.getRefreshTokenTtl().toSeconds();
    }

    public String resolveToken(String authorization) {
        if (authorization == null || authorization.isBlank()) {
            return null;
        }
        if (authorization.startsWith(BEARER_PREFIX)) {
            return authorization.substring(BEARER_PREFIX.length()).trim();
        }
        return authorization.trim();
    }

    private JWT parseAndValidate(String token) {
        try {
            JWT jwt = JWTUtil.parseToken(token).setKey(secretKey);
            if (!jwt.verify()) {
                throw new IllegalArgumentException("Invalid JWT signature");
            }
            JWTValidator.of(jwt).validateDate();
            Object issuer = jwt.getPayload(RegisteredPayload.ISSUER);
            if (!properties.getIssuer().equals(String.valueOf(issuer))) {
                throw new IllegalArgumentException("Invalid JWT issuer");
            }
            return jwt;
        } catch (ValidateException | IllegalArgumentException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException("Invalid JWT token", ex);
        }
    }

    private String toString(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private Instant toInstant(Object value) {
        if (value instanceof Date date) {
            return date.toInstant();
        }
        if (value instanceof Number number) {
            long epoch = number.longValue();
            return epoch > 10_000_000_000L ? Instant.ofEpochMilli(epoch) : Instant.ofEpochSecond(epoch);
        }
        if (value instanceof String text) {
            long epoch = Long.parseLong(text);
            return text.length() > 10 ? Instant.ofEpochMilli(epoch) : Instant.ofEpochSecond(epoch);
        }
        throw new IllegalArgumentException("Invalid JWT expiration");
    }
}
