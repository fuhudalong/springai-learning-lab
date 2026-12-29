package com.harness.core.spi;

import com.harness.core.model.ContextBlock;

import java.util.Map;
import java.util.Optional;

/**
 * 通用动态上下文提供者 SPI（依赖倒置口）。
 *
 * <p>Harness 内核不感知任何具体业务领域状态（例如 GIS 场景、Git 仓库、数据库 Schema）；
 * 任何希望在每轮推理前自动告诉模型“当前外部世界状态”的模块（如知识库、未来 MCP Resource 适配器），
 * 只需实现本接口并注入宿主编排器即可。</p>
 */
@FunctionalInterface
public interface ContextProvider {

    Optional<ContextBlock> provide(Request request);

    record Request(
            String sessionId,
            String runId,
            String userInput,
            Map<String, Object> metadata
    ) {
        public Request(String sessionId, String runId, String userInput) {
            this(sessionId, runId, userInput, Map.of());
        }
    }
}
