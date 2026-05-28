package com.hmdp.ai.conversation;

import cn.hutool.json.JSONUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.hmdp.ai.config.AiConfig;
import com.hmdp.entity.AiConversation;
import com.hmdp.entity.AiMessage;
import com.hmdp.mapper.AiConversationMapper;
import com.hmdp.mapper.AiMessageMapper;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@Service
public class ConversationService {

    private static final String CONV_KEY_PREFIX = "cs:conv:";
    private static final int USER_CONVERSATION_LIMIT = 50;
    private static final int CONVERSATION_STATUS_NORMAL = 1;
    private static final int CONVERSATION_STATUS_DELETED = 0;
    private static final int TITLE_MAX_LENGTH = 100;
    private static final long MIN_CONV_TTL_SECONDS = 60;
    private static final ZoneId SYSTEM_ZONE = ZoneId.systemDefault();

    private final StringRedisTemplate stringRedisTemplate;
    private final AiConfig aiConfig;
    private final AiConversationMapper aiConversationMapper;
    private final AiMessageMapper aiMessageMapper;

    public ConversationService(
            StringRedisTemplate stringRedisTemplate,
            AiConfig aiConfig,
            AiConversationMapper aiConversationMapper,
            AiMessageMapper aiMessageMapper) {
        this.stringRedisTemplate = stringRedisTemplate;
        this.aiConfig = aiConfig;
        this.aiConversationMapper = aiConversationMapper;
        this.aiMessageMapper = aiMessageMapper;
    }

    public Conversation createConversation(Long userId) {
        String id = "conv_" + UUID.randomUUID().toString().replace("-", "");
        Conversation conv = Conversation.create(id, userId);
        if (userId != null) {
            LocalDateTime now = LocalDateTime.now();
            aiConversationMapper.insert(new AiConversation()
                    .setId(id)
                    .setUserId(userId)
                    .setStatus(CONVERSATION_STATUS_NORMAL)
                    .setMessageCount(0)
                    .setCreateTime(now)
                    .setUpdateTime(now));
        }
        cacheConversation(conv);
        return conv;
    }

    public Conversation getConversationForUser(String convId, Long userId) {
        if (!StringUtils.hasText(convId)) {
            return null;
        }

        Conversation cached = getCachedConversation(convId);
        if (canAccess(cached, userId)) {
            return cached;
        }

        if (userId == null) {
            return null;
        }

        Conversation stored = loadConversationFromDatabase(convId, userId);
        if (stored != null) {
            cacheConversation(stored);
        }
        return stored;
    }

    public void saveConversation(Conversation conv) {
        if (conv == null || !StringUtils.hasText(conv.getId())) {
            throw new IllegalArgumentException("Conversation id must not be blank");
        }
        normalizeMessages(conv);
        conv.setLastActiveAt(System.currentTimeMillis());
        if (conv.getUserId() != null) {
            persistConversation(conv);
        }
        cacheConversation(conv);
    }

    public boolean deleteConversation(String convId, Long userId) {
        if (!StringUtils.hasText(convId)) {
            return false;
        }

        if (userId == null) {
            Conversation conv = getCachedConversation(convId);
            if (!canAccess(conv, null)) {
                return false;
            }
            stringRedisTemplate.delete(CONV_KEY_PREFIX + convId);
            return true;
        }

        int updated = aiConversationMapper.update(null, new UpdateWrapper<AiConversation>()
                .eq("id", convId)
                .eq("user_id", userId)
                .eq("status", CONVERSATION_STATUS_NORMAL)
                .set("status", CONVERSATION_STATUS_DELETED)
                .set("update_time", LocalDateTime.now()));
        if (updated <= 0) {
            return false;
        }
        stringRedisTemplate.delete(CONV_KEY_PREFIX + convId);
        return true;
    }

    public List<Conversation> getUserConversations(Long userId) {
        if (userId == null) {
            return new ArrayList<>();
        }
        List<AiConversation> rows = aiConversationMapper.selectList(new LambdaQueryWrapper<AiConversation>()
                .eq(AiConversation::getUserId, userId)
                .eq(AiConversation::getStatus, CONVERSATION_STATUS_NORMAL)
                .orderByDesc(AiConversation::getUpdateTime)
                .last("LIMIT " + USER_CONVERSATION_LIMIT));

        List<Conversation> conversations = new ArrayList<>();
        for (AiConversation row : rows) {
            conversations.add(toSummaryConversation(row));
        }
        return conversations;
    }

    private Conversation getCachedConversation(String convId) {
        String json = stringRedisTemplate.opsForValue().get(CONV_KEY_PREFIX + convId);
        if (json == null) {
            return null;
        }
        return JSONUtil.toBean(json, Conversation.class);
    }

    private Conversation loadConversationFromDatabase(String convId, Long userId) {
        AiConversation row = aiConversationMapper.selectOne(new LambdaQueryWrapper<AiConversation>()
                .eq(AiConversation::getId, convId)
                .eq(AiConversation::getUserId, userId)
                .eq(AiConversation::getStatus, CONVERSATION_STATUS_NORMAL)
                .last("LIMIT 1"));
        if (row == null) {
            return null;
        }

        List<AiMessage> messageRows = aiMessageMapper.selectList(new LambdaQueryWrapper<AiMessage>()
                .eq(AiMessage::getConversationId, convId)
                .eq(AiMessage::getUserId, userId)
                .orderByAsc(AiMessage::getCreateTime)
                .orderByAsc(AiMessage::getId));

        List<Conversation.Message> messages = new ArrayList<>();
        for (AiMessage messageRow : messageRows) {
            messages.add(Conversation.Message.builder()
                    .role(messageRow.getRole())
                    .content(messageRow.getContent())
                    .toolName(messageRow.getToolName())
                    .timestamp(toEpochMillis(messageRow.getCreateTime()))
                    .build());
        }

        String title = StringUtils.hasText(row.getTitle()) ? row.getTitle() : resolveTitle(messages);
        return Conversation.builder()
                .id(row.getId())
                .userId(row.getUserId())
                .title(title)
                .summary(row.getSummary())
                .messages(messages)
                .messageCount(messages.size())
                .createdAt(toEpochMillis(row.getCreateTime()))
                .lastActiveAt(toEpochMillis(preferredActiveTime(row)))
                .build();
    }

