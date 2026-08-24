package com.hmdp.service.impl;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.util.RandomUtil;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.auth.JwtTokenService;
import com.hmdp.dto.LoginFormDTO;
import com.hmdp.dto.RefreshTokenRequest;
import com.hmdp.dto.Result;
import com.hmdp.dto.TokenPairDTO;
import com.hmdp.dto.UserDTO;
import com.hmdp.entity.User;
import com.hmdp.mapper.UserMapper;
import com.hmdp.service.IUserService;
import com.hmdp.utils.RegexUtils;
import com.hmdp.utils.SystemConstants;
import com.hmdp.utils.UserHolder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static com.hmdp.utils.RedisConstants.JWT_BLACKLIST_KEY;
import static com.hmdp.utils.RedisConstants.JWT_REFRESH_TOKEN_KEY;
import static com.hmdp.utils.RedisConstants.LOGIN_CODE_KEY;
import static com.hmdp.utils.RedisConstants.LOGIN_CODE_TTL;

/**
 * <p>
 * 服务实现类
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
@Service
@Slf4j
public class UserServiceImpl extends ServiceImpl<UserMapper, User> implements IUserService {
    private final StringRedisTemplate stringRedisTemplate;
    private final JwtTokenService jwtTokenService;

    public UserServiceImpl(StringRedisTemplate stringRedisTemplate, JwtTokenService jwtTokenService) {
        this.stringRedisTemplate = stringRedisTemplate;
        this.jwtTokenService = jwtTokenService;
    }

    @Override
    public Result sendCode(String phone) {
        if (RegexUtils.isPhoneInvalid(phone)) {
            return Result.fail("手机号格式错误");
        }
        String code = RandomUtil.randomNumbers(6);
        stringRedisTemplate.opsForValue().set(LOGIN_CODE_KEY + phone, code, LOGIN_CODE_TTL, TimeUnit.MINUTES);
        log.info("发送短信验证码成功，验证码：{}", code);
        return Result.ok();
    }

    @Override
    public Result login(LoginFormDTO loginForm) {
        String code = loginForm.getCode();
        String phone = loginForm.getPhone();
        String cacheCode = stringRedisTemplate.opsForValue().get(LOGIN_CODE_KEY + phone);
        if (RegexUtils.isCodeInvalid(code)) {
            return Result.fail("验证码格式错误");
        }
        if (cacheCode == null || !cacheCode.equals(code)) {
            return Result.fail("验证码错误");
        }
        User user = query().eq("phone", phone).one();
        if (user == null) {
            user = createUserWithPhone(phone);
        }
        UserDTO userDTO = BeanUtil.copyProperties(user, UserDTO.class);
        stringRedisTemplate.delete(LOGIN_CODE_KEY + phone);
        return Result.ok(createTokenPair(userDTO));
    }

    @Override
    public Result refreshToken(RefreshTokenRequest request) {
        if (request == null || !StringUtils.hasText(request.getRefreshToken())) {
            return Result.fail("Invalid refresh token");
        }
        String refreshToken = request.getRefreshToken();
        String userId = stringRedisTemplate.opsForValue().get(JWT_REFRESH_TOKEN_KEY + refreshToken);
        if (!StringUtils.hasText(userId)) {
            return Result.fail("Invalid refresh token");
        }
        User user = getById(Long.valueOf(userId));
        if (user == null) {
            stringRedisTemplate.delete(JWT_REFRESH_TOKEN_KEY + refreshToken);
            return Result.fail("Invalid refresh token");
        }
        stringRedisTemplate.delete(JWT_REFRESH_TOKEN_KEY + refreshToken);
        UserDTO userDTO = BeanUtil.copyProperties(user, UserDTO.class);
        return Result.ok(createTokenPair(userDTO));
    }

    @Override
    public Result logout(String authorization, RefreshTokenRequest request) {
        if (request != null && StringUtils.hasText(request.getRefreshToken())) {
            stringRedisTemplate.delete(JWT_REFRESH_TOKEN_KEY + request.getRefreshToken());
        }
        blacklistAccessToken(authorization);
        UserHolder.removeUser();
        return Result.ok();
    }

    private TokenPairDTO createTokenPair(UserDTO userDTO) {
        String accessToken = jwtTokenService.createAccessToken(userDTO);
        String refreshToken = UUID.randomUUID().toString();
        stringRedisTemplate.opsForValue().set(
                JWT_REFRESH_TOKEN_KEY + refreshToken,
                String.valueOf(userDTO.getId()),
                jwtTokenService.getRefreshTokenTtlSeconds(),
                TimeUnit.SECONDS);
        return new TokenPairDTO(accessToken, refreshToken, "Bearer", jwtTokenService.getAccessTokenTtlSeconds());
    }

    private void blacklistAccessToken(String authorization) {
        String accessToken = jwtTokenService.resolveToken(authorization);
        if (!StringUtils.hasText(accessToken)) {
            return;
        }
        try {
            String tokenId = jwtTokenService.parseTokenId(accessToken);
            long remainingSeconds = jwtTokenService.getRemainingSeconds(accessToken);
            if (remainingSeconds > 0) {
                stringRedisTemplate.opsForValue().set(
                        JWT_BLACKLIST_KEY + tokenId,
                        "1",
                        remainingSeconds,
                        TimeUnit.SECONDS);
            }
        } catch (RuntimeException ex) {
            log.debug("Skip access token blacklist: {}", ex.getMessage());
        }
    }

    private User createUserWithPhone(String phone) {
        User user = new User();
        user.setPhone(phone);
        user.setNickName(SystemConstants.USER_NICK_NAME_PREFIX + RandomUtil.randomNumbers(10));
        save(user);
        return user;
    }
}
