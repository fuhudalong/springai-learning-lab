package com.learning.ai.llm;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 应用内模型路由与探测引擎（对标 ba/host/llm/config.py + probes.py + compat.py）。
 *
 * API Key 解析优先级：
 * 1. PostgreSQL model_endpoint.api_key_cipher（AES-256-GCM 加密存储，页面可直接录入）；
 * 2. api_key_env 指定的环境变量 / application-local.yml；
 * 3. 本地 Ollama 等无鉴权服务直接放行。
 */
@Component
public class ModelRouter {

    private static final Logger log = LoggerFactory.getLogger(ModelRouter.class);

    // 【P0 安全坑】api_key_env 若不做白名单限制，environment.getProperty(ep.apiKeyEnv()) 能读出任意 Spring 属性
    // （例如填 spring.datasource.password 再把 baseUrl 指到自己服务器，点一下测速就会把数据库密码发出去！）
    // 改法：只允许以 LLM_KEY_ 开头的自定义变量，或下面显式登记的供应商 Key 变量名。
    private static final Set<String> ALLOWED_KEY_ENV_NAMES = Set.of(
            "SILICONFLOW_API_KEY",
            "DEEPSEEK_API_KEY",
            "GLM_API_KEY",
            "OPENAI_API_KEY"
    );

    public record ResolvedModel(String endpointId, String modelName, ChatModel chatModel) {
    }

    private final ModelEndpointRepository repository;
    private final ApiKeyCrypto apiKeyCrypto;
    private final Environment environment;
    private final ChatModel fallbackChatModel;

    private final Map<String, ChatModel> modelCache = new ConcurrentHashMap<>();

    public ModelRouter(
            ModelEndpointRepository repository,
            ApiKeyCrypto apiKeyCrypto,
            Environment environment,
            ChatModel fallbackChatModel
    ) {
        this.repository = repository;
        this.apiKeyCrypto = apiKeyCrypto;
        this.environment = environment;
        this.fallbackChatModel = fallbackChatModel;
    }

    public List<ModelEndpointView> listAllViews() {
        return repository.findAll().stream().map(this::toView).toList();
    }

    public void upsert(ModelEndpointUpsertRequest req) {
        String role = ModelRole.fromString(req.role()).name();
        String completionsPath = (req.completionsPath() == null || req.completionsPath().isBlank())
                ? "/v1/chat/completions"
                : req.completionsPath().trim();
        String apiKeyEnv = (req.apiKeyEnv() == null || req.apiKeyEnv().isBlank())
                ? null
                : req.apiKeyEnv().trim();
        validateApiKeyEnv(apiKeyEnv);

        String normalizedBaseUrl = req.baseUrl().trim();
        boolean hasNewKey = req.apiKey() != null && !req.apiKey().isBlank();
        String apiKeyCipher = hasNewKey ? apiKeyCrypto.encrypt(req.apiKey()) : null;

        // 【P0 安全坑】若已有端点改了 baseUrl 却没填新 Key，必须清空原密文防止真 Key 被发往新地址
        boolean clearCipherOnBaseUrlChange = false;
        Optional<ModelEndpointRepository.Record> existing = repository.findById(req.id().trim());
        if (existing.isPresent() && !normalizedBaseUrl.equals(existing.get().baseUrl()) && !hasNewKey) {
            log.warn("[LLM] endpoint={} 的 baseUrl 已变更（{} -> {}），自动清空原加密密钥以防泄露",
                    req.id().trim(), existing.get().baseUrl(), normalizedBaseUrl);
            clearCipherOnBaseUrlChange = true;
        }

        ModelEndpointRepository.Record rec = new ModelEndpointRepository.Record(
                req.id().trim(),
                role,
                req.provider().trim().toLowerCase(),
                req.displayName().trim(),
                normalizedBaseUrl,
                completionsPath,
                req.modelName().trim(),
                apiKeyEnv,
                apiKeyCipher,
                Boolean.TRUE.equals(req.supportsThinking()),
                Boolean.TRUE.equals(req.supportsVision()),
                req.enabled() == null || req.enabled(),
                Boolean.TRUE.equals(req.isDefault()),
                req.priority() != null ? req.priority() : 100,
                null
        );
        // repository.upsert(rec); // 旧调用：不区分 baseUrl 是否变更
        repository.upsert(rec, clearCipherOnBaseUrlChange);
        modelCache.remove(rec.id());
    }

