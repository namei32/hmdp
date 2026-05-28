package com.hmdp.ai.conversation;

import cn.hutool.json.JSONUtil;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.hmdp.ai.config.AiConfig;
import com.hmdp.entity.AiConversation;
import com.hmdp.entity.AiMessage;
import com.hmdp.mapper.AiConversationMapper;
import com.hmdp.mapper.AiMessageMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ConversationServiceTest {

    private ConversationService conversationService;

    @Mock
    private StringRedisTemplate stringRedisTemplate;
    @Mock
    private ValueOperations<String, String> valueOperations;
    @Mock
    private AiConversationMapper aiConversationMapper;
    @Mock
    private AiMessageMapper aiMessageMapper;

    @BeforeEach
    void setUp() {
        AiConfig aiConfig = new AiConfig();
        aiConfig.setConversationTtl(3600);

        lenient().when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        conversationService = new ConversationService(
                stringRedisTemplate,
                aiConfig,
                aiConversationMapper,
                aiMessageMapper);
    }

    @Test
    void createConversationShouldPersistLoggedUserAndCacheContext() {
        Conversation conversation = conversationService.createConversation(7L);

        assertThat(conversation.getId()).matches("conv_[a-f0-9]{32}");
        ArgumentCaptor<AiConversation> conversationCaptor = ArgumentCaptor.forClass(AiConversation.class);
        verify(aiConversationMapper).insert(conversationCaptor.capture());
        assertThat(conversationCaptor.getValue().getId()).isEqualTo(conversation.getId());
        assertThat(conversationCaptor.getValue().getUserId()).isEqualTo(7L);
        assertThat(conversationCaptor.getValue().getMessageCount()).isZero();
        verify(valueOperations).set(
                eq("cs:conv:" + conversation.getId()),
                anyString(),
                eq(3600L),
                eq(TimeUnit.SECONDS));
    }

    @Test
    void anonymousConversationShouldOnlyUseRedisCache() {
        Conversation conversation = conversationService.createConversation(null);

        assertThat(conversation.getUserId()).isNull();
        verify(aiConversationMapper, never()).insert(any(AiConversation.class));
        verify(valueOperations).set(
                eq("cs:conv:" + conversation.getId()),
                anyString(),
                eq(3600L),
                eq(TimeUnit.SECONDS));
    }

    @Test
    void getConversationForUserShouldRejectDifferentOwnerFromCache() {
        Conversation conversation = Conversation.create("conv_existing", 10L);
        when(valueOperations.get("cs:conv:conv_existing")).thenReturn(JSONUtil.toJsonStr(conversation));

        assertThat(conversationService.getConversationForUser("conv_existing", 11L)).isNull();
        assertThat(conversationService.getConversationForUser("conv_existing", 10L)).isNotNull();
    }

    @Test
    void getConversationForUserShouldLoadFromDatabaseWhenCacheMisses() {
        LocalDateTime now = LocalDateTime.now();
        when(valueOperations.get("cs:conv:conv_db")).thenReturn(null);
        when(aiConversationMapper.selectOne(any(Wrapper.class))).thenReturn(new AiConversation()
                .setId("conv_db")
                .setUserId(8L)
                .setTitle("数据库会话")
                .setStatus(1)
                .setMessageCount(1)
                .setCreateTime(now)
                .setUpdateTime(now)
                .setLastMessageAt(now));
        when(aiMessageMapper.selectList(any(Wrapper.class))).thenReturn(List.of(new AiMessage()
                .setId(1L)
                .setConversationId("conv_db")
                .setUserId(8L)
                .setRole("user")
                .setContent("你好")
                .setCreateTime(now)));

        Conversation conversation = conversationService.getConversationForUser("conv_db", 8L);

        assertThat(conversation).isNotNull();
        assertThat(conversation.getTitle()).isEqualTo("数据库会话");
        assertThat(conversation.getMessages()).hasSize(1);
        verify(valueOperations).set(
                eq("cs:conv:conv_db"),
                anyString(),
                eq(3600L),
                eq(TimeUnit.SECONDS));
    }

    @Test
    void saveConversationShouldOnlyInsertMissingMessagesAndUpdateSummary() {
        Conversation conversation = Conversation.create("conv_existing", 7L);
        conversation.addMessage(Conversation.Message.builder()
                .role("user")
                .content("请推荐商户")
                .timestamp(System.currentTimeMillis())
                .build());
        conversation.addMessage(Conversation.Message.builder()
                .role("assistant")
                .content("可以看看附近高分店铺。")
                .timestamp(System.currentTimeMillis())
                .build());

        when(aiConversationMapper.selectById("conv_existing")).thenReturn(new AiConversation()
                .setId("conv_existing")
                .setUserId(7L)
                .setStatus(1));
        when(aiMessageMapper.selectCount(any(Wrapper.class))).thenReturn(1L);

        conversationService.saveConversation(conversation);

        ArgumentCaptor<AiMessage> messageCaptor = ArgumentCaptor.forClass(AiMessage.class);
        verify(aiMessageMapper).insert(messageCaptor.capture());
        assertThat(messageCaptor.getValue().getRole()).isEqualTo("assistant");
        verify(aiConversationMapper).updateById(any(AiConversation.class));
        assertThat(conversation.getTitle()).isEqualTo("请推荐商户");
        assertThat(conversation.getMessageCount()).isEqualTo(2);
    }

    @Test
    void deleteConversationShouldSkipRedisDeleteWhenUserDoesNotOwnIt() {
        when(aiConversationMapper.update(isNull(), any(Wrapper.class))).thenReturn(0);

        boolean deleted = conversationService.deleteConversation("conv_existing", 11L);

        assertThat(deleted).isFalse();
        verify(stringRedisTemplate, never()).delete(anyString());
    }
}
