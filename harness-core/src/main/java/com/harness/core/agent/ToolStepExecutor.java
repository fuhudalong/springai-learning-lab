package com.harness.core.agent;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.harness.core.context.ContextProjector;
import com.harness.core.model.tool.ApprovalDecision;
import com.harness.core.model.tool.ApprovalResult;
import com.harness.core.model.llm.ResolvedModel;
import com.harness.core.model.tool.ToolCallContext;
import com.harness.core.model.tool.ToolResult;
import com.harness.core.spi.ToolApproval;
import com.harness.core.spi.ToolRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.content.Media;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 单步工具逐个执行器（完全脱离 Spring AI ToolCallback 反射黑盒，直接驱动自研 {@link ToolRegistry}）。
 *
 * <h3>执行流水线</h3>
 * <ol>
 *   <li>解析大模型传入的参数 JSON 为 {@code Map<String, Object>}（坏 JSON 立即触发单工具自愈反馈）；</li>
 *   <li>通过 {@link ToolRegistry#resolveFromLlm} 反查全局唯一的 {@code runtimeName (provider:local)}；</li>
 *   <li>经过 {@link ToolApproval} 审批切口（支持放行、改写参数或拦截拒绝）；</li>
 *   <li>调用 {@link ToolRegistry#callByRuntimeName} 获取强类型 {@link ToolResult}（无多余双引号转义）；</li>
 *   <li>若工具返回多模态图片（{@link ToolResult#hasMedia()}），经由 {@link ToolMediaBridge} 实现“原生视觉直通 / VISION 桥接 + 前端实拍推送”；</li>
 *   <li>执行超长输出截断并落库/推送 SSE 事件。</li>
 * </ol>
 */
final class ToolStepExecutor {

    private static final Logger log = LoggerFactory.getLogger(ToolStepExecutor.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final ContextProjector contextProjector;
    private final ToolMediaBridge mediaBridge;

    ToolStepExecutor(ContextProjector contextProjector) {
        this.contextProjector = contextProjector;
        this.mediaBridge = new ToolMediaBridge();
    }

    List<Message> executeTools(
            int step,
            Prompt currentPrompt,
            ChatResponse chatResponse,
            ResolvedModel activeModel,
            ToolRegistry toolRegistry,
            ToolApproval toolApproval,
            RunContext ctx,
            RunJournal journal
    ) {
        AssistantMessage assistantMessage = chatResponse.getResult().getOutput();
        List<AssistantMessage.ToolCall> toolCalls = assistantMessage.getToolCalls();
        List<ToolResponseMessage.ToolResponse> responses = new ArrayList<>(toolCalls.size());
        List<Media> pendingNativeMedia = new ArrayList<>();
        List<String> mediaSourceTools = new ArrayList<>();
        ToolApproval safeApproval = toolApproval != null ? toolApproval : ToolApproval.allowAll();

        for (AssistantMessage.ToolCall tc : toolCalls) {
            if (ctx.isCancelled()) {
                break;
            }

            journal.recordToolCall(step, tc);
            long startNs = System.nanoTime();

            String llmToolName = tc.name();
            String rawArgsJson = (tc.arguments() == null || tc.arguments().isBlank()) ? "{}" : tc.arguments();
            ToolCallContext callContext = new ToolCallContext(
                    ctx.sessionId(),
                    ctx.runId(),
                    ctx.agentName(),
                    tc.id(),
                    step,
                    ctx::emit,
                    Map.of()
            );

            ToolResult result;
            String summaryPrefix = llmToolName + ": ";

            Optional<String> runtimeNameOpt = toolRegistry != null
                    ? toolRegistry.resolveFromLlm(llmToolName)
                    : Optional.empty();

            if (runtimeNameOpt.isEmpty()) {
                result = ToolResult.error("未知工具 [" + llmToolName + "]，请从当前可用工具列表中选择正确的工具名重新调用。");
                summaryPrefix = "[未知工具自愈] ";
            } else {
                String runtimeName = runtimeNameOpt.get();
                Map<String, Object> parsedArgs = null;
                Exception parseError = null;
                try {
                    parsedArgs = JSON.readValue(rawArgsJson, MAP_TYPE);
                    if (parsedArgs == null) {
                        parsedArgs = Map.of();
                    }
                } catch (Exception ex) {
                    parseError = ex;
                }

                if (parseError != null) {
                    String errMsg = parseError.getMessage() != null ? parseError.getMessage() : parseError.getClass().getSimpleName();
                    log.warn("[Agent] session={} runId={} step={} tool={} 参数 JSON 解析失败: {}",
                            ctx.sessionId(), ctx.runId(), step, runtimeName, errMsg);
                    result = ToolResult.error("工具 [" + llmToolName
                            + "] 参数解析失败（请务必使用标准双引号 JSON 并核对参数名与类型后重试）：" + errMsg);
                    summaryPrefix = "[参数自愈] " + llmToolName + ": ";
                } else {
                    ApprovalResult approval = safeApproval.check(runtimeName, parsedArgs, callContext);
                    if (approval != null && approval.decision() != ApprovalDecision.APPROVE) {
                        String reason = (approval.reason() != null && !approval.reason().isBlank())
                                ? approval.reason()
                                : "工具调用已被安全策略拦截";
                        result = ToolResult.error("【审批拦截】" + reason);
                        summaryPrefix = "[审批拦截] " + llmToolName + ": ";
                    } else {
                        Map<String, Object> effectiveArgs = (approval != null && approval.modifiedArguments() != null)
                                ? approval.modifiedArguments()
                                : parsedArgs;
                        try {
                            result = toolRegistry.callByRuntimeName(runtimeName, effectiveArgs, callContext);
                            if (result.isError()) {
                                summaryPrefix = "[工具错误] " + llmToolName + ": ";
                            }
                        } catch (Exception ex) {
                            String errMsg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
                            log.warn("[Agent] session={} runId={} step={} tool={} 执行异常，触发单工具自愈: {}",
                                    ctx.sessionId(), ctx.runId(), step, runtimeName, errMsg);
                            result = ToolResult.error("工具 [" + llmToolName + "] 执行异常：" + errMsg);
                            summaryPrefix = "[执行异常自愈] " + llmToolName + ": ";
                        }
                    }
                }
            }

            // 消费工具返回的多模态媒体附件（如 MCP ImageContent 截屏）
            String effectiveOutput = result.output();
            if (result.hasMedia()) {
                ToolMediaBridge.ProcessedMedia mediaOut = mediaBridge.process(
                        step, llmToolName, result.extraContent(), activeModel, ctx
                );
                if (!mediaOut.appendedToolText().isEmpty()) {
                    effectiveOutput = effectiveOutput + mediaOut.appendedToolText();
                }
                if (!mediaOut.nativeMediaForNextTurn().isEmpty()) {
                    pendingNativeMedia.addAll(mediaOut.nativeMediaForNextTurn());
                    mediaSourceTools.add(llmToolName);
                }
            }

            String truncated = contextProjector.truncateToolOutput(effectiveOutput);
            long durationMs = (System.nanoTime() - startNs) / 1_000_000L;
            journal.recordToolResult(step, llmToolName, summaryPrefix + truncated, durationMs);
            responses.add(new ToolResponseMessage.ToolResponse(tc.id(), llmToolName, truncated));
        }

        // 构造回喂给下一步大模型的历史消息：工具调用步的 AssistantMessage 保持 content=""、只保留纯净 toolCalls，
        // 严格对齐 DeepSeek-V3 / Qwen / OpenAI 的 Function Calling 训练分布
        AssistantMessage cleanToolCallTurn = AssistantMessage.builder()
                .content("")
                .toolCalls(toolCalls)
                .build();

        List<Message> nextHistory = new ArrayList<>(currentPrompt.getInstructions());
        nextHistory.add(cleanToolCallTurn);
        nextHistory.add(ToolResponseMessage.builder().responses(responses).build());

        // 若主模型原生支持视觉且本步工具返回了图像，紧跟在 ToolResponseMessage 之后追加一条多模态 UserMessage
        if (!pendingNativeMedia.isEmpty()) {
            nextHistory.add(mediaBridge.buildNativeFollowUpMessage(mediaSourceTools, pendingNativeMedia));
        }
        return nextHistory;
    }
}
