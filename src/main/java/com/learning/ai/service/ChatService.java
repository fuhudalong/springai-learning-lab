package com.learning.ai.service;

import com.learning.ai.model.StudyPlan;
import com.learning.ai.tool.DemoTools;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

/**
 * AI 业务编排层。
 *
 * 为什么不直接在 Controller 里调 ChatClient？
 * Controller 只负责 HTTP 协议解析与响应；
 * Prompt 模板管理、Advisor 参数传递、Tool 挂载、重试降级等 AI 编排逻辑都应沉淀在 Service 层。
 */
@Service
public class ChatService {

    private final ChatClient chatClient;
    private final DemoTools demoTools;

    public ChatService(ChatClient chatClient, DemoTools demoTools) {
        this.chatClient = chatClient;
        this.demoTools = demoTools;
    }

    /**
     * 1. 基础多轮对话（同步返回）
     */
    public String chat(String sessionId, String userMessage) {
        return chatClient.prompt()
                .user(userMessage)
                .advisors(spec -> spec.param(ChatMemory.CONVERSATION_ID, sessionId))
                .call()
                .content();
    }

    /**
     * 2. 流式对话（SSE 打字机效果）
     */
    public Flux<String> streamChat(String sessionId, String userMessage) {
        return chatClient.prompt()
                .user(userMessage)
                .advisors(spec -> spec.param(ChatMemory.CONVERSATION_ID, sessionId))
                .stream()
                .content();
    }

    /**
     * 3. 结构化输出（让大模型直接返回强类型 Java 对象）
     */
    public StudyPlan generateStudyPlan(String topic, String level) {
        return chatClient.prompt()
                .user(u -> u.text("请为学习主题「{topic}」、当前水平「{level}」制定一份 2 到 3 周的 Java + Spring AI 实战学习计划。")
                        .param("topic", topic)
                        .param("level", level))
                .call()
                .entity(StudyPlan.class);
    }

    /**
     * 4. Tool Calling（让大模型按需决定是否调用本地 Java 方法）
     */
    public String chatWithTools(String sessionId, String userMessage) {
        return chatClient.prompt()
                .user(userMessage)
                .advisors(spec -> spec.param(ChatMemory.CONVERSATION_ID, sessionId))
                .tools(demoTools)
                .call()
                .content();
    }
}
