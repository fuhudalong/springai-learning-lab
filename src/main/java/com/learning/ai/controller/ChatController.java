package com.learning.ai.controller;

import com.learning.ai.model.ChatRequest;
import com.learning.ai.model.StudyPlan;
import com.learning.ai.rag.RagPlaceholderService;
import com.learning.ai.service.ChatService;
import jakarta.validation.Valid;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

/**
 * Spring AI 学习接口入口。
 * 按学习阶段拆分成 4 个递进接口，方便用 curl / Postman / Apifox 逐个验证。
 */
@RestController
@RequestMapping("/api/ai")
public class ChatController {

    private final ChatService chatService;
    private final RagPlaceholderService ragPlaceholderService;

    public ChatController(ChatService chatService, RagPlaceholderService ragPlaceholderService) {
        this.chatService = chatService;
        this.ragPlaceholderService = ragPlaceholderService;
    }

    /**
     * 阶段 1 & 2：同步问答 + 多轮记忆（同一个 sessionId 会记住上下文）
     */
    @PostMapping("/chat")
    public String chat(@Valid @RequestBody ChatRequest request) {
        return chatService.chat(request.effectiveSessionId(), request.message());
    }

    /**
     * 阶段 2 进阶：流式输出（Server-Sent Events 打字机效果）
     */
    @PostMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> streamChat(@Valid @RequestBody ChatRequest request) {
        return chatService.streamChat(request.effectiveSessionId(), request.message());
    }

    /**
     * 阶段 3：结构化输出（直接返回强类型 JSON 对应的 StudyPlan 对象）
     */
    @GetMapping("/plan")
    public StudyPlan generatePlan(
            @RequestParam(defaultValue = "Spring AI RAG") String topic,
            @RequestParam(defaultValue = "Java 后端初中级") String level
    ) {
        return chatService.generateStudyPlan(topic, level);
    }

    /**
     * 阶段 4：Tool Calling（大模型可自动调用 DemoTools 获取当前时间或学习时长建议）
     */
    @PostMapping("/chat/tools")
    public String chatWithTools(@Valid @RequestBody ChatRequest request) {
        return chatService.chatWithTools(request.effectiveSessionId(), request.message());
    }

    /**
     * 阶段 5 预留：RAG 状态检查
     */
    @GetMapping("/rag/status")
    public String ragStatus() {
        return ragPlaceholderService.status();
    }
}
