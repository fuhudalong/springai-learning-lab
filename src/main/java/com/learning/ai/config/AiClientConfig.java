package com.learning.ai.config;

import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.ai.chat.memory.repository.jdbc.JdbcChatMemoryRepository;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Spring AI 核心组件装配类。
 *
 * 记忆存储使用 PostgreSQL（JdbcChatMemoryRepository，建表由 sql/02_memory_and_sessions.sql 维护）。
 * 说明：原本这里装配的全局 ChatClient（含 SimpleLoggerAdvisor + MessageChatMemoryAdvisor）
 * 在 GeoAgentEngine 接管显式循环并改走 ModelRouter 后已成死 Bean，故直接移除避免双轨混淆。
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
}
