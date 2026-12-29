package com.learning.ai.core.agent;

import com.learning.ai.core.context.ContextProjector;
import com.learning.ai.core.model.AgentEvent;
import com.learning.ai.core.model.GeoAgentResponse;
import com.learning.ai.core.scene.ScenePatch;
import com.learning.ai.core.protocol.HistoryStore;
import com.learning.ai.core.protocol.ModelProvider;
import com.learning.ai.core.protocol.ResolvedModel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * 纯通用显式 Agent 循环引擎（对标 ba/core/runtime/loop.py）。
 *
 * <h3>设计铁律（ArchUnit 守门）</h3>
 * <ul>
 *   <li><b>零业务 Prompt</b>：不知道主智能体、不知道视觉质检员，角色策略全部由外部传入 {@link AgentProfile}；</li>
 *   <li><b>零具体工具依赖</b>：不 import {@code core.tool.*}，只接收 {@code ToolCallback[]} 与动作收集器；</li>
 *   <li><b>唯一循环</b>：主智能体（{@code host.agent.MainGeoAgent}）与任意子智能体（如 {@code VisionInspectorTool}）平级复用本引擎。</li>
 * </ul>
 */
public class AgentLoop {

    private static final Logger log = LoggerFactory.getLogger(AgentLoop.class);

    private static final int KEEP_RECENT_TOOL_TURNS_IN_LOOP = 2;

    private final ModelProvider modelProvider;
    private final HistoryStore historyStore;
    private final ContextProjector contextProjector;
    private final ModelStepStreamer stepStreamer;
    private final ToolStepExecutor toolExecutor;

    public AgentLoop(
            ModelProvider modelProvider,
            HistoryStore historyStore,
            ContextProjector contextProjector
    ) {
        this.modelProvider = modelProvider;
        this.historyStore = historyStore;
        this.contextProjector = contextProjector != null ? contextProjector : new ContextProjector();
        this.stepStreamer = new ModelStepStreamer();
        this.toolExecutor = new ToolStepExecutor(this.contextProjector);
    }

    /**
     * 执行一次完整的显式 {@code while (step < maxSteps)} 推理与工具调用循环。
     */
    public GeoAgentResponse execute(
            AgentProfile profile,
            String sessionId,
            String runId,
            List<Message> initialMessages,
            ToolCallback[] callbacks,
            Supplier<List<ScenePatch>> drainPendingPatches,
            Supplier<List<ScenePatch>> allPatchesSupplier,
            JournalMode journalMode,
            BooleanSupplier isCancelled,
            Consumer<AgentEvent> eventSink
    ) {
        int safeMaxSteps = Math.max(1, Math.min(profile.maxSteps(), 12));
        RunContext ctx = new RunContext(sessionId, runId, profile.name(), safeMaxSteps, isCancelled, eventSink);
        RunJournal journal = new RunJournal(historyStore, ctx, journalMode);

        Map<String, ToolCallback> callbackMap = ToolStepExecutor.indexCallbacks(callbacks);
        ToolCallingChatOptions chatOptions = ToolCallingChatOptions.builder()
                .toolCallbacks(callbacks != null ? callbacks : new ToolCallback[0])
                .internalToolExecutionEnabled(false)
                .build();

        ResolvedModel resolved = modelProvider.resolve(
                profile.modelEndpointId(), profile.modelRole(), profile.thinkingLevel()
        );
        ChatModel chatModel = resolved.chatModel();
        log.info("[Loop:{}] session={} runId={} model={} ({}) thinking={} tools={} maxSteps={} mode={}",
                profile.name(), sessionId, runId, resolved.endpointId(), resolved.modelName(),
                profile.thinkingLevel() != null ? profile.thinkingLevel() : "default",
                callbackMap.keySet(), safeMaxSteps, journalMode);

        Prompt prompt = new Prompt(initialMessages, chatOptions);
        int step = 0;

        try {
            while (step < safeMaxSteps) {
                if (ctx.isCancelled()) {
                    return journal.cancel(step, "before_step", safeGet(allPatchesSupplier));
                }
                step++;
                boolean isFinalStep = (step == safeMaxSteps);
                journal.emitStepStart(step);

                Prompt basePrompt = isFinalStep ? buildFinalWrapUpPrompt(prompt) : prompt;
                // 单轮多步防雪球：保留最近 2 步工具原始输出，自动折叠更早的超长工具响应
                List<Message> foldedInstructions = contextProjector.foldStaleToolOutputs(
                        basePrompt.getInstructions(), KEEP_RECENT_TOOL_TURNS_IN_LOOP
                );
                Prompt requestPrompt = (foldedInstructions == basePrompt.getInstructions())
                        ? basePrompt
                        : new Prompt(foldedInstructions, basePrompt.getOptions());
                ModelStepStreamer.StepOutput out = stepStreamer.streamStep(chatModel, requestPrompt, step, ctx);
                if (ctx.isCancelled() || out.response() == null) {
                    return journal.cancel(step, "during_llm_stream", safeGet(allPatchesSupplier));
                }

                log.info("[Loop:{}] session={} runId={} step={}/{} model={} firstTokenMs={} llmLatencyMs={} tokens(in={}, out={}, total={})",
                        profile.name(), sessionId, runId, step, safeMaxSteps, resolved.modelName(),
                        out.firstTokenMs(), out.llmLatencyMs(), out.promptTokens(), out.completionTokens(), out.totalTokens());

                // 停机出口：无需调用工具，或已达最大步数上限 -> 记录思考并完成收尾
                if (isFinalStep || !out.hasToolCalls()) {
                    journal.recordThinking(step, out.reasoningText(), out.llmLatencyMs(), false);
                    return journal.complete(step, resolved, out, safeGet(allPatchesSupplier));
                }

                // 继续行动：先记录调工具前的思考依据，再逐个执行工具调用
                journal.recordThinking(step, out.combinedThought(), out.llmLatencyMs(), true);
                if (ctx.isCancelled()) {
                    return journal.cancel(step, "before_tools", safeGet(allPatchesSupplier));
                }

                List<Message> nextHistory = toolExecutor.executeTools(
                        step, prompt, out.response(), callbackMap, drainPendingPatches, ctx, journal
                );
                if (ctx.isCancelled()) {
                    return journal.cancel(step, "during_tools", safeGet(allPatchesSupplier));
                }

                prompt = new Prompt(nextHistory, chatOptions);
            }
            throw new IllegalStateException("Unreachable: loop always returns when step == safeMaxSteps");
        } catch (RuntimeException ex) {
            if (ctx.isCancelled()) {
                return journal.cancel(step, "client_disconnected", safeGet(allPatchesSupplier));
            }
            journal.fail(step, ex);
            throw ex;
        }
    }

    private static List<ScenePatch> safeGet(Supplier<List<ScenePatch>> supplier) {
        return supplier != null ? supplier.get() : List.of();
    }

    /** 到达步数上限时：撤掉工具定义并追加收尾提示，强制模型用中文总结已完成操作 */
    private Prompt buildFinalWrapUpPrompt(Prompt currentPrompt) {
        List<Message> wrapUpMessages = new ArrayList<>(currentPrompt.getInstructions());
        wrapUpMessages.add(new UserMessage("已到达最大执行步数上限，请停止调用任何工具，直接用简洁中文总结当前已完成的操作与结果。"));
        ToolCallingChatOptions noToolOptions = ToolCallingChatOptions.builder()
                .internalToolExecutionEnabled(false)
                .build();
        return new Prompt(wrapUpMessages, noToolOptions);
    }
}
