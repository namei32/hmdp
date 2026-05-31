package com.hmdp.ai.service;

import com.hmdp.ai.config.AiConfig;
import com.hmdp.ai.conversation.Conversation;
import com.hmdp.ai.conversation.ConversationService;
import com.hmdp.ai.tool.ToolUtils;
import com.hmdp.dto.UserDTO;
import com.hmdp.monitoring.HmdpMetrics;
import com.hmdp.utils.UserHolder;
import io.micrometer.core.instrument.Timer;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

@Slf4j
@Service
@ConditionalOnProperty(prefix = "hmdp.ai", name = "enabled", havingValue = "true")
public class AiCustomerService {

    private static final String SYSTEM_PROMPT = """
            你是黑马点评平台的智能客服助手“小点”。你可以帮助用户：
            - 查询商户信息，包括按名称、类型、位置搜索
            - 查看优惠券和秒杀活动
            - 查询订单状态，订单信息需要用户已登录
            - 浏览探店笔记和热门内容
            - 解答平台使用问题

            回答要求：
            1. 简洁准确，使用中文回答。
            2. 可以调用工具查询平台真实数据，但不要向用户暴露工具名、函数名、参数或内部调用过程。
            3. 查询到商户后，列出商户名称、评分、均价、地址等关键信息，并保留商户 ID，便于用户追问。
            4. 涉及订单等敏感信息时，如果用户未登录，请引导用户先登录。
            5. 涉及价格、时间、库存等信息务必基于工具结果，不要编造。
            6. 如果问题超出能力范围，请诚实说明并建议联系人工客服。
            """;

    private static final String EMPTY_AI_RESPONSE = "抱歉，我暂时没有得到有效回复，请稍后再试。";
    private static final AtomicInteger AI_STREAM_THREAD_ID = new AtomicInteger();
    private static final ExecutorService AI_STREAM_EXECUTOR = new ThreadPoolExecutor(
            4,
            16,
            60L,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(200),
            runnable -> {
                Thread thread = new Thread(runnable, "ai-stream-" + AI_STREAM_THREAD_ID.incrementAndGet());
                thread.setDaemon(true);
                return thread;
            },
            new ThreadPoolExecutor.CallerRunsPolicy());

    private final ChatClient chatClient;
    private final AiConfig aiConfig;
    private final ConversationService conversationService;
    private final HmdpMetrics hmdpMetrics;

    public AiCustomerService(
            ChatClient.Builder chatClientBuilder,
            HmdpCustomerTools hmdpCustomerTools,
            AiConfig aiConfig,
            ConversationService conversationService,
            HmdpMetrics hmdpMetrics) {
        this.chatClient = chatClientBuilder
                .defaultTools(hmdpCustomerTools)
                .build();
        this.aiConfig = aiConfig;
        this.conversationService = conversationService;
        this.hmdpMetrics = hmdpMetrics;
    }

    /**
     * Streams model chunks through SSE and saves the full assistant response when the stream completes.
     */
    public void handleChat(String conversationId, String userMessage, SseEmitter emitter) {
        UserDTO currentUser = UserHolder.getUser();
        AtomicBoolean clientConnected = new AtomicBoolean(true);
        emitter.onCompletion(() -> clientConnected.set(false));
        emitter.onTimeout(() -> clientConnected.set(false));
        emitter.onError(e -> clientConnected.set(false));

        CompletableFuture.runAsync(() -> {
            if (currentUser != null) {
                UserHolder.saveUser(currentUser);
            }
            Timer.Sample chatTimer = hmdpMetrics.startAiChat();
            Conversation conv = null;
            try {
                Long userId = currentUser != null ? currentUser.getId() : null;
                conv = getOrCreateConversation(conversationId, userId);

                conv.addMessage(Conversation.Message.builder()
                        .role("user")
                        .content(userMessage)
                        .timestamp(System.currentTimeMillis())
                        .build());
                conversationService.saveConversation(conv);
                if (clientConnected.get()) {
                    sendSseEvent(emitter, "meta", ToolUtils.mapOf("conversationId", conv.getId()));
                }

                String assistantContent = streamSpringAi(conv, emitter, clientConnected);
                if (StringUtils.hasText(assistantContent)) {
                    conv.addMessage(Conversation.Message.builder()
                            .role("assistant")
                            .content(assistantContent.trim())
                            .timestamp(System.currentTimeMillis())
                            .build());
                }

                conversationService.saveConversation(conv);
                if (clientConnected.get()) {
                    sendSseEvent(emitter, "done", "complete");
                    completeEmitter(emitter);
                }
                hmdpMetrics.recordAiChatSuccess(chatTimer);
            } catch (Exception e) {
                hmdpMetrics.recordAiChatError(chatTimer, e);
                if (isClientDisconnected(e)) {
                    log.debug("AI stream client disconnected: {}", e.getMessage());
                    return;
                }
                log.error("Spring AI chat handling error", e);
                if (clientConnected.get()) {
                    sendSseEvent(emitter, "error", ToolUtils.mapOf("message", normalizeErrorMessage(e)));
                    completeEmitter(emitter);
                }
            } finally {
                clientConnected.set(false);
                UserHolder.removeUser();
            }
        }, AI_STREAM_EXECUTOR);
    }

