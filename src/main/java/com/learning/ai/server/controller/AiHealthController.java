package com.learning.ai.server.controller;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 模型网关健康探针接口（GET /api/ai/health）。
 *
 * 设计动机（通用 AI 网关工程实践）：
 * 切换 deepseek / glm / ollama 多个模型环境时，不要靠“猜”当前到底连了哪家模型。
 * 提供一个只读探针接口，直接返回当前生效的 Profile、base-url、model 和 Key 是否已配置（绝不返回真实密钥），
 * 方便前端状态栏展示和排错。
 */
@RestController
@RequestMapping("/api/ai")
public class AiHealthController {

    private final Environment environment;

    @Value("${spring.ai.openai.base-url:unknown}")
    private String baseUrl;

    @Value("${spring.ai.openai.chat.options.model:unknown}")
    private String model;

    @Value("${spring.ai.openai.api-key:}")
    private String apiKey;

    public AiHealthController(Environment environment) {
        this.environment = environment;
    }

    @GetMapping("/health")
    public Map<String, Object> health() {
        String[] profiles = environment.getActiveProfiles();
        String activeProfile = profiles.length > 0 ? String.join(",", profiles) : "default";
        boolean keyConfigured = apiKey != null
                && !apiKey.isBlank()
                && !apiKey.contains("your-")
                && !apiKey.contains("sk-your-");

        return Map.of(
                "status", "UP",
                "profile", activeProfile,
                "baseUrl", baseUrl,
                "model", model,
                "apiKeyConfigured", keyConfigured
        );
    }
}
