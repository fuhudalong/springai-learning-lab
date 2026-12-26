package com.learning.ai.config;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.client.advisor.SimpleLoggerAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.ai.chat.memory.repository.jdbc.JdbcChatMemoryRepository;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Spring AI 核心组件统一装配类。
 *
 * 记忆存储已从内存 Map 切换为 PostgreSQL（JdbcChatMemoryRepository，由 Starter 自动装配）：
 * - 服务重启后对话记忆不丢失；
 * - 建表由 sql/02_memory_and_sessions.sql 统一维护（initialize-schema: never）；
 * - MessageWindowChatMemory 只保留最近 N 条消息，防止 Token 无限膨胀。
 */
@Configuration
public class AiClientConfig {

    @Bean
    public ChatMemory chatMemory(JdbcChatMemoryRepository chatMemoryRepository) {
        return MessageWindowChatMemory.builder()
                .chatMemoryRepository(chatMemoryRepository)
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
                        // 自动按 conversationId 读写 PostgreSQL 历史对话上下文
                        MessageChatMemoryAdvisor.builder(chatMemory).build()
                )
                .build();
    }
}
