package com.hmdp.ai.conversation;

import cn.hutool.json.JSONUtil;
import com.hmdp.ai.config.AiConfig;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@Service
public class ConversationService {

    private static final String CONV_KEY_PREFIX = "cs:conv:";
    private static final String CONV_LIST_PREFIX = "cs:conv:list:";
    private static final int USER_CONVERSATION_LIMIT = 50;
    private static final long MIN_CONV_TTL_SECONDS = 60;

    private final StringRedisTemplate stringRedisTemplate;
    private final AiConfig aiConfig;

    public ConversationService(StringRedisTemplate stringRedisTemplate, AiConfig aiConfig) {
        this.stringRedisTemplate = stringRedisTemplate;
        this.aiConfig = aiConfig;
    }

    public Conversation createConversation(Long userId) {
        String id = "conv_" + UUID.randomUUID().toString().replace("-", "");
        Conversation conv = Conversation.create(id, userId);
        saveConversation(conv);
        return conv;
    }

    private Conversation getConversation(String convId) {
        if (!StringUtils.hasText(convId)) {
            return null;
        }
        String key = CONV_KEY_PREFIX + convId;
        String json = stringRedisTemplate.opsForValue().get(key);
        if (json == null) {
            return null;
        }
        return JSONUtil.toBean(json, Conversation.class);
    }

    public Conversation getConversationForUser(String convId, Long userId) {
        Conversation conv = getConversation(convId);
        if (!canAccess(conv, userId)) {
            return null;
        }
        return conv;
    }

    public void saveConversation(Conversation conv) {
        if (conv == null || !StringUtils.hasText(conv.getId())) {
            throw new IllegalArgumentException("Conversation id must not be blank");
        }
        long ttlSeconds = ttlSeconds();
        String key = CONV_KEY_PREFIX + conv.getId();
        conv.setLastActiveAt(System.currentTimeMillis());
        stringRedisTemplate.opsForValue().set(key, JSONUtil.toJsonStr(conv), ttlSeconds, TimeUnit.SECONDS);
        refreshUserConversationList(conv, ttlSeconds);
    }

    public boolean deleteConversation(String convId, Long userId) {
        Conversation conv = getConversation(convId);
        if (!canAccess(conv, userId)) {
            return false;
        }
        stringRedisTemplate.delete(CONV_KEY_PREFIX + convId);
        if (conv.getUserId() != null) {
            stringRedisTemplate.opsForZSet().remove(CONV_LIST_PREFIX + conv.getUserId(), convId);
        }
        return true;
    }

    public List<Conversation> getUserConversations(Long userId) {
        if (userId == null) {
            return new ArrayList<>();
        }
        String listKey = CONV_LIST_PREFIX + userId;
        Set<String> convIds = stringRedisTemplate.opsForZSet()
                .reverseRange(listKey, 0, USER_CONVERSATION_LIMIT - 1);
        if (convIds == null || convIds.isEmpty()) {
            return new ArrayList<>();
        }

        List<Conversation> convs = new ArrayList<>();
        for (String convId : convIds) {
            Conversation conv = getConversationForUser(convId, userId);
            if (conv != null) {
                convs.add(conv);
            } else {
                stringRedisTemplate.opsForZSet().remove(listKey, convId);
            }
        }
        convs.sort((a, b) -> Long.compare(b.getLastActiveAt(), a.getLastActiveAt()));
        return convs;
    }

    private void refreshUserConversationList(Conversation conv, long ttlSeconds) {
        Long userId = conv.getUserId();
        if (userId == null) {
            return;
        }
        String listKey = CONV_LIST_PREFIX + userId;
        stringRedisTemplate.opsForZSet().add(listKey, conv.getId(), conv.getLastActiveAt());
        Long size = stringRedisTemplate.opsForZSet().zCard(listKey);
        if (size != null && size > USER_CONVERSATION_LIMIT) {
            stringRedisTemplate.opsForZSet().removeRange(listKey, 0, size - USER_CONVERSATION_LIMIT - 1);
        }
        stringRedisTemplate.expire(listKey, ttlSeconds, TimeUnit.SECONDS);
    }

    private boolean canAccess(Conversation conv, Long userId) {
        if (conv == null) {
            return false;
        }
        Long ownerId = conv.getUserId();
        if (ownerId == null) {
            return userId == null;
        }
        return Objects.equals(ownerId, userId);
    }

    private long ttlSeconds() {
        return Math.max(MIN_CONV_TTL_SECONDS, aiConfig.getConversationTtl());
    }
}
