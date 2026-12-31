package com.harness.runtime.config;

import com.harness.core.agent.AgentLoop;
import com.harness.core.context.CompactionPlanner;
import com.harness.core.context.ContextProjector;
import com.harness.core.spi.HistoryStore;
import com.harness.core.spi.ModelProvider;
import com.harness.runtime.context.ContextCompactor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Runtime 层核心装配类（负责把 runtime/llm 的 SPI 实现注入到纯净无注解的 core/ 引擎中）。
 */
@Configuration
public class HarnessCoreConfig {

    @Bean
    public ContextProjector contextProjector(CompactionProperties compactionProperties) {
        return new ContextProjector(
                compactionProperties.getMaxHistoryTokens(),
                ContextProjector.DEFAULT_MAX_HISTORY_TURNS,
                ContextProjector.DEFAULT_MAX_TOOL_OUTPUT_CHARS
        );
    }

    @Bean
    public CompactionPlanner compactionPlanner(CompactionProperties compactionProperties) {
        return new CompactionPlanner(compactionProperties.getMaxHistoryTokens());
    }

    /**
     * 显式装配上下文压缩执行器（自动复用 FAST 模型将早期长对话归纳为事件溯源 COMPACTION 锚点）。
     */
    @Bean
    public ContextCompactor contextCompactor(
            ModelProvider modelProvider,
            HistoryStore historyStore,
            CompactionPlanner compactionPlanner
    ) {
        return new ContextCompactor(modelProvider, historyStore, compactionPlanner);
    }

    /**
     * 显式装配纯通用的 AgentLoop，供 runtime 下的主智能体与各类子智能体平级复用。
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
