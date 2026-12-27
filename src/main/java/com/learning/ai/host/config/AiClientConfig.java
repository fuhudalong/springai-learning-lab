package com.learning.ai.host.config;

import com.learning.ai.core.agent.GeoAgentEngine;
import com.learning.ai.core.context.ContextProjector;
import com.learning.ai.core.protocol.HistoryStore;
import com.learning.ai.core.protocol.ModelProvider;
import com.learning.ai.host.tool.GeocodeTools;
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
     * 宿主层外部 I/O 工具（如 GeocodeTools 及未来的 PostGIS 工具）统一通过 externalTools 注入。
     */
    @Bean
    public GeoAgentEngine geoAgentEngine(
            ModelProvider modelProvider,
            HistoryStore historyStore,
            ContextProjector contextProjector,
            GeocodeTools geocodeTools
    ) {
        return new GeoAgentEngine(modelProvider, historyStore, contextProjector, List.of(geocodeTools));
    }
}
