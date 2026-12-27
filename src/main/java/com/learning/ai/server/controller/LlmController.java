package com.learning.ai.server.controller;

import com.learning.ai.host.llm.ModelEndpointUpsertRequest;
import com.learning.ai.host.llm.ModelEndpointView;
import com.learning.ai.host.llm.ModelProbeResult;
import com.learning.ai.host.llm.ModelRouter;

import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 模型路由配置与测速接口（供前端「模型」Tab 调用）。
 */
@RestController
@RequestMapping("/api/llm")
public class LlmController {

    private final ModelRouter modelRouter;

    public LlmController(ModelRouter modelRouter) {
        this.modelRouter = modelRouter;
    }

    @GetMapping("/models")
    public List<ModelEndpointView> listModels() {
        return modelRouter.listAllViews();
    }

    @PostMapping("/models")
    public ResponseEntity<?> upsertModel(@Valid @RequestBody ModelEndpointUpsertRequest request) {
        try {
            modelRouter.upsert(request);
            return ResponseEntity.ok(modelRouter.listAllViews());
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(Map.of("message", ex.getMessage()));
        }
    }

    @PostMapping("/models/{id}/default")
    public ResponseEntity<List<ModelEndpointView>> setDefault(@PathVariable String id) {
        if (!modelRouter.setDefault(id)) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(modelRouter.listAllViews());
    }

    @PostMapping("/models/{id}/toggle")
    public ResponseEntity<List<ModelEndpointView>> toggleEnabled(@PathVariable String id) {
        if (!modelRouter.toggleEnabled(id)) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(modelRouter.listAllViews());
    }

    @DeleteMapping("/models/{id}")
    public ResponseEntity<?> deleteModel(@PathVariable String id) {
        String status = modelRouter.deleteEndpoint(id);
        if ("NOT_FOUND".equals(status)) {
            return ResponseEntity.notFound().build();
        }
        if (!"OK".equals(status)) {
            return ResponseEntity.badRequest().body(Map.of("message", status));
        }
        return ResponseEntity.ok(modelRouter.listAllViews());
    }

    @PostMapping("/models/{id}/test")
    public ModelProbeResult testModel(@PathVariable String id) {
        return modelRouter.probe(id);
    }
}
