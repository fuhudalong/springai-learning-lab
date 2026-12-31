package com.harness.core.agent;

import com.harness.core.context.ContextProjector;
import com.harness.core.model.AgentEvent;
import com.harness.core.model.AgentRunResult;
import com.harness.core.model.HistoryEntry;
import com.harness.core.model.HistoryEventType;
import com.harness.core.model.llm.ModelRole;
import com.harness.core.model.tool.RegisteredToolView;
import com.harness.core.model.llm.ResolvedModel;
import com.harness.core.model.RunStatus;
import com.harness.core.model.tool.ToolCallContext;
import com.harness.core.model.tool.ToolResult;
import com.harness.core.model.tool.ToolSpec;
import com.harness.core.spi.HistoryStore;
import com.harness.core.spi.ModelProvider;
import com.harness.core.spi.ToolProvider;
import com.harness.core.spi.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.content.Media;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.util.MimeTypeUtils;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 端到端确定性回放测试：验证 AgentLoop → ToolStepExecutor → ToolMediaBridge → 多模态续步推理
 * 以及循环内早期图像自动折叠释放逻辑。
 */
class AgentLoopMultimodalIntegrationTest {

    private static final String PNG_B64 = Base64.getEncoder().encodeToString(new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47});

    @Test
    void nativeVisionLoopShouldReceiveScreenshotInStep2AndProduceFinalReply() {
        List<Prompt> seenPrompts = new ArrayList<>();
        AtomicInteger callIdx = new AtomicInteger(0);

        ChatModel fakeVisionModel = new ChatModel() {
            @Override
            public ChatResponse call(Prompt prompt) {
                return stepResponse(prompt);
            }

            @Override
            public Flux<ChatResponse> stream(Prompt prompt) {
                return Flux.just(stepResponse(prompt));
            }

            private ChatResponse stepResponse(Prompt prompt) {
                seenPrompts.add(prompt);
                if (callIdx.getAndIncrement() == 0) {
                    AssistantMessage toolCallMsg = AssistantMessage.builder()
                            .content("")
                            .toolCalls(List.of(new AssistantMessage.ToolCall(
                                    "call-1", "function", "aiforgis__gis_canvas_inspect", "{\"mode\":\"screenshot\"}"
                            )))
                            .build();
                    return new ChatResponse(List.of(new Generation(toolCallMsg)));
                }
                return new ChatResponse(List.of(new Generation(new AssistantMessage("已查看实拍截图，画面构图清晰。"))));
            }
        };

        ModelProvider modelProvider = role -> new ResolvedModel("vl-main", "qwen-vl", fakeVisionModel, true);
        HistoryStore historyStore = new HistoryStore() {
            private long seq = 0;

            @Override
            public long appendEvent(String sessionId, String runId, RunStatus runStatus, HistoryEventType eventType, String content, Map<String, Object> payload) {
                return ++seq;
            }

            @Override
            public List<HistoryEntry> loadHistory(String sessionId) {
                return List.of();
            }
        };

        ToolRegistry registry = new SingleToolRegistry();
        AgentLoop loop = new AgentLoop(modelProvider, historyStore, new ContextProjector());
        List<AgentEvent> events = new ArrayList<>();

        AgentRunResult result = loop.execute(
                new AgentProfile("main", ModelRole.SMART, "你是助手", 6, null, null),
                "s-mm",
                "run-mm",
                List.of(new UserMessage("帮我截屏看看三维地球")),
                registry,
                JournalMode.FULL,
                () -> false,
                events::add
        );

        assertEquals(2, result.stepsUsed());
        assertTrue(result.reply().contains("实拍截图"));
        assertEquals(2, seenPrompts.size());

        // 第 2 步发给视觉模型的消息末尾必须是带 1 张图片的多模态 UserMessage
        List<Message> step2Messages = seenPrompts.get(1).getInstructions();
        Message tail = step2Messages.get(step2Messages.size() - 1);
        assertInstanceOf(UserMessage.class, tail);
        assertEquals(1, ((UserMessage) tail).getMedia().size());
        assertTrue(events.stream().anyMatch(e -> "tool_media".equals(e.type())));
    }

    @Test
    void foldStaleToolOutputsShouldStripMediaFromStaleToolStepsWhileKeepingLatestImage() {
        ContextProjector projector = new ContextProjector();
        Media img = new Media(MimeTypeUtils.IMAGE_PNG, new ByteArrayResource(new byte[]{1, 2, 3}));

        List<Message> history = List.of(
                new UserMessage("开始"),
                ToolResponseMessage.builder().responses(List.of(new ToolResponseMessage.ToolResponse("1", "t", "ok1"))).build(),
                UserMessage.builder().text("旧图1").media(img).build(),
                ToolResponseMessage.builder().responses(List.of(new ToolResponseMessage.ToolResponse("2", "t", "ok2"))).build(),
                ToolResponseMessage.builder().responses(List.of(new ToolResponseMessage.ToolResponse("3", "t", "ok3"))).build(),
                UserMessage.builder().text("最新图").media(img).build()
        );

        List<Message> folded = projector.foldStaleToolOutputs(history, 2);
        UserMessage staleImgMsg = (UserMessage) folded.get(2);
        UserMessage latestImgMsg = (UserMessage) folded.get(5);

        assertTrue(staleImgMsg.getMedia().isEmpty(), "超过 2 步的早期图像应自动折叠释放");
        assertTrue(staleImgMsg.getText().contains("自动折叠释放"));
        assertEquals(1, latestImgMsg.getMedia().size(), "最新一步的图像必须完整保留");
    }

    private static final class SingleToolRegistry implements ToolRegistry {
        private final ToolSpec spec = ToolSpec.of("gis_canvas_inspect", "截屏", "获取画面截图", ToolSpec.EMPTY_OBJECT_SCHEMA);

        @Override
        public void register(ToolProvider provider) {
        }

        @Override
        public void unregister(String providerName) {
        }

        @Override
        public List<RegisteredToolView> listRegisteredTools() {
            return List.of(new RegisteredToolView(
                    "aiforgis:gis_canvas_inspect", "aiforgis__gis_canvas_inspect", "aiforgis", "gis_canvas_inspect", false, spec
            ));
        }

        @Override
        public List<String> providerNames() {
            return List.of("aiforgis");
        }

        @Override
        public Optional<String> resolveFromLlm(String llmToolName) {
            return "aiforgis__gis_canvas_inspect".equals(llmToolName)
                    ? Optional.of("aiforgis:gis_canvas_inspect")
                    : Optional.empty();
        }

        @Override
        public ToolResult callByLlmName(String llmToolName, Map<String, Object> arguments, ToolCallContext context) {
            return callByRuntimeName("aiforgis:gis_canvas_inspect", arguments, context);
        }

        @Override
        public ToolResult callByRuntimeName(String runtimeName, Map<String, Object> arguments, ToolCallContext context) {
            return ToolResult.withMedia("已截屏", List.of(new ToolResult.MediaContent("image/png", PNG_B64, "canvas")));
        }

        @Override
        public ToolRegistry subset(Set<String> includeProviders, Set<String> excludeTools) {
            return this;
        }
    }
}
