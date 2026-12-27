package com.learning.ai.server.controller;

import com.learning.ai.core.protocol.ModelRole;
import com.learning.ai.host.llm.ModelEndpointView;
import com.learning.ai.host.llm.ModelRouter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 模型网关健康探针接口（GET /api/ai/health）。
 *
 * 优先查询 ModelRouter 当前实际生效的 SMART 端点（与前端模型配置页热切换同步），
 * 若数据库暂无可用端点再回退展示 Spring Profile 静态配置（绝不返回真实密钥）。
 */
@RestController
@RequestMapping("/api/ai")
public class AiHealthController {

    private final Environment environment;
    private final ModelRouter modelRouter;

    @Value("${spring.ai.openai.base-url:unknown}")
    private String fallbackBaseUrl;

    @Value("${spring.ai.openai.chat.options.model:unknown}")
    private String fallbackModel;

    @Value("${spring.ai.openai.api-key:}")
    private String fallbackApiKey;

    public AiHealthController(Environment environment, ModelRouter modelRouter) {
        this.environment = environment;
        this.modelRouter = modelRouter;
    }

    @GetMapping("/health")
    public Map<String, Object> health() {
        String[] profiles = environment.getActiveProfiles();
        String activeProfile = profiles.length > 0 ? String.join(",", profiles) : "default";

        Optional<ModelEndpointView> active = modelRouter.resolveActiveView(ModelRole.SMART);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "UP");
        result.put("profile", activeProfile);

        if (active.isPresent()) {
            ModelEndpointView ep = active.get();
            result.put("endpointId", ep.id());
            result.put("provider", ep.provider());
            result.put("baseUrl", ep.baseUrl());
            result.put("model", ep.modelName());
            result.put("apiKeyConfigured", ep.apiKeyConfigured());
        } else {
            boolean keyConfigured = fallbackApiKey != null
                    && !fallbackApiKey.isBlank()
                    && !fallbackApiKey.contains("your-")
                    && !fallbackApiKey.contains("sk-your-");
            result.put("endpointId", "fallback-profile");
            result.put("provider", "spring-profile");
            result.put("baseUrl", fallbackBaseUrl);
            result.put("model", fallbackModel);
            result.put("apiKeyConfigured", keyConfigured);
        }
        return result;
    }
}
