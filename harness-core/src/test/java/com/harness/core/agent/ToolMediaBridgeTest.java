package com.harness.core.agent;

import com.harness.core.model.AgentEvent;
import com.harness.core.model.llm.ResolvedModel;
import com.harness.core.model.tool.ToolResult;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ToolMediaBridgeTest {

    private static final String SAMPLE_PNG_B64 = Base64.getEncoder().encodeToString(new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47});

    @Test
    void nativeVisionModelShouldReceiveMediaDirectlyAndEmitToolMediaEvent() {
        List<AgentEvent> emitted = new ArrayList<>();
        RunContext ctx = new RunContext("s1", "r1", "main", 6, () -> false, emitted::add);
        ToolMediaBridge bridge = new ToolMediaBridge();
        ResolvedModel nativeVision = new ResolvedModel("vl-1", "qwen-vl-max", null, true);

        ToolMediaBridge.ProcessedMedia out = bridge.process(
                1,
                "aiforgis__gis_canvas_inspect",
                List.of(new ToolResult.MediaContent("image/png", SAMPLE_PNG_B64, "canvas")),
                nativeVision,
                ctx
        );

        assertEquals(1, out.nativeMediaForNextTurn().size());
        assertTrue(out.appendedToolText().contains("多模态消息"));
        assertTrue(emitted.stream().anyMatch(e -> "tool_media".equals(e.type()) && e.result().contains(SAMPLE_PNG_B64)));

        UserMessage followUp = bridge.buildNativeFollowUpMessage(List.of("aiforgis__gis_canvas_inspect"), out.nativeMediaForNextTurn());
        assertEquals(1, followUp.getMedia().size());
    }

    @Test
    void textOnlyModelShouldPreviewImageAndReturnClearHintWithoutHiddenLlmCall() {
        List<AgentEvent> emitted = new ArrayList<>();
        RunContext ctx = new RunContext("s1", "r1", "main", 6, () -> false, emitted::add);
        ToolMediaBridge bridge = new ToolMediaBridge();
        ResolvedModel textOnly = new ResolvedModel("ds-v3", "deepseek-chat", null, false);

        ToolMediaBridge.ProcessedMedia out = bridge.process(
                1,
                "aiforgis__gis_canvas_inspect",
                List.of(new ToolResult.MediaContent("image/jpeg", SAMPLE_PNG_B64, "canvas")),
                textOnly,
                ctx
        );

        assertTrue(out.nativeMediaForNextTurn().isEmpty());
        assertTrue(out.appendedToolText().contains("不支持视觉"));
        assertTrue(emitted.stream().anyMatch(e -> "tool_media".equals(e.type())));
    }
}