    public boolean setDefault(String id) {
        return repository.setDefault(id);
    }

    public boolean toggleEnabled(String id) {
        boolean updated = repository.toggleEnabled(id);
        if (updated) {
            modelCache.remove(id);
        }
        return updated;
    }

    /**
     * 安全删除端点（防把全部模型删光或删掉当前正在使用的默认模型）：
     * 1. 若不存在返回 not_found；
     * 2. 禁止删除 is_default = true 的端点（需先切换默认）；
     * 3. 禁止删除最后一个处于启用状态的 SMART 端点。
     */
    public String deleteEndpoint(String id) {
        Optional<ModelEndpointRepository.Record> opt = repository.findById(id);
        if (opt.isEmpty()) {
            return "NOT_FOUND";
        }
        ModelEndpointRepository.Record target = opt.get();
        if (target.isDefault()) {
            return "不能删除当前默认模型，请先将同角色的其他模型设为默认后再删除。";
        }
        if ("SMART".equals(target.role()) && target.enabled() && repository.countEnabledByRole(ModelRole.SMART) <= 1) {
            return "不能删除最后一个启用的 SMART 主模型。";
        }
        repository.deleteById(id);
        modelCache.remove(id);
        return "OK";
    }

    /**
     * 按角色解析模型：
     * - 优先返回该角色下已就绪的最高优先级端点；
     * - 若非 SMART 角色暂无可用端点，自动回退借用 SMART（只配 1 个模型也能跑通全局）；
     * - 最终兜底回退到 Spring Boot 默认装配的 ChatModel。
     */
    public ResolvedModel resolve(ModelRole role) {
        ResolvedModel direct = findReadyByRole(role);
        if (direct != null) {
            return direct;
        }
        if (role != ModelRole.SMART) {
            ResolvedModel smartFallback = findReadyByRole(ModelRole.SMART);
            if (smartFallback != null) {
                log.info("[LLM] role={} 暂无可用端点，回退借用 SMART ({})", role, smartFallback.endpointId());
                return smartFallback;
            }
        }
        log.warn("[LLM] role={} 无可用已配置端点，回退至默认 Spring ChatModel", role);
        return new ResolvedModel("spring-default", "default", fallbackChatModel);
    }

    private ResolvedModel findReadyByRole(ModelRole role) {
        List<ModelEndpointRepository.Record> candidates = repository.findEnabledByRole(role);
        for (ModelEndpointRepository.Record ep : candidates) {
            if (isKeyReady(ep)) {
                ChatModel model = modelCache.computeIfAbsent(ep.id(), k -> buildChatModel(ep));
                log.debug("[LLM] role={} -> endpoint={} ({})", role, ep.id(), ep.modelName());
                return new ResolvedModel(ep.id(), ep.modelName(), model);
            }
        }
        return null;
    }

    public ModelProbeResult probe(String id) {
        ModelEndpointRepository.Record ep = repository.findById(id).orElse(null);
        if (ep == null) {
            return new ModelProbeResult(id, "", false, 0, "端点不存在");
        }
        if (!isKeyReady(ep)) {
            return new ModelProbeResult(
                    ep.id(),
                    ep.modelName(),
                    false,
                    0,
                    "未配置 API Key（点击「编辑」即可直接加密存入数据库）"
            );
        }

        long startNs = System.nanoTime();
        try {
            ChatModel model = buildChatModel(ep);
            ChatResponse resp = model.call(new Prompt("只回复OK"));
            long latencyMs = (System.nanoTime() - startNs) / 1_000_000L;
            String reply = (resp != null && resp.getResult() != null && resp.getResult().getOutput() != null)
                    ? resp.getResult().getOutput().getText()
                    : "";
            String preview = reply != null ? reply.trim() : "";
            if (preview.length() > 40) {
                preview = preview.substring(0, 40) + "...";
            }
            return new ModelProbeResult(ep.id(), ep.modelName(), true, latencyMs, preview.isEmpty() ? "连接成功" : preview);
        } catch (Exception ex) {
            long latencyMs = (System.nanoTime() - startNs) / 1_000_000L;
            String msg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
            if (msg.length() > 160) {
                msg = msg.substring(0, 160) + "...";
            }
            return new ModelProbeResult(ep.id(), ep.modelName(), false, latencyMs, msg);
        }
    }

