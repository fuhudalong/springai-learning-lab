package com.learning.ai.config;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.client.advisor.SimpleLoggerAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.InMemoryChatMemoryRepository;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Spring AI 核心组件统一装配类。
 *
 * 为什么要单独抽 config 层？
 * 1. ChatClient 就像 MyBatis 的 SqlSessionTemplate 或 RestClient，属于全局可复用的客户端；
 * 2. 将默认系统提示词（System Prompt）、日志拦截器、记忆管理集中在这里，业务层无需重复拼接。
 * 3. 后续把内存记忆换成 Redis / JDBC，或新增 RAG Advisor，只需要改这一个地方。
 */
@Configuration
public class AiClientConfig {

    /**
     * 对话记忆存储：学习阶段先用内存实现，后续可平滑替换为 JdbcChatMemoryRepository / Redis 实现。
     * MessageWindowChatMemory 会只保留最近 N 条消息，防止 Token 无限膨胀。
     */
    @Bean
    public ChatMemory chatMemory() {
        return MessageWindowChatMemory.builder()
                .chatMemoryRepository(new InMemoryChatMemoryRepository())
                .maxMessages(10)
                .build();
    }

    /**
     * 构建全局默认 ChatClient。
     * Spring AI 会自动注入 ChatClient.Builder（底层绑定 application.yml 里配置的模型）。
     */
    @Bean
    public ChatClient chatClient(ChatClient.Builder builder, ChatMemory chatMemory) {
        return builder
                .defaultSystem("你是一位耐心、严谨的 Java 与 Spring AI 学习导师，回答尽量结构清晰、通俗易懂。")
                .defaultAdvisors(
                        // 记录请求/响应日志，学习时观察 Advisor 拦截链与实际发出的 Prompt 非常有用
                        new SimpleLoggerAdvisor(),
                        // 自动按 conversationId 读写历史对话上下文
                        MessageChatMemoryAdvisor.builder(chatMemory).build()
                )
                .build();
    }
}
