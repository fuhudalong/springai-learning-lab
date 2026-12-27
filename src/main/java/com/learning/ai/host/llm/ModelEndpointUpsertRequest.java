package com.learning.ai.host.llm;

import jakarta.validation.constraints.NotBlank;

/**
 * 新增或更新模型端点的请求体。
 * apiKey 字段遵循“只写不读”：编辑时若留空，后端保留数据库里原有的加密密文不覆盖。
 */
public record ModelEndpointUpsertRequest(
        @NotBlank(message = "id 不能为空") String id,
        @NotBlank(message = "role 不能为空") String role,
        @NotBlank(message = "provider 不能为空") String provider,
        @NotBlank(message = "displayName 不能为空") String displayName,
        @NotBlank(message = "baseUrl 不能为空") String baseUrl,
        String completionsPath,
        @NotBlank(message = "modelName 不能为空") String modelName,
        String apiKeyEnv,
        String apiKey,
        Boolean supportsThinking,
        Boolean supportsVision,
        Boolean enabled,
        Boolean isDefault,
        Integer priority
) {
}
