package com.harness.core.agent;

import com.harness.core.model.AgentEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.MessageAggregator;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.Disposable;

import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 单步流式模型调用器（包级私有，专门负责跟 Spring AI 的流式 Flux、标签切分、耗时与 Token 统计打交道）。
 *
 * 把这一层抽出来之后，主循环 {@link AgentLoop} 再也不用看到 {@code AtomicReference}、
 * {@code MessageAggregator} 和 {@code ThinkTagSplitter} 等底层流处理细节。
 */
final class ModelStepStreamer {

    private static final Logger log = LoggerFactory.getLogger(ModelStepStreamer.class);

    /**
     * 单步大模型流式推理完成后的结构化结果包。
     */
    record StepOutput(
            ChatResponse response,
            String reasoningText,
            String contentText,
            long firstTokenMs,
            long llmLatencyMs,
            int promptTokens,
            int completionTokens,
            int totalTokens,
            int cachedTokens
    ) {
        boolean hasToolCalls() {
            return response != null && response.hasToolCalls();
        }

        /** 合并本步的原生深度思考与调工具前的行动说明 */
        String combinedThought() {
            String r = reasoningText != null ? reasoningText.trim() : "";
            String c = contentText != null ? contentText.trim() : "";
            if (!r.isEmpty() && !c.isEmpty()) {
                return r + "\n\n【行动决策】" + c;
            }
            return !r.isEmpty() ? r : c;
        }

        /** 提取干净的最终回答正文（兜底防空） */
        String finalReplyText() {
            String text = contentText != null ? contentText.trim() : "";
            if (text.isEmpty() && response != null
                    && response.getResult() != null
                    && response.getResult().getOutput() != null
                    && response.getResult().getOutput().getText() != null) {
                text = response.getResult().getOutput().getText().trim();
            }
            return text.isEmpty() ? "已完成操作。" : text;
        }
    }

