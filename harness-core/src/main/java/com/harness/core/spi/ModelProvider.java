package com.harness.core.spi;

import com.harness.core.model.llm.ModelRole;
import com.harness.core.model.llm.ResolvedModel;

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
     * 按前端指定的端点 ID 与思考深度档位（low/medium/high）解析模型；
     * 若 endpointId 为空或不可用，则自动回退到 fallbackRole。
     */
    default ResolvedModel resolve(String endpointId, ModelRole fallbackRole, String thinkingLevel) {
        return resolve(fallbackRole);
    }

    /**
     * 解析真正支持多模态视觉（supportsVision=true）的可用模型。
     * 不盲目回退到纯文本 SMART 模型，避免把图片发给纯文本模型导致 400 报错。
     */
    default Optional<ResolvedModel> resolveVision() {
        return Optional.empty();
    }
}
