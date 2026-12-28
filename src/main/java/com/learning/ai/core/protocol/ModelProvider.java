package com.learning.ai.core.protocol;

import java.util.Optional;

/**
 * 模型提供方 SPI 接口（对标 ba/core/protocols/llm.py）。
 *
 * 依赖倒置原则：
 * - core 只依赖本接口，完全不知道 ModelRouter / PostgreSQL / 加密细节；
 * - 由 host.llm.ModelRouter 实现并经由 host.config.AiClientConfig 注入。
 */
public interface ModelProvider {

    ResolvedModel resolve(ModelRole role);

    /**
     * 解析真正支持多模态视觉（supportsVision=true）的可用模型。
     * 不盲目回退到纯文本 SMART 模型，避免把图片发给纯文本模型导致 400 报错。
     */
    default Optional<ResolvedModel> resolveVision() {
        return Optional.empty();
    }
}
