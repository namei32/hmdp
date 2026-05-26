package com.hmdp.auth;

import com.hmdp.dto.UserDTO;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class JwtTokenServiceTest {

    @Test
    void createAccessTokenShouldBeParsedBackToUser() {
        JwtProperties properties = new JwtProperties();
        properties.setSecret("hmdp-test-jwt-secret-change-me-please-at-least-32-bytes");
        properties.setIssuer("hmdp");
        properties.setAccessTokenTtl(Duration.ofMinutes(30));

        JwtTokenService tokenService = new JwtTokenService(properties);

        UserDTO user = new UserDTO();
        user.setId(1L);
        user.setNickName("test-user");
        user.setIcon("test-icon");

        String token = tokenService.createAccessToken(user);
        UserDTO parsedUser = tokenService.parseUser(token);

        assertThat(parsedUser.getId()).isEqualTo(user.getId());
        assertThat(parsedUser.getNickName()).isEqualTo(user.getNickName());
        assertThat(parsedUser.getIcon()).isEqualTo(user.getIcon());
        assertThat(tokenService.parseTokenId(token)).isNotBlank();
        assertThat(tokenService.getRemainingSeconds(token)).isPositive();
    }
}
