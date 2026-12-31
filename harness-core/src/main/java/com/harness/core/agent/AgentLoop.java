package com.harness.core.agent;

import com.harness.core.context.ContextProjector;
import com.harness.core.model.AgentEvent;
import com.harness.core.model.AgentRunResult;
import com.harness.core.model.tool.RegisteredToolView;
import com.harness.core.model.llm.ResolvedModel;
import com.harness.core.spi.HistoryStore;
import com.harness.core.spi.ModelProvider;
import com.harness.core.spi.ToolApproval;
import com.harness.core.spi.ToolRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * 纯通用显式 Agent 循环引擎（对标 ba/core/runtime/loop.py，基于自研 {@link ToolRegistry} 驱动工具执行）。
 *
 * <h3>设计铁律（ArchUnit 守门）</h3>
 * <ul>
 *   <li><b>零业务 Prompt</b>：不知道任何垂直领域场景，角色策略全部由外部传入 {@link AgentProfile}；</li>
 *   <li><b>零 @Tool 注解绑定</b>：工具 Schema 透传、双命名空间路由、权限审批与执行 100% 走自研 {@link ToolRegistry}；</li>
 *   <li><b>唯一循环</b>：主智能体与任意子智能体平级复用本引擎。</li>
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

    public AgentRunResult execute(
            AgentProfile profile,
            String sessionId,
            String runId,
            List<Message> initialMessages,
            ToolRegistry toolRegistry,
            JournalMode journalMode,
            BooleanSupplier isCancelled,
            Consumer<AgentEvent> eventSink
    ) {
        return execute(
                profile,
                sessionId,
                runId,
                initialMessages,
                toolRegistry,
                ToolApproval.allowAll(),
                journalMode,
                isCancelled,
                eventSink
        );
    }

    /**
     * 执行一次完整的显式 {@code while (step < maxSteps)} 推理与工具调用循环。
     */
    public AgentRunResult execute(
            AgentProfile profile,
            String sessionId,
            String runId,
            List<Message> initialMessages,
            ToolRegistry toolRegistry,
            ToolApproval toolApproval,
            JournalMode journalMode,
            BooleanSupplier isCancelled,
            Consumer<AgentEvent> eventSink
    ) {
        int safeMaxSteps = Math.max(1, Math.min(profile.maxSteps(), 12));
        RunContext ctx = new RunContext(sessionId, runId, profile.name(), safeMaxSteps, isCancelled, eventSink);
        RunJournal journal = new RunJournal(historyStore, ctx, journalMode);

        ToolCallingChatOptions chatOptions = ToolCallingChatOptions.builder()
                .toolCallbacks(ToolSchemaBridge.toSchemaOnlyCallbacks(toolRegistry))
                .internalToolExecutionEnabled(false)
                .build();

        Prompt prompt = new Prompt(initialMessages, chatOptions);
        int step = 0;
        String resolvedModelName = "unknown";

        try {
            ResolvedModel resolved = modelProvider.resolve(
                    profile.modelEndpointId(), profile.modelRole(), profile.thinkingLevel()
            );
            resolvedModelName = resolved.modelName();
            ChatModel chatModel = resolved.chatModel();

            List<String> exposedTools = toolRegistry != null
                    ? toolRegistry.listRegisteredTools().stream().map(RegisteredToolView::llmName).toList()
                    : List.of();
            List<String> providers = toolRegistry != null ? toolRegistry.providerNames() : List.of();

            log.info("[Loop:{}] session={} runId={} model={} ({}) thinking={} providers={} tools={} maxSteps={} mode={}",
                    profile.name(), sessionId, runId, resolved.endpointId(), resolved.modelName(),
                    profile.thinkingLevel() != null ? profile.thinkingLevel() : "default",
                    providers, exposedTools, safeMaxSteps, journalMode);

            while (step < safeMaxSteps) {
                if (ctx.isCancelled()) {
                    return journal.cancel(step, "before_step", resolvedModelName);
                }
                step++;
                boolean isFinalStep = (step == safeMaxSteps);
                journal.emitStepStart(step);

                Prompt basePrompt = isFinalStep ? buildFinalWrapUpPrompt(prompt) : prompt;
                List<Message> foldedInstructions = contextProjector.foldStaleToolOutputs(
                        basePrompt.getInstructions(), KEEP_RECENT_TOOL_TURNS_IN_LOOP
                );
                Prompt requestPrompt = (foldedInstructions == basePrompt.getInstructions())
                        ? basePrompt
                        : new Prompt(foldedInstructions, basePrompt.getOptions());

                ModelStepStreamer.StepOutput out = stepStreamer.streamStep(chatModel, requestPrompt, step, ctx);
                if (ctx.isCancelled() || out.response() == null) {
                    return journal.cancel(step, "during_llm_stream", resolvedModelName);
                }

                log.info("[Loop:{}] session={} runId={} step={}/{} model={} firstTokenMs={} llmLatencyMs={} tokens(in={}, out={}, total={}, cached={})",
                        profile.name(), sessionId, runId, step, safeMaxSteps, resolved.modelName(),
                        out.firstTokenMs(), out.llmLatencyMs(), out.promptTokens(), out.completionTokens(), out.totalTokens(), out.cachedTokens());

                journal.recordStepMetrics(step, resolved, out);

                if (isFinalStep || !out.hasToolCalls()) {
                    journal.recordThinking(step, out.reasoningText(), out.llmLatencyMs(), false);
                    return journal.complete(step, resolved, out);
                }

                journal.recordThinking(step, out.combinedThought(), out.llmLatencyMs(), true);
                if (ctx.isCancelled()) {
                    return journal.cancel(step, "before_tools", resolvedModelName);
                }

                List<Message> nextHistory = toolExecutor.executeTools(
                        step, prompt, out.response(), resolved, toolRegistry, toolApproval, ctx, journal
                );
                if (ctx.isCancelled()) {
                    return journal.cancel(step, "during_tools", resolvedModelName);
                }

                prompt = new Prompt(nextHistory, chatOptions);
            }
            throw new IllegalStateException("Unreachable: loop always returns when step == safeMaxSteps");
        } catch (RuntimeException ex) {
            if (ctx.isCancelled()) {
                return journal.cancel(step, "client_disconnected", resolvedModelName);
            }
            journal.fail(step, ex);
            throw ex;
        }
    }

    private Prompt buildFinalWrapUpPrompt(Prompt currentPrompt) {
        List<Message> wrapUpMessages = new ArrayList<>(currentPrompt.getInstructions());
        wrapUpMessages.add(new UserMessage("已到达最大执行步数上限，请停止调用任何工具，直接用简洁中文总结当前已完成的操作与结果。"));
        ToolCallingChatOptions noToolOptions = ToolCallingChatOptions.builder()
                .internalToolExecutionEnabled(false)
                .build();
        return new Prompt(wrapUpMessages, noToolOptions);
    }
}
