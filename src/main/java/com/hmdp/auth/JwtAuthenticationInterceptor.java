package com.hmdp.auth;

import com.hmdp.dto.UserDTO;
import com.hmdp.utils.RedisConstants;
import com.hmdp.utils.UserHolder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.servlet.HandlerInterceptor;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

@Slf4j
@Component
public class JwtAuthenticationInterceptor implements HandlerInterceptor {

    private final JwtTokenService jwtTokenService;
    private final StringRedisTemplate stringRedisTemplate;

    public JwtAuthenticationInterceptor(JwtTokenService jwtTokenService, StringRedisTemplate stringRedisTemplate) {
        this.jwtTokenService = jwtTokenService;
        this.stringRedisTemplate = stringRedisTemplate;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        String token = jwtTokenService.resolveToken(request.getHeader(HttpHeaders.AUTHORIZATION));
        if (!StringUtils.hasText(token)) {
            return true;
        }
        try {
            String tokenId = jwtTokenService.parseTokenId(token);
            Boolean blacklisted = stringRedisTemplate.hasKey(RedisConstants.JWT_BLACKLIST_KEY + tokenId);
            if (Boolean.TRUE.equals(blacklisted)) {
                return true;
            }
            UserDTO user = jwtTokenService.parseUser(token);
            UserHolder.saveUser(user);
        } catch (RuntimeException ex) {
            log.debug("Ignore invalid JWT token: {}", ex.getMessage());
        }
        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
        UserHolder.removeUser();
    }
}