    private String streamSpringAi(Conversation conv, SseEmitter emitter, AtomicBoolean clientConnected) {
        String prompt = buildConversationPrompt(conv);
        StringBuilder assistantBuffer = new StringBuilder();

        chatClient.prompt()
                .system(SYSTEM_PROMPT)
                .user(prompt)
                .stream()
                .content()
                .doOnNext(chunk -> {
                    if (!clientConnected.get()) {
                        throw new ClientDisconnectedException();
                    }
                    if (chunk == null || chunk.isEmpty()) {
                        return;
                    }
                    assistantBuffer.append(chunk);
                    if (!sendSseEvent(emitter, "text", ToolUtils.mapOf("content", chunk))) {
                        clientConnected.set(false);
                        throw new ClientDisconnectedException();
                    }
                })
                .blockLast();

        String content = assistantBuffer.toString();
        if (!StringUtils.hasText(content)) {
            if (!sendSseEvent(emitter, "text", ToolUtils.mapOf("content", EMPTY_AI_RESPONSE))) {
                throw new ClientDisconnectedException();
            }
            return EMPTY_AI_RESPONSE;
        }
        return content;
    }

    private String buildConversationPrompt(Conversation conv) {
        List<Conversation.Message> recentMessages = recentMessages(conv);
        StringBuilder prompt = new StringBuilder();
        prompt.append("以下是本次会话的最近上下文，请基于上下文回答最后一个用户问题。\n\n");
        for (Conversation.Message message : recentMessages) {
            if (message == null || !StringUtils.hasText(message.getContent())) {
                continue;
            }
            if ("tool".equals(message.getRole())) {
                continue;
            }
            prompt.append("user".equals(message.getRole()) ? "用户：" : "客服：")
                    .append(message.getContent())
                    .append("\n");
        }
        prompt.append("\n请直接给出对用户自然、友好的回复。");
        return prompt.toString();
    }

    private List<Conversation.Message> recentMessages(Conversation conv) {
        List<Conversation.Message> messages = conv.getMessages();
        if (messages == null || messages.isEmpty()) {
            return new ArrayList<>();
        }
        int maxMessages = Math.max(1, aiConfig.getContextMaxMessages());
        int fromIndex = Math.max(0, messages.size() - maxMessages);
        return messages.subList(fromIndex, messages.size());
    }

    private String normalizeErrorMessage(Exception e) {
        String message = e.getMessage();
        if (message == null) {
            return "AI 服务暂时不可用，请稍后再试。";
        }
        String lowerMessage = message.toLowerCase();
        if (message.contains("401") || lowerMessage.contains("api key")) {
            return "AI 服务密钥未配置或无效，请检查 AI_API_KEY 或 HMDP_AI_API_KEY。";
        }
        if (lowerMessage.contains("timeout")) {
            return "AI 服务响应超时，请稍后再试。";
        }
        return "AI 服务暂时不可用：" + message;
    }

    private boolean sendSseEvent(SseEmitter emitter, String name, Object data) {
        try {
            SseEmitter.SseEventBuilder event = SseEmitter.event().name(name).data(data);
            emitter.send(event);
            return true;
        } catch (Exception e) {
            log.debug("SSE send failed (client may have disconnected): {}", e.getMessage());
            return false;
        }
    }

    private void completeEmitter(SseEmitter emitter) {
        try {
            emitter.complete();
        } catch (Exception e) {
            log.debug("SSE complete failed (client may have disconnected): {}", e.getMessage());
        }
    }

    private boolean isClientDisconnected(Throwable ex) {
        Throwable current = ex;
        while (current != null) {
            if (current instanceof ClientDisconnectedException || current instanceof CancellationException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private Conversation getOrCreateConversation(String convId, Long userId) {
        if (StringUtils.hasText(convId)) {
            Conversation existing = conversationService.getConversationForUser(convId, userId);
            if (existing != null) {
                return existing;
            }
            log.debug("Conversation {} is not found or not accessible; creating a new one", convId);
        }
        return conversationService.createConversation(userId);
    }

    @PreDestroy
    public void shutdown() {
        AI_STREAM_EXECUTOR.shutdown();
    }

    private static class ClientDisconnectedException extends CancellationException {
        ClientDisconnectedException() {
            super("SSE client disconnected");
        }
    }
}
