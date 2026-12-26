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
import java.util.concurrent.ConcurrentHashMap;

/**
 * 应用内模型路由与探测引擎（对标 ba/host/llm/config.py + probes.py + compat.py）。
 *
 * 职责：
 * 1. 按 ModelRole（SMART / FAST / VISION / LOCAL）动态解析可用的 ChatModel；
 * 2. 缓存 OpenAiChatModel 实例，修改配置时 invalidate() 立刻热更新，不用重启后端；
 * 3. 提供 probe(id) 连通性与延迟探测（发极短 1 句请求测速）。
 */
@Component
public class ModelRouter {

    private static final Logger log = LoggerFactory.getLogger(ModelRouter.class);

    public record ResolvedModel(String endpointId, String modelName, ChatModel chatModel) {
    }

    private final ModelEndpointRepository repository;
    private final Environment environment;
    private final ChatModel fallbackChatModel;

    private final Map<String, ChatModel> modelCache = new ConcurrentHashMap<>();

    public ModelRouter(
            ModelEndpointRepository repository,
            Environment environment,
            ChatModel fallbackChatModel
    ) {
        this.repository = repository;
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

        ModelEndpointRepository.Record rec = new ModelEndpointRepository.Record(
                req.id().trim(),
                role,
                req.provider().trim().toLowerCase(),
                req.displayName().trim(),
                req.baseUrl().trim(),
                completionsPath,
                req.modelName().trim(),
                apiKeyEnv,
                Boolean.TRUE.equals(req.supportsThinking()),
                Boolean.TRUE.equals(req.supportsVision()),
                req.enabled() == null || req.enabled(),
                Boolean.TRUE.equals(req.isDefault()),
                req.priority() != null ? req.priority() : 100,
                null
        );
        repository.upsert(rec);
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
     * 按角色挑选优先级最高且已配 Key（或无需 Key 的本地 Ollama）的端点；
     * 如果数据库里暂无可用端点，自动回退到 Spring Boot 默认装配的 ChatModel。
     */
    public ResolvedModel resolve(ModelRole role) {
        List<ModelEndpointRepository.Record> candidates = repository.findEnabledByRole(role);
        for (ModelEndpointRepository.Record ep : candidates) {
            if (isKeyReady(ep)) {
                ChatModel model = modelCache.computeIfAbsent(ep.id(), k -> buildChatModel(ep));
                log.debug("[LLM] role={} -> endpoint={} ({})", role, ep.id(), ep.modelName());
                return new ResolvedModel(ep.id(), ep.modelName(), model);
            }
        }
        log.warn("[LLM] role={} 无可用已配置端点，回退至默认 Spring ChatModel", role);
        return new ResolvedModel("spring-default", "default", fallbackChatModel);
    }

    /**
     * 实测指定端点的连通性与端到端延迟（ms）。
     */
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
                    "缺少密钥配置：" + ep.apiKeyEnv() + "（请在 application-local.yml 或环境变量中设置）"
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
                .apiKey(apiKey)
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
        if (ep.apiKeyEnv() == null || ep.apiKeyEnv().isBlank()) {
            // 本地 Ollama 等无鉴权服务直接视为就绪
            return true;
        }
        String key = environment.getProperty(ep.apiKeyEnv());
        return key != null && !key.isBlank() && !key.startsWith("your-");
    }

    private String resolveApiKey(ModelEndpointRepository.Record ep) {
        if (ep.apiKeyEnv() == null || ep.apiKeyEnv().isBlank()) {
            return "ollama";
        }
        String key = environment.getProperty(ep.apiKeyEnv());
        return (key != null && !key.isBlank()) ? key : "missing-key";
    }

    private ModelEndpointView toView(ModelEndpointRepository.Record r) {
        return new ModelEndpointView(
                r.id(),
                r.role(),
                r.provider(),
                r.displayName(),
                r.baseUrl(),
                r.completionsPath(),
                r.modelName(),
                r.apiKeyEnv(),
                isKeyReady(r),
                r.supportsThinking(),
                r.supportsVision(),
                r.enabled(),
                r.isDefault(),
                r.priority(),
                r.updatedAt()
        );
    }
}
