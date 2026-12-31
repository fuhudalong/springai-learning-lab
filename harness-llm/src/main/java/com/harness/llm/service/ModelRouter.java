package com.harness.llm.service;

import com.harness.llm.model.ModelEndpointUpsertRequest;
import com.harness.llm.model.ModelEndpointView;
import com.harness.llm.model.ModelProbeResult;
import com.harness.llm.persistence.ModelEndpointEntity;
import com.harness.llm.persistence.ModelEndpointRepository;
import com.harness.llm.security.ApiKeyCrypto;

import com.harness.core.spi.ModelProvider;
import com.harness.core.model.llm.ModelRole;
import com.harness.core.model.llm.ResolvedModel;
import com.harness.rag.spi.EmbeddingProvider;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.document.MetadataMode;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.core.env.Environment;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.http.client.reactive.JdkClientHttpConnector;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.client.RestClient;
import org.springframework.web.reactive.function.client.WebClient;

import java.net.http.HttpClient;
import java.time.Duration;
import java.time.OffsetDateTime;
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
 * 2. api_key_env 指定的白名单环境变量 / application-local.yml；
 * 3. 本地 Ollama 等无鉴权服务直接放行。
 */
@Component
public class ModelRouter implements ModelProvider, EmbeddingProvider {

    private static final Logger log = LoggerFactory.getLogger(ModelRouter.class);

    // 【P0 安全坑】api_key_env 若不做白名单限制，environment.getProperty(ep.getApiKeyEnv()) 能读出任意 Spring 属性
    // （例如填 spring.datasource.password 再把 baseUrl 指到恶意服务器，点测速就会把数据库密码发出去！）
    // 改法：只允许 LLM_KEY_* 前缀或下面显式登记的供应商 Key 变量名。
    private static final Set<String> ALLOWED_KEY_ENV_NAMES = Set.of(
            "SILICONFLOW_API_KEY",
            "DEEPSEEK_API_KEY",
            "GLM_API_KEY",
            "OPENAI_API_KEY"
    );

    private final ModelEndpointRepository repository;
    private final ApiKeyCrypto apiKeyCrypto;
    private final Environment environment;
    private final ChatModel fallbackChatModel;

