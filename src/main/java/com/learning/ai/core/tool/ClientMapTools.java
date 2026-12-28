package com.learning.ai.core.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.learning.ai.core.model.AgentEvent;
import com.learning.ai.core.protocol.ClientToolDispatcher;
import com.learning.ai.core.protocol.ModelProvider;
import com.learning.ai.core.protocol.ResolvedModel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.content.Media;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.util.MimeType;
import org.springframework.util.MimeTypeUtils;

import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * 客户端双向工具集（归位至 core/tool/，不再依赖 core/agent 包级私有的 RunContext）。
 *
 * <h3>完整闭环数据流（请求 → 挂起 → 回传 → 视觉巡检 → 唤醒）</h3>
 * <ol>
 *   <li>本类通过 {@link ClientToolDispatcher#register} 登记 {@code callId} 并拿到 {@link CompletableFuture}；</li>
 *   <li>通过 {@code eventSink.accept(AgentEvent.clientToolRequest(...))} 经 SSE 下发给浏览器；</li>
 *   <li>浏览器执行 Cesium 动作（读实时相机 / 截取 canvas JPEG），POST 到 {@code /api/geo/agent/tool-result}；</li>
 *   <li>后端校验 {@code sessionId + runId} 匹配后唤醒本方法；</li>
 *   <li>对于 {@link #inspectMapScreenshot}，立即解析 JPEG Base64 并调用 {@code modelProvider.resolveVision()}
 *       执行真实多模态看图巡检，只把精简的中文巡检报告返回给主/子模型（隔离图片 Token，不污染对话上下文）。</li>
 * </ol>
 */
public class ClientMapTools {

    private static final Logger log = LoggerFactory.getLogger(ClientMapTools.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long DEFAULT_TIMEOUT_SECONDS = 15L;

    private static final String VISION_SYSTEM_PROMPT = """
            你是 GeoAI 三维地球（Cesium）画面质检专员。请严格根据截图客观检查并用简洁中文输出报告（不超过 180 字）：
            1. 画面是否正常渲染（是否黑屏、空白、底图瓦片缺失或明显报错）；
            2. 标绘要素（点、线、面、文字标签）是否清晰可见、有无遮挡或重叠；
            3. 镜头视角与构图是否合适（偏近/偏远/被截断）以及底图风格/光照效果；
            4. 若发现问题，给出 1 条具体可执行的改进建议（如调整相机高度、修改颜色或重绘）。
            严禁编造截图中看不到的要素或文字。
            """;

    private final String sessionId;
    private final String runId;
    private final int maxSteps;
    private final BooleanSupplier cancelCheck;
    private final Consumer<AgentEvent> eventSink;
    private final ClientToolDispatcher dispatcher;
    private final ModelProvider modelProvider;

    public ClientMapTools(
            String sessionId,
            String runId,
            int maxSteps,
            BooleanSupplier cancelCheck,
            Consumer<AgentEvent> eventSink,
            ClientToolDispatcher dispatcher,
            ModelProvider modelProvider
    ) {
        this.sessionId = sessionId;
        this.runId = runId;
        this.maxSteps = maxSteps;
        this.cancelCheck = cancelCheck;
        this.eventSink = eventSink;
        this.dispatcher = dispatcher;
        this.modelProvider = modelProvider;
    }

    @Tool(description = "读取前端浏览器 Cesium 当前真实的相机姿态（经度、纬度、高度米、航向角、俯仰角及当前视野范围 bbox）。当需要确认用户或动画后的真实镜头位置时调用。")
    public String inspectLiveCamera() {
        return invokeClientTool("inspectLiveCamera", Map.of());
    }

    @Tool(description = "截取前端浏览器当前三维地球画面并调用 VISION 视觉模型进行真实看图巡检（检查标绘是否可见、是否重叠、视角构图、底图风格与光照效果）。")
    public String inspectMapScreenshot(
            @ToolParam(description = "希望视觉模型重点检查的内容，例如“北京到上海连线是否完整可见、标签有无重叠”") String focus
    ) {
        String safeFocus = (focus == null || focus.isBlank()) ? "整体地图视野、标绘可见性与构图效果" : focus.trim();
        String rawJson = invokeClientTool("inspectMapScreenshot", Map.of("focus", safeFocus));
        return inspectWithVisionModel(rawJson, safeFocus);
    }

    private boolean isCancelled() {
        return cancelCheck != null && cancelCheck.getAsBoolean();
    }

    private String invokeClientTool(String toolName, Map<String, Object> params) {
        if (isCancelled()) {
            return "任务已取消，跳过客户端工具 " + toolName + "。";
        }
        String callId = "ct-" + UUID.randomUUID().toString().substring(0, 8);
        CompletableFuture<String> future = dispatcher.register(callId, sessionId, runId, toolName);
        try {
            Map<String, Object> envelope = new LinkedHashMap<>();
            envelope.put("runId", runId);
            envelope.put("callId", callId);
            envelope.put("params", params);
            String argsJson = JSON.writeValueAsString(envelope);

            log.info("[ClientTool] 发起双向请求 session={} runId={} callId={} tool={}",
                    sessionId, runId, callId, toolName);
            if (eventSink != null) {
                eventSink.accept(AgentEvent.clientToolRequest(0, maxSteps, toolName, argsJson));
            }

            String result = future.get(DEFAULT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            return result != null ? result : "";
        } catch (TimeoutException te) {
            log.warn("[ClientTool] 等待前端回传超时 ({}s) session={} runId={} callId={} tool={}",
                    DEFAULT_TIMEOUT_SECONDS, sessionId, runId, callId, toolName);
            return "客户端工具 [" + toolName + "] 等待前端浏览器回传超时（" + DEFAULT_TIMEOUT_SECONDS + "秒），请稍后重试。";
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return "客户端工具 [" + toolName + "] 被中断。";
        } catch (Exception ex) {
            String msg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
            log.warn("[ClientTool] 客户端工具失败 session={} runId={} callId={} tool={}: {}",
                    sessionId, runId, callId, toolName, msg);
            return "客户端工具 [" + toolName + "] 执行失败：" + msg;
        } finally {
            dispatcher.remove(callId);
        }
    }

    /**
     * 解码前端回传的截图 dataUrl，并调用 VISION 多模态模型执行真实看图巡检。
     * 只向主/子模型返回精简中文巡检报告，避免把图片 Base64 塞入对话历史撑爆上下文。
     */
    private String inspectWithVisionModel(String rawJson, String focus) {
        if (rawJson == null || rawJson.isBlank() || !rawJson.trim().startsWith("{")) {
            return rawJson == null ? "未收到前端截图回传。" : rawJson;
        }
        try {
            JsonNode root = JSON.readTree(rawJson);
            if (!root.path("ok").asBoolean(true)) {
                return "前端截图失败：" + root.path("error").asText("未知错误");
            }
            int width = root.path("width").asInt(0);
            int height = root.path("height").asInt(0);
            String dataUrl = root.path("dataUrl").asText("");
            int commaIdx = dataUrl.indexOf(',');
            if (!dataUrl.startsWith("data:image/") || commaIdx < 0) {
                return "前端未返回有效的 Base64 图像数据（分辨率 " + width + "x" + height + "）。";
            }

            MimeType mimeType = parseImageMimeType(dataUrl.substring(0, commaIdx));
            byte[] imageBytes = Base64.getDecoder().decode(dataUrl.substring(commaIdx + 1));

            if (isCancelled()) {
                return "任务已取消，跳过视觉模型分析。";
            }
            Optional<ResolvedModel> visionOpt = modelProvider.resolveVision();
            if (visionOpt.isEmpty()) {
                log.warn("[Vision] session={} runId={} 未找到可用 VISION 视觉模型端点", sessionId, runId);
                return String.format(
                        "截图已成功从前端回传（%dx%d，约 %d KB），但后端尚未找到可用的视觉模型。请在前端「模型配置」中为 VISION 角色（或任意模型）启用并配置 API Key、勾选「支持视觉」后重试。",
                        width, height, Math.max(1, imageBytes.length / 1024)
                );
            }

            ResolvedModel vision = visionOpt.get();
            log.info("[Vision] 开始看图巡检 session={} runId={} model={} ({}) size={}x{} bytes={} focus={}",
                    sessionId, runId, vision.endpointId(), vision.modelName(),
                    width, height, imageBytes.length, focus);

            long startNs = System.nanoTime();
            Media media = new Media(mimeType, new ByteArrayResource(imageBytes));
            UserMessage userMsg = UserMessage.builder()
                    .text("请重点检查：" + focus)
                    .media(media)
                    .build();
            Prompt visionPrompt = new Prompt(List.of(new SystemMessage(VISION_SYSTEM_PROMPT), userMsg));

            ChatResponse response = vision.chatModel().call(visionPrompt);
            long latencyMs = (System.nanoTime() - startNs) / 1_000_000L;
            String report = extractReplyText(response);

            log.info("[Vision] 巡检完成 session={} runId={} model={} latencyMs={} reportLen={}",
                    sessionId, runId, vision.modelName(), latencyMs, report.length());
            return String.format(
                    "【VISION 画面巡检报告 | 模型=%s | %dx%d | %dms】\n%s",
                    vision.modelName(), width, height, latencyMs, report
            );
        } catch (Exception ex) {
            String msg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
            log.error("[Vision] 视觉模型巡检异常 session={} runId={}: {}", sessionId, runId, msg);
            return "截图已回传，但调用 VISION 视觉模型看图失败：" + msg;
        }
    }

    private static MimeType parseImageMimeType(String dataUrlHeader) {
        String lower = dataUrlHeader.toLowerCase();
        if (lower.contains("image/png")) {
            return MimeTypeUtils.IMAGE_PNG;
        }
        return MimeTypeUtils.IMAGE_JPEG;
    }

    private static String extractReplyText(ChatResponse response) {
        if (response == null || response.getResult() == null || response.getResult().getOutput() == null) {
            return "视觉模型未返回内容。";
        }
        String text = response.getResult().getOutput().getText();
        return (text == null || text.isBlank()) ? "视觉模型未返回有效文本。" : text.trim();
    }
}