    /**
     * 执行单步流式调用：
     * 1. 实时把思考碎片（thinking_delta）和正文碎片（text_delta）推给前端；
     * 2. 流结束时用 MessageAggregator 拼出完整的 ChatResponse（含合并好的 toolCalls）；
     * 3. 统计首字延迟（firstTokenMs）、总延迟（llmLatencyMs）和 Token 消耗。
     */
    StepOutput streamStep(ChatModel chatModel, Prompt requestPrompt, int step, RunContext ctx) {
        long startNs = System.nanoTime();
        // 单格数字盒：记录收到第 1 个字花了几毫秒（-1 表示尚未收到）
        AtomicLong firstTokenMs = new AtomicLong(-1L);
        // 单格对象盒：接住流结束时 MessageAggregator 拼好的完整 ChatResponse
        AtomicReference<ChatResponse> aggregatedBox = new AtomicReference<>();

        StringBuilder reasoningBuf = new StringBuilder();
        StringBuilder contentBuf = new StringBuilder();

        ThinkTagSplitter tagSplitter = new ThinkTagSplitter(
                thinkChunk -> {
                    reasoningBuf.append(thinkChunk);
                    ctx.emit(AgentEvent.thinkingDelta(step, ctx.maxSteps(), thinkChunk));
                },
                textChunk -> {
                    contentBuf.append(textChunk);
                    ctx.emit(AgentEvent.textDelta(step, ctx.maxSteps(), textChunk));
                }
        );

        // 注意避坑 1：MessageAggregator 用 Map.putAll 合并 metadata，最后一个空 chunk 会覆盖掉 reasoningContent，
        // 所以必须在流式回调里逐片把 reasoningContent 累加到 reasoningBuf 中。
        // 注意避坑 2：Spring AI 1.1.2 的 OpenAiStreamFunctionCallingHelper 在模型单分片并发返回 >1 个 tool_call 时
        // 会抛 IllegalStateException("Currently only one tool call is supported per message!")；
        // 仅在精准命中该异常时降级本步同步 chatModel.call()，绝不再误吞 401/429/500/超时异常！
        // 注意避坑 3：改用 subscribe + Disposable + 100ms 轮询取消信号，即使上游静默卡死不吐字也能立刻切断连接。
        ChatResponse response = null;
        try {
            CountDownLatch done = new CountDownLatch(1);
            AtomicReference<Throwable> streamError = new AtomicReference<>();

            Disposable subscription = new MessageAggregator()
                    .aggregate(chatModel.stream(requestPrompt), aggregatedBox::set)
                    .subscribe(
                            chunk -> {
                                if (ctx.isCancelled()) {
                                    return;
                                }
                                if (chunk == null || chunk.getResult() == null || chunk.getResult().getOutput() == null) {
                                    return;
                                }
                                AssistantMessage out = chunk.getResult().getOutput();

                                Object rcObj = out.getMetadata() != null ? out.getMetadata().get("reasoningContent") : null;
                                String rc = rcObj != null ? rcObj.toString() : "";
                                if (!rc.isEmpty()) {
                                    markFirstToken(startNs, firstTokenMs);
                                    reasoningBuf.append(rc);
                                    ctx.emit(AgentEvent.thinkingDelta(step, ctx.maxSteps(), rc));
                                }

                                String textDelta = out.getText();
                                if (textDelta != null && !textDelta.isEmpty()) {
                                    markFirstToken(startNs, firstTokenMs);
                                    tagSplitter.accept(textDelta);
                                }
                            },
                            err -> {
                                streamError.set(err);
                                done.countDown();
                            },
                            done::countDown
                    );

            while (!done.await(100, TimeUnit.MILLISECONDS)) {
                if (ctx.isCancelled()) {
                    subscription.dispose();
                    break;
                }
            }
            if (!ctx.isCancelled()) {
                Throwable err = streamError.get();
                if (err != null) {
                    throw (err instanceof RuntimeException re) ? re : new RuntimeException(err);
                }
                tagSplitter.flush();
                response = aggregatedBox.get();
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException streamEx) {
            if (ctx.isCancelled() || !isMultiToolStreamLimitation(streamEx)) {
                throw streamEx;
            }
            log.warn("[Streamer] session={} runId={} step={} 精准命中 Spring AI 1.1.2 单分片多工具限制 ({})，降级为同步 call()",
                    ctx.sessionId(), ctx.runId(), step, streamEx.getMessage());
            reasoningBuf.setLength(0);
            contentBuf.setLength(0);
            response = chatModel.call(requestPrompt);
            if (response != null && response.getResult() != null && response.getResult().getOutput() != null) {
                AssistantMessage out = response.getResult().getOutput();
                Object rcObj = out.getMetadata() != null ? out.getMetadata().get("reasoningContent") : null;
                if (rcObj != null && !rcObj.toString().isEmpty()) {
                    reasoningBuf.append(rcObj);
                }
                if (out.getText() != null && !out.getText().isEmpty()) {
                    ThinkTagSplitter fallbackSplitter = new ThinkTagSplitter(reasoningBuf::append, contentBuf::append);
                    fallbackSplitter.accept(out.getText());
                    fallbackSplitter.flush();
                }
            }
        }

        long totalMs = (System.nanoTime() - startNs) / 1_000_000L;
        long ttft = firstTokenMs.get() >= 0 ? firstTokenMs.get() : totalMs;

        Usage usage = (response != null && response.getMetadata() != null)
                ? response.getMetadata().getUsage()
                : null;
        int promptTokens = usage != null && usage.getPromptTokens() != null ? usage.getPromptTokens() : 0;
        int completionTokens = usage != null && usage.getCompletionTokens() != null ? usage.getCompletionTokens() : 0;
        int totalTokens = usage != null && usage.getTotalTokens() != null ? usage.getTotalTokens() : 0;
        int cachedTokens = extractCachedTokens(usage);

        return new StepOutput(
                response,
                reasoningBuf.toString(),
                contentBuf.toString(),
                ttft,
                totalMs,
                promptTokens,
                completionTokens,
                totalTokens,
                cachedTokens
        );
    }

    /**
     * 从底层供应商原生 Usage 结构中提取 Prompt Cache 命中 Token 数（兼容 OpenAI prompt_tokens_details.cached_tokens 与 Anthropic/DeepSeek 字段）。
     */
    private static int extractCachedTokens(Usage usage) {
        if (usage == null) {
            return 0;
        }
        Object nativeUsage = usage.getNativeUsage();
        if (nativeUsage == null) {
            return 0;
        }
        if (nativeUsage instanceof Map<?, ?> map) {
            Object details = map.get("prompt_tokens_details");
            if (details instanceof Map<?, ?> dMap && dMap.get("cached_tokens") instanceof Number n) {
                return n.intValue();
            }
            if (map.get("prompt_cache_hit_tokens") instanceof Number n) {
                return n.intValue();
            }
            if (map.get("cache_read_input_tokens") instanceof Number n) {
                return n.intValue();
            }
            return 0;
        }
        // Spring AI OpenAiApi.Usage 为强类型 record，使用轻量反射提取 promptTokensDetails().cachedTokens()
        try {
            Object details = nativeUsage.getClass().getMethod("promptTokensDetails").invoke(nativeUsage);
            if (details != null) {
                Object cached = details.getClass().getMethod("cachedTokens").invoke(details);
                if (cached instanceof Number n) {
                    return n.intValue();
                }
            }
        } catch (Exception ignored) {
            // 供应商不支持 promptTokensDetails 时安全回退为 0
        }
        return 0;
    }

    private static boolean isMultiToolStreamLimitation(Throwable ex) {
        Throwable cur = ex;
        while (cur != null) {
            String msg = cur.getMessage();
            if (cur instanceof IllegalStateException && msg != null
                    && (msg.contains("only one tool call") || msg.contains("tool call is supported"))) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    private void markFirstToken(long startNs, AtomicLong firstTokenMs) {
        if (firstTokenMs.get() < 0) {
            firstTokenMs.compareAndSet(-1L, (System.nanoTime() - startNs) / 1_000_000L);
        }
    }
}
