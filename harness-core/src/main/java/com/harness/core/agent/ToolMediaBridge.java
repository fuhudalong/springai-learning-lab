package com.harness.core.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.harness.core.model.AgentEvent;
import com.harness.core.model.llm.ResolvedModel;
import com.harness.core.model.tool.ToolResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.content.Media;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.util.MimeType;
import org.springframework.util.MimeTypeUtils;

import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 工具多模态图像回流桥接器（极简机制版，零业务 Prompt、零隐式额外模型调用）。
 *
 * <h3>核心职责</h3>
 * <ol>
 *   <li>解码 Base64 图像并通过 SSE 发射 {@code tool_media} 事件供前端轨迹实时预览；</li>
 *   <li>若当前主模型声明 {@code supportsVision == true}，将图像封装为紧随 {@code ToolResponseMessage}
 *       之后的多模态 {@link UserMessage} 直接喂给主模型；</li>
 *   <li>若当前主模型不支持视觉，不偷偷发起额外 VLM 调用，而是返回清晰提示。</li>
 * </ol>
 */
final class ToolMediaBridge {

    private static final Logger log = LoggerFactory.getLogger(ToolMediaBridge.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    /** 单张内联推给前端 SSE 的最大 Base64 字符数（约 1.8MB 原始图，防止撑爆浏览器内存） */
    private static final int MAX_SSE_BASE64_CHARS = 2_500_000;

    record ProcessedMedia(
            String appendedToolText,
            List<Media> nativeMediaForNextTurn
    ) {
        static final ProcessedMedia EMPTY = new ProcessedMedia("", List.of());
    }

    ProcessedMedia process(
            int step,
            String llmToolName,
            List<ToolResult.MediaContent> mediaContents,
            ResolvedModel activeModel,
            RunContext ctx
    ) {
        if (mediaContents == null || mediaContents.isEmpty()) {
            return ProcessedMedia.EMPTY;
        }

        List<Media> decodedMedia = new ArrayList<>();
        for (ToolResult.MediaContent item : mediaContents) {
            if (item == null || item.base64Data() == null || item.base64Data().isBlank()) {
                continue;
            }
            String safeMime = (item.mimeType() == null || item.mimeType().isBlank())
                    ? "image/jpeg"
                    : item.mimeType().trim();
            byte[] bytes = decodeBase64Quietly(item.base64Data());
            if (bytes == null || bytes.length == 0) {
                log.warn("[MediaBridge] 工具 {} 返回了无法解码的 Base64 图像数据，已跳过", llmToolName);
                continue;
            }
            decodedMedia.add(new Media(parseMimeQuietly(safeMime), new ByteArrayResource(bytes)));
            emitMediaEvent(step, llmToolName, safeMime, item.base64Data(), item.label(), ctx);
        }

        if (decodedMedia.isEmpty()) {
            return ProcessedMedia.EMPTY;
        }

        if (activeModel != null && activeModel.supportsVision()) {
            String note = "\n[系统提示：工具已返回 " + decodedMedia.size()
                    + " 张实时图像，已自动附在紧随其后的多模态消息中，请直接结合图像内容核验并回答。]";
            return new ProcessedMedia(note, List.copyOf(decodedMedia));
        }

        String hint = "\n[提示：工具已返回 " + decodedMedia.size()
                + " 张图像（已在界面预览），但当前主模型不支持视觉（supportsVision=false），无法直接看图。请切换到支持视觉的模型后重试。]";
        return new ProcessedMedia(hint, List.of());
    }

    UserMessage buildNativeFollowUpMessage(List<String> sourceTools, List<Media> mediaList) {
        String toolList = sourceTools.isEmpty() ? "外部工具" : String.join(", ", sourceTools);
        return UserMessage.builder()
                .text("以上为工具 [" + toolList + "] 返回的实时图像附件（共 " + mediaList.size()
                        + " 张）。请结合图像中的真实视觉内容继续完成核验、修正或向用户汇报。")
                .media(mediaList)
                .build();
    }

    private void emitMediaEvent(
            int step,
            String llmToolName,
            String mimeType,
            String base64Data,
            String label,
            RunContext ctx
    ) {
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("mimeType", mimeType);
            payload.put("label", (label != null && !label.isBlank()) ? label : llmToolName);
            if (base64Data.length() <= MAX_SSE_BASE64_CHARS) {
                payload.put("base64Data", base64Data);
            } else {
                payload.put("omitted", true);
                payload.put("reason", "图像体积超过内联预览上限");
            }
            ctx.emit(AgentEvent.toolMedia(step, ctx.maxSteps(), llmToolName, JSON.writeValueAsString(payload)));
        } catch (Exception ex) {
            log.debug("[MediaBridge] 序列化 tool_media 事件失败: {}", ex.getMessage());
        }
    }

    private static byte[] decodeBase64Quietly(String raw) {
        try {
            String cleaned = raw.trim();
            int commaIdx = cleaned.indexOf(',');
            if (cleaned.startsWith("data:") && commaIdx > 0) {
                cleaned = cleaned.substring(commaIdx + 1);
            }
            return Base64.getMimeDecoder().decode(cleaned);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static MimeType parseMimeQuietly(String mime) {
        try {
            return MimeTypeUtils.parseMimeType(mime);
        } catch (Exception ex) {
            return MimeTypeUtils.IMAGE_JPEG;
        }
    }
}
