package com.learning.ai.core.protocol;

/**
 * 模型提供方 SPI 接口（对标 ba/core/protocols/llm.py）。
 *
 * 依赖倒置原则：
 * - core 只依赖本接口，完全不知道 ModelRouter / PostgreSQL / 加密细节；
 * - 由 host.llm.ModelRouter 实现并经由 host.config.AiClientConfig 注入。
 */
public interface ModelProvider {

    ResolvedModel resolve(ModelRole role);
}
