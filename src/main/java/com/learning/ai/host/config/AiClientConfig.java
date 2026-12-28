package com.learning.ai.host.config;

import com.learning.ai.core.agent.AgentLoop;
import com.learning.ai.core.context.ContextProjector;
import com.learning.ai.core.protocol.HistoryStore;
import com.learning.ai.core.protocol.ModelProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Host 层核心装配类（负责把 host 的 SPI 实现注入到纯净无注解的 core/ 引擎中）。
 */
@Configuration
public class AiClientConfig {

    @Bean
    public ContextProjector contextProjector() {
        return new ContextProjector(
                ContextProjector.DEFAULT_MAX_HISTORY_MESSAGES,
                ContextProjector.DEFAULT_MAX_TOOL_OUTPUT_CHARS
        );
    }

    /**
     * 显式装配纯通用的 AgentLoop，供 host/agent/ 下的主智能体与各类子智能体平级复用。
     */
    @Bean
    public AgentLoop agentLoop(
            ModelProvider modelProvider,
            HistoryStore historyStore,
            ContextProjector contextProjector
    ) {
        return new AgentLoop(modelProvider, historyStore, contextProjector);
    }
}