    private void persistConversation(Conversation conv) {
        Long userId = conv.getUserId();
        List<Conversation.Message> messages = conv.getMessages();
        LocalDateTime now = LocalDateTime.now();

        AiConversation existing = aiConversationMapper.selectById(conv.getId());
        if (existing != null && !Objects.equals(existing.getUserId(), userId)) {
            throw new IllegalStateException("Conversation owner mismatch");
        }

        int existingMessageCount = 0;
        if (existing != null) {
            Long count = aiMessageMapper.selectCount(new LambdaQueryWrapper<AiMessage>()
                    .eq(AiMessage::getConversationId, conv.getId())
                    .eq(AiMessage::getUserId, userId));
            existingMessageCount = count == null ? 0 : count.intValue();
        }

        for (int i = existingMessageCount; i < messages.size(); i++) {
            Conversation.Message message = messages.get(i);
            if (message == null || !StringUtils.hasText(message.getRole()) || message.getContent() == null) {
                continue;
            }
            aiMessageMapper.insert(new AiMessage()
                    .setConversationId(conv.getId())
                    .setUserId(userId)
                    .setRole(message.getRole())
                    .setContent(message.getContent())
                    .setToolName(message.getToolName())
                    .setCreateTime(toLocalDateTime(message.getTimestamp())));
        }

        String title = resolveTitle(messages);
        LocalDateTime lastMessageAt = resolveLastMessageAt(messages);
        conv.setTitle(title);
        conv.setMessageCount(messages.size());

        if (existing == null) {
            aiConversationMapper.insert(new AiConversation()
                    .setId(conv.getId())
                    .setUserId(userId)
                    .setTitle(title)
                    .setSummary(conv.getSummary())
                    .setStatus(CONVERSATION_STATUS_NORMAL)
                    .setMessageCount(messages.size())
                    .setLastMessageAt(lastMessageAt)
                    .setCreateTime(now)
                    .setUpdateTime(now));
            return;
        }

        aiConversationMapper.updateById(new AiConversation()
                .setId(conv.getId())
                .setTitle(title)
                .setSummary(conv.getSummary())
                .setStatus(CONVERSATION_STATUS_NORMAL)
                .setMessageCount(messages.size())
                .setLastMessageAt(lastMessageAt)
                .setUpdateTime(now));
    }

    private Conversation toSummaryConversation(AiConversation row) {
        return Conversation.builder()
                .id(row.getId())
                .userId(row.getUserId())
                .title(row.getTitle())
                .summary(row.getSummary())
                .messages(new ArrayList<>())
                .messageCount(row.getMessageCount() == null ? 0 : row.getMessageCount())
                .createdAt(toEpochMillis(row.getCreateTime()))
                .lastActiveAt(toEpochMillis(preferredActiveTime(row)))
                .build();
    }

    private void cacheConversation(Conversation conv) {
        normalizeMessages(conv);
        long ttlSeconds = ttlSeconds();
        stringRedisTemplate.opsForValue().set(
                CONV_KEY_PREFIX + conv.getId(),
                JSONUtil.toJsonStr(conv),
                ttlSeconds,
                TimeUnit.SECONDS);
    }

    private void normalizeMessages(Conversation conv) {
        if (conv.getMessages() == null) {
            conv.setMessages(new ArrayList<>());
        }
        conv.setMessageCount(conv.getMessages().size());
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

    private String resolveTitle(List<Conversation.Message> messages) {
        for (Conversation.Message message : messages) {
            if (message == null || !"user".equals(message.getRole()) || !StringUtils.hasText(message.getContent())) {
                continue;
            }
            String title = message.getContent().trim().replaceAll("\\s+", " ");
            return title.length() <= TITLE_MAX_LENGTH ? title : title.substring(0, TITLE_MAX_LENGTH);
        }
        return null;
    }

    private LocalDateTime resolveLastMessageAt(List<Conversation.Message> messages) {
        if (messages.isEmpty()) {
            return null;
        }
        Conversation.Message lastMessage = messages.get(messages.size() - 1);
        return toLocalDateTime(lastMessage.getTimestamp());
    }

    private LocalDateTime preferredActiveTime(AiConversation row) {
        if (row.getLastMessageAt() != null) {
            return row.getLastMessageAt();
        }
        if (row.getUpdateTime() != null) {
            return row.getUpdateTime();
        }
        return row.getCreateTime();
    }

    private LocalDateTime toLocalDateTime(long timestamp) {
        if (timestamp <= 0) {
            return LocalDateTime.now();
        }
        return LocalDateTime.ofInstant(Instant.ofEpochMilli(timestamp), SYSTEM_ZONE);
    }

    private long toEpochMillis(LocalDateTime time) {
        if (time == null) {
            return System.currentTimeMillis();
        }
        return time.atZone(SYSTEM_ZONE).toInstant().toEpochMilli();
    }

    private long ttlSeconds() {
        return Math.max(MIN_CONV_TTL_SECONDS, aiConfig.getConversationTtl());
    }
}