    private ChatModel buildChatModel(ModelEndpointRepository.Record ep) {
        String apiKey = resolveApiKey(ep);
        OpenAiApi api = OpenAiApi.builder()
                .baseUrl(ep.baseUrl())
                .apiKey(apiKey != null ? apiKey : "ollama")
                .completionsPath(ep.completionsPath())
                .build();

        return OpenAiChatModel.builder()
                .openAiApi(api)
                .defaultOptions(OpenAiChatOptions.builder()
                        .model(ep.modelName())
                        .temperature(0.7)
                        .build())
                .build();
    }

    private boolean isKeyReady(ModelEndpointRepository.Record ep) {
        // 1. 本地无鉴权服务（无 env 也无 DB 密文，如 ollama）直接就绪
        if ((ep.apiKeyEnv() == null || ep.apiKeyEnv().isBlank())
                && (ep.apiKeyCipher() == null || ep.apiKeyCipher().isBlank())) {
            return true;
        }
        String key = resolveApiKey(ep);
        return key != null && !key.isBlank() && !key.startsWith("your-");
    }

    private String resolveApiKey(ModelEndpointRepository.Record ep) {
        if (ep.apiKeyCipher() != null && !ep.apiKeyCipher().isBlank()) {
            String decrypted = apiKeyCrypto.decrypt(ep.apiKeyCipher());
            if (decrypted != null && !decrypted.isBlank()) {
                return decrypted;
            }
        }
        if (ep.apiKeyEnv() != null && !ep.apiKeyEnv().isBlank()) {
            // 【P0 安全坑】旧写法直接放行任意属性名：
            // return environment.getProperty(ep.apiKeyEnv());
            // 改法：读环境变量前再校验一次白名单（防御有人绕过 API 直接改库表）
            if (!isAllowedKeyEnv(ep.apiKeyEnv())) {
                log.warn("[LLM] 拒绝读取非白名单属性名 api_key_env={}", ep.apiKeyEnv());
                return null;
            }
            return environment.getProperty(ep.apiKeyEnv());
        }
        return null;
    }

    private void validateApiKeyEnv(String apiKeyEnv) {
        if (apiKeyEnv == null || apiKeyEnv.isBlank()) {
            return;
        }
        if (!isAllowedKeyEnv(apiKeyEnv)) {
            throw new IllegalArgumentException(
                    "非法 apiKeyEnv：" + apiKeyEnv + "（只允许 LLM_KEY_* 前缀或 " + ALLOWED_KEY_ENV_NAMES + "）"
            );
        }
    }

    private boolean isAllowedKeyEnv(String apiKeyEnv) {
        return apiKeyEnv.startsWith("LLM_KEY_") || ALLOWED_KEY_ENV_NAMES.contains(apiKeyEnv);
    }

    private ModelEndpointView toView(ModelEndpointRepository.Record r) {
        String resolvedKey = resolveApiKey(r);
        boolean ready = isKeyReady(r);
        String masked = (resolvedKey != null && !resolvedKey.isBlank() && !resolvedKey.startsWith("your-"))
                ? apiKeyCrypto.mask(resolvedKey)
                : null;
        return new ModelEndpointView(
                r.id(),
                r.role(),
                r.provider(),
                r.displayName(),
                r.baseUrl(),
                r.completionsPath(),
                r.modelName(),
                r.apiKeyEnv(),
                ready,
                masked,
                r.supportsThinking(),
                r.supportsVision(),
                r.enabled(),
                r.isDefault(),
                r.priority(),
                r.updatedAt()
        );
    }
}