    private final Map<String, ChatModel> modelCache = new ConcurrentHashMap<>();
    private final Map<String, OpenAiEmbeddingModel> embeddingModelCache = new ConcurrentHashMap<>();
    private final HttpClient sharedHttpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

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
        return repository.findAllByOrderByRoleAscIsDefaultDescPriorityAscIdAsc()
                .stream()
                .map(this::toView)
                .toList();
    }

    /**
     * 查询指定角色当前实际生效的模型视图（供健康探针 / 状态栏展示，与 resolve() 路由逻辑一致）。
     */
    public Optional<ModelEndpointView> resolveActiveView(ModelRole role) {
        List<ModelEndpointEntity> candidates = repository.findByRoleAndEnabledTrueOrderByIsDefaultDescPriorityAscIdAsc(role.name());
        for (ModelEndpointEntity ep : candidates) {
            if (isKeyReady(ep)) {
                return Optional.of(toView(ep));
            }
        }
        return Optional.empty();
    }

    @Transactional
    public void upsert(ModelEndpointUpsertRequest req) {
        String id = req.id().trim();
        String role = ModelRole.fromString(req.role()).name();
        String defaultPath = ModelRole.EMBEDDING.name().equals(role) ? "/v1/embeddings" : "/v1/chat/completions";
        String completionsPath = (req.completionsPath() == null || req.completionsPath().isBlank())
                ? defaultPath
                : req.completionsPath().trim();
        String apiKeyEnv = (req.apiKeyEnv() == null || req.apiKeyEnv().isBlank())
                ? null
                : req.apiKeyEnv().trim();
        validateApiKeyEnv(apiKeyEnv);

        String normalizedBaseUrl = req.baseUrl().trim();
        boolean hasNewKey = req.apiKey() != null && !req.apiKey().isBlank();
        OffsetDateTime now = OffsetDateTime.now();

        ModelEndpointEntity entity = repository.findById(id).orElseGet(() -> {
            ModelEndpointEntity fresh = new ModelEndpointEntity();
            fresh.setId(id);
            return fresh;
        });

        // 【P0 安全坑】若已有端点改了 baseUrl 却没填新 Key，不能无条件保留旧密文，否则真 Key 会被发往新地址！
        // 旧逻辑（无条件保留）：if (hasNewKey) entity.setApiKeyCipher(encrypt(...));
        boolean baseUrlChanged = entity.getBaseUrl() != null && !normalizedBaseUrl.equals(entity.getBaseUrl());
        if (hasNewKey) {
            entity.setApiKeyCipher(apiKeyCrypto.encrypt(req.apiKey()));
        } else if (baseUrlChanged) {
            log.warn("[LLM] endpoint={} 的 baseUrl 已变更（{} -> {}），自动清空原加密密钥以防泄露",
                    id, entity.getBaseUrl(), normalizedBaseUrl);
            entity.setApiKeyCipher(null);
        }

        boolean wantDefault = Boolean.TRUE.equals(req.isDefault());
        if (wantDefault) {
            repository.clearDefaultByRole(role, now);
        }

        entity.setRole(role);
        entity.setProvider(req.provider().trim().toLowerCase());
        entity.setDisplayName(req.displayName().trim());
        entity.setBaseUrl(normalizedBaseUrl);
        entity.setCompletionsPath(completionsPath);
        entity.setModelName(req.modelName().trim());
        entity.setApiKeyEnv(apiKeyEnv);
        entity.setSupportsThinking(Boolean.TRUE.equals(req.supportsThinking()));
        entity.setSupportsVision(Boolean.TRUE.equals(req.supportsVision()));
        entity.setEnabled(req.enabled() == null || req.enabled());
        entity.setDefault(wantDefault);
        entity.setPriority(req.priority() != null ? req.priority() : 100);
        entity.setUpdatedAt(now);

        repository.save(entity);
        evictModelCache(id);
    }

    @Transactional
    public boolean setDefault(String id) {
        Optional<ModelEndpointEntity> opt = repository.findById(id);
        if (opt.isEmpty()) {
            return false;
        }
        OffsetDateTime now = OffsetDateTime.now();
        ModelEndpointEntity entity = opt.get();
        repository.clearDefaultByRole(entity.getRole(), now);
        entity.setDefault(true);
        entity.setEnabled(true);
        entity.setUpdatedAt(now);
        repository.save(entity);
        return true;
    }

    @Transactional
    public boolean toggleEnabled(String id) {
        Optional<ModelEndpointEntity> opt = repository.findById(id);
        if (opt.isEmpty()) {
            return false;
        }
        ModelEndpointEntity entity = opt.get();
        entity.setEnabled(!entity.isEnabled());
        entity.setUpdatedAt(OffsetDateTime.now());
        repository.save(entity);
        evictModelCache(id);
        return true;
    }

    /**
     * 安全删除端点（防把全部模型删光或删掉当前正在使用的默认模型）。
     */
    @Transactional
    public String deleteEndpoint(String id) {
        Optional<ModelEndpointEntity> opt = repository.findById(id);
        if (opt.isEmpty()) {
            return "NOT_FOUND";
        }
        ModelEndpointEntity target = opt.get();
        if (target.isDefault()) {
            return "不能删除当前默认模型，请先将同角色的其他模型设为默认后再删除。";
        }
        if ("SMART".equals(target.getRole()) && target.isEnabled()
                && repository.countByRoleAndEnabledTrue(ModelRole.SMART.name()) <= 1) {
            return "不能删除最后一个启用的 SMART 主模型。";
        }
        repository.deleteById(id);
        evictModelCache(id);
        return "OK";
    }

    @Override
    public ResolvedModel resolve(ModelRole role) {
        return resolve(null, role, null);
    }

    @Override
    public ResolvedModel resolve(String endpointId, ModelRole fallbackRole, String thinkingLevel) {
        String effort = normalizeThinkingLevel(thinkingLevel);
        if (endpointId != null && !endpointId.isBlank()) {
            ModelEndpointEntity chosen = repository.findById(endpointId.trim()).orElse(null);
            if (chosen != null && chosen.isEnabled() && isKeyReady(chosen)) {
                return buildResolved(chosen, effort);
            }
            log.warn("[LLM] 指定端点 endpointId={} 不存在/未启用/未配 Key，回退至角色 {}", endpointId, fallbackRole);
        }
        ResolvedModel direct = findReadyByRole(fallbackRole, effort);
        if (direct != null) {
            return direct;
        }
        if (fallbackRole != ModelRole.SMART) {
            ResolvedModel smartFallback = findReadyByRole(ModelRole.SMART, effort);
            if (smartFallback != null) {
                log.info("[LLM] role={} 暂无可用端点，回退借用 SMART ({})", fallbackRole, smartFallback.endpointId());
                return smartFallback;
            }
        }
        log.warn("[LLM] role={} 无可用已配置端点，回退至默认 Spring ChatModel", fallbackRole);
        return new ResolvedModel("spring-default", "default", fallbackChatModel);
    }

    @Override
    public Optional<ResolvedModel> resolveVision() {
        // 1. 优先使用 VISION 角色下已启用、Key 就绪且声明支持视觉的端点
        List<ModelEndpointEntity> visionCandidates =
                repository.findByRoleAndEnabledTrueOrderByIsDefaultDescPriorityAscIdAsc(ModelRole.VISION.name());
        for (ModelEndpointEntity ep : visionCandidates) {
            if (ep.isSupportsVision() && isKeyReady(ep)) {
                ChatModel model = modelCache.computeIfAbsent(ep.getId(), k -> buildChatModel(ep));
                log.info("[LLM] VISION -> endpoint={} ({})", ep.getId(), ep.getModelName());
                return Optional.of(new ResolvedModel(ep.getId(), ep.getModelName(), model, true));
            }
        }
        // 2. 兜底：若用户把多模态模型配在了其他角色（如 SMART/LOCAL）且勾选了 supportsVision，也直接复用
        for (ModelEndpointEntity ep : repository.findAllByOrderByRoleAscIsDefaultDescPriorityAscIdAsc()) {
            if (ep.isEnabled() && ep.isSupportsVision() && isKeyReady(ep)) {
                ChatModel model = modelCache.computeIfAbsent(ep.getId(), k -> buildChatModel(ep));
                log.info("[LLM] VISION (fallback supportsVision=true) -> endpoint={} ({})", ep.getId(), ep.getModelName());
                return Optional.of(new ResolvedModel(ep.getId(), ep.getModelName(), model, true));
            }
        }
        log.warn("[LLM] 未找到任何已启用、已配置 Key 且 supportsVision=true 的视觉模型端点");
        return Optional.empty();
    }

    private ResolvedModel findReadyByRole(ModelRole role, String effort) {
        List<ModelEndpointEntity> candidates =
                repository.findByRoleAndEnabledTrueOrderByIsDefaultDescPriorityAscIdAsc(role.name());
        for (ModelEndpointEntity ep : candidates) {
            if (isKeyReady(ep)) {
                return buildResolved(ep, effort);
            }
        }
        return null;
    }

    private ResolvedModel buildResolved(ModelEndpointEntity ep, String effort) {
        // 仅当端点声明 supportsThinking=true 时才下发 reasoningEffort，避免纯非推理模型 API 报 400
        String effectiveEffort = ep.isSupportsThinking() ? effort : null;
        String cacheKey = ep.getId() + ":" + (effectiveEffort != null ? effectiveEffort : "default");
        ChatModel model = modelCache.computeIfAbsent(cacheKey, k -> buildChatModel(ep, effectiveEffort));
        log.debug("[LLM] endpoint={} ({}) reasoningEffort={}", ep.getId(), ep.getModelName(), effectiveEffort);
        return new ResolvedModel(ep.getId(), ep.getModelName(), model, ep.isSupportsVision());
    }

    private void evictModelCache(String endpointId) {
        Runnable doEvict = () -> {
            String prefix = endpointId + ":";
            modelCache.keySet().removeIf(k -> k.equals(endpointId) || k.startsWith(prefix));
            embeddingModelCache.remove(endpointId);
        };
        // 若在事务内，等 DB COMMIT 后再清缓存，避免并发读把旧行回填进 modelCache
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    doEvict.run();
                }
            });
        } else {
            doEvict.run();
        }
    }

    @Override
    public EmbeddingResult embedBatch(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return new EmbeddingResult("", "", List.of());
        }
        ModelEndpointEntity ep = findReadyEmbeddingEndpoint();
        OpenAiEmbeddingModel model = embeddingModelCache.computeIfAbsent(ep.getId(), k -> buildEmbeddingModel(ep));
        List<float[]> vectors = model.embed(texts);
        log.debug("[LLM] EMBEDDING -> endpoint={} ({}) batchSize={}", ep.getId(), ep.getModelName(), texts.size());
        return new EmbeddingResult(ep.getId(), ep.getModelName(), vectors);
    }

    private ModelEndpointEntity findReadyEmbeddingEndpoint() {
        List<ModelEndpointEntity> candidates =
                repository.findByRoleAndEnabledTrueOrderByIsDefaultDescPriorityAscIdAsc(ModelRole.EMBEDDING.name());
        for (ModelEndpointEntity ep : candidates) {
            if (isKeyReady(ep)) {
                return ep;
            }
        }
        throw new IllegalStateException(
                "未找到已启用且 Key 就绪的 EMBEDDING 向量模型端点，请先在「模型配置」中配置 EMBEDDING 端点（如 SiliconFlow · BAAI/bge-m3）。"
        );
    }

    private OpenAiEmbeddingModel buildEmbeddingModel(ModelEndpointEntity ep) {
        String apiKey = resolveApiKey(ep);
        String embeddingsPath = (ep.getCompletionsPath() == null || ep.getCompletionsPath().isBlank()
                || "/v1/chat/completions".equals(ep.getCompletionsPath()))
                ? "/v1/embeddings"
                : ep.getCompletionsPath();
        JdkClientHttpRequestFactory rf = new JdkClientHttpRequestFactory(sharedHttpClient);
        rf.setReadTimeout(Duration.ofSeconds(60));
        OpenAiApi api = OpenAiApi.builder()
                .baseUrl(ep.getBaseUrl())
                .apiKey(apiKey != null ? apiKey : "ollama")
                .embeddingsPath(embeddingsPath)
                .restClientBuilder(RestClient.builder().requestFactory(rf))
                .build();
        OpenAiEmbeddingOptions options = OpenAiEmbeddingOptions.builder()
                .model(ep.getModelName())
                .build();
        return new OpenAiEmbeddingModel(api, MetadataMode.EMBED, options);
    }

    private static String normalizeThinkingLevel(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String norm = raw.trim().toLowerCase();
        return ("low".equals(norm) || "medium".equals(norm) || "high".equals(norm)) ? norm : null;
    }

    public ModelProbeResult probe(String id) {
        ModelEndpointEntity ep = repository.findById(id).orElse(null);
        if (ep == null) {
            return new ModelProbeResult(id, "", false, 0, "端点不存在");
        }
        if (!isKeyReady(ep)) {
            return new ModelProbeResult(
                    ep.getId(),
                    ep.getModelName(),
                    false,
                    0,
                    "未配置 API Key（点击「编辑」即可直接加密存入数据库）"
            );
        }

        long startNs = System.nanoTime();
        try {
            if (ModelRole.EMBEDDING.name().equals(ep.getRole())) {
                float[] vec = buildEmbeddingModel(ep).embed("geoai embedding probe");
                long latencyMs = (System.nanoTime() - startNs) / 1_000_000L;
                return new ModelProbeResult(
                        ep.getId(), ep.getModelName(), true, latencyMs,
                        "向量连通 (dim=" + vec.length + ")"
                );
            }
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
            return new ModelProbeResult(ep.getId(), ep.getModelName(), true, latencyMs, preview.isEmpty() ? "连接成功" : preview);
        } catch (Exception ex) {
            long latencyMs = (System.nanoTime() - startNs) / 1_000_000L;
            String msg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
            if (msg.length() > 160) {
                msg = msg.substring(0, 160) + "...";
            }
            return new ModelProbeResult(ep.getId(), ep.getModelName(), false, latencyMs, msg);
        }
    }

    private ChatModel buildChatModel(ModelEndpointEntity ep) {
        return buildChatModel(ep, null);
    }

    private ChatModel buildChatModel(ModelEndpointEntity ep, String reasoningEffort) {
        String apiKey = resolveApiKey(ep);
        JdkClientHttpRequestFactory rf = new JdkClientHttpRequestFactory(sharedHttpClient);
        rf.setReadTimeout(Duration.ofSeconds(180));
        OpenAiApi api = OpenAiApi.builder()
                .baseUrl(ep.getBaseUrl())
                .apiKey(apiKey != null ? apiKey : "ollama")
                .completionsPath(ep.getCompletionsPath())
                .restClientBuilder(RestClient.builder().requestFactory(rf))
                .webClientBuilder(WebClient.builder().clientConnector(new JdkClientHttpConnector(sharedHttpClient)))
                .build();

        OpenAiChatOptions.Builder optionsBuilder = OpenAiChatOptions.builder()
                .model(ep.getModelName())
                .streamUsage(true);
        // 推理模型不强行下发 temperature（部分推理端点传 temperature 会报 400）
        if (!ep.isSupportsThinking()) {
            optionsBuilder.temperature(0.7);
        }
        if (reasoningEffort != null) {
            optionsBuilder.reasoningEffort(reasoningEffort);
        }

        return OpenAiChatModel.builder()
                .openAiApi(api)
                .defaultOptions(optionsBuilder.build())
                .build();
    }

    private boolean isKeyReady(ModelEndpointEntity ep) {
        if ((ep.getApiKeyEnv() == null || ep.getApiKeyEnv().isBlank())
                && (ep.getApiKeyCipher() == null || ep.getApiKeyCipher().isBlank())) {
            return true;
        }
        String key = resolveApiKey(ep);
        return key != null && !key.isBlank() && !key.startsWith("your-");
    }

    private String resolveApiKey(ModelEndpointEntity ep) {
        if (ep.getApiKeyCipher() != null && !ep.getApiKeyCipher().isBlank()) {
            String decrypted = apiKeyCrypto.decrypt(ep.getApiKeyCipher());
            if (decrypted != null && !decrypted.isBlank()) {
                return decrypted;
            }
        }
        if (ep.getApiKeyEnv() != null && !ep.getApiKeyEnv().isBlank()) {
            // 【P0 安全坑】旧写法直接放行任意属性名：
            // return environment.getProperty(ep.getApiKeyEnv());
            // 改法：读环境变量前再校验一次白名单
            if (!isAllowedKeyEnv(ep.getApiKeyEnv())) {
                log.warn("[LLM] 拒绝读取非白名单属性名 api_key_env={}", ep.getApiKeyEnv());
                return null;
            }
            return environment.getProperty(ep.getApiKeyEnv());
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

    private ModelEndpointView toView(ModelEndpointEntity r) {
        String resolvedKey = resolveApiKey(r);
        boolean ready = isKeyReady(r);
        String masked = (resolvedKey != null && !resolvedKey.isBlank() && !resolvedKey.startsWith("your-"))
                ? apiKeyCrypto.mask(resolvedKey)
                : null;
        return new ModelEndpointView(
                r.getId(),
                r.getRole(),
                r.getProvider(),
                r.getDisplayName(),
                r.getBaseUrl(),
                r.getCompletionsPath(),
                r.getModelName(),
                r.getApiKeyEnv(),
                ready,
                masked,
                r.isSupportsThinking(),
                r.isSupportsVision(),
                r.isEnabled(),
                r.isDefault(),
                r.getPriority(),
                r.getUpdatedAt()
        );
    }
}
