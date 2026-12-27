package com.learning.ai.host.config;

import com.learning.ai.core.agent.GeoAgentEngine;
import com.learning.ai.core.context.ContextProjector;
import com.learning.ai.core.protocol.HistoryStore;
import com.learning.ai.core.protocol.ModelProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;

/**
 * Host 层核心装配类（负责把 host 的具体实现注入到纯净无注解的 core/ 引擎中）。
 *
 * 已下线旧的 ChatMemory（spring_ai_chat_memory），统一由 HistoryStore + ContextProjector
 * 从 agent_history 单一真相源投影上下文。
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
     * 显式装配纯 Java 的 GeoAgentEngine，让 core/ 包完全不需要 @Component 扫描。
     * 后续在 host/tool/ 新增外部 I/O 工具（如 geocode / PostGIS）时，直接在此传入 externalTools 即可。
     */
    @Bean
    public GeoAgentEngine geoAgentEngine(
            ModelProvider modelProvider,
            HistoryStore historyStore,
            ContextProjector contextProjector
    ) {
        return new GeoAgentEngine(modelProvider, historyStore, contextProjector, List.of());
    }
}
