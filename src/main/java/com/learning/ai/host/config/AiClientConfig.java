package com.learning.ai.host.config;

import com.learning.ai.core.agent.GeoAgentEngine;
import com.learning.ai.core.protocol.HistoryStore;
import com.learning.ai.core.protocol.ModelProvider;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.ai.chat.memory.repository.jdbc.JdbcChatMemoryRepository;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Host 层核心装配类（负责把 host 的具体实现注入到纯净无注解的 core/ 引擎中）。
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
     * 显式装配纯 Java 的 GeoAgentEngine，让 core/ 包完全不需要 @Component 扫描。
     */
    @Bean
    public GeoAgentEngine geoAgentEngine(
            ModelProvider modelProvider,
            ChatMemory chatMemory,
            HistoryStore historyStore
    ) {
        return new GeoAgentEngine(modelProvider, chatMemory, historyStore);
    }
}
