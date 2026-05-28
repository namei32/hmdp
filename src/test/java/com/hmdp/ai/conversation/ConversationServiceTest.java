package com.hmdp.ai.conversation;

import cn.hutool.json.JSONUtil;
import com.hmdp.ai.config.AiConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.ZSetOperations;

import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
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
    private ZSetOperations<String, String> zSetOperations;

    @BeforeEach
    void setUp() {
        AiConfig aiConfig = new AiConfig();
        aiConfig.setConversationTtl(3600);

        lenient().when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        lenient().when(stringRedisTemplate.opsForZSet()).thenReturn(zSetOperations);
        conversationService = new ConversationService(stringRedisTemplate, aiConfig);
    }

    @Test
    void createConversationShouldUseLongIdAndConfiguredTtl() {
        when(zSetOperations.zCard("cs:conv:list:7")).thenReturn(1L);

        Conversation conversation = conversationService.createConversation(7L);

        assertThat(conversation.getId()).matches("conv_[a-f0-9]{32}");
        verify(valueOperations).set(
                eq("cs:conv:" + conversation.getId()),
                anyString(),
                eq(3600L),
                eq(TimeUnit.SECONDS));
        verify(zSetOperations).add(eq("cs:conv:list:7"), eq(conversation.getId()), anyDouble());
        verify(stringRedisTemplate).expire(eq("cs:conv:list:7"), eq(3600L), eq(TimeUnit.SECONDS));
    }

    @Test
    void getConversationForUserShouldRejectDifferentOwner() {
        Conversation conversation = Conversation.create("conv_existing", 10L);
        when(valueOperations.get("cs:conv:conv_existing")).thenReturn(JSONUtil.toJsonStr(conversation));

        assertThat(conversationService.getConversationForUser("conv_existing", 11L)).isNull();
        assertThat(conversationService.getConversationForUser("conv_existing", 10L)).isNotNull();
    }

    @Test
    void anonymousConversationShouldOnlyBeAccessibleWithoutUser() {
        Conversation conversation = Conversation.create("conv_anonymous", null);
        when(valueOperations.get("cs:conv:conv_anonymous")).thenReturn(JSONUtil.toJsonStr(conversation));

        assertThat(conversationService.getConversationForUser("conv_anonymous", null)).isNotNull();
        assertThat(conversationService.getConversationForUser("conv_anonymous", 10L)).isNull();
    }

    @Test
    void deleteConversationShouldSkipRedisDeleteWhenUserDoesNotOwnIt() {
        Conversation conversation = Conversation.create("conv_existing", 10L);
        when(valueOperations.get("cs:conv:conv_existing")).thenReturn(JSONUtil.toJsonStr(conversation));

        boolean deleted = conversationService.deleteConversation("conv_existing", 11L);

        assertThat(deleted).isFalse();
        verify(stringRedisTemplate, never()).delete(anyString());
        verify(zSetOperations, never()).remove(anyString(), any());
    }
}
