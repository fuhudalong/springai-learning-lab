package com.learning.ai.host.llm;

import java.time.OffsetDateTime;

/**
 * 对外返回给前端的模型端点视图 DTO。
 * 安全铁律：绝不返回明文 API Key，只返回 apiKeyConfigured 与脱敏尾号 apiKeyMasked。
 */
public record ModelEndpointView(
        String id,
        String role,
        String provider,
        String displayName,
        String baseUrl,
        String completionsPath,
        String modelName,
        String apiKeyEnv,
        boolean apiKeyConfigured,
        String apiKeyMasked,
        boolean supportsThinking,
        boolean supportsVision,
        boolean enabled,
        boolean isDefault,
        int priority,
        OffsetDateTime updatedAt
) {
}
