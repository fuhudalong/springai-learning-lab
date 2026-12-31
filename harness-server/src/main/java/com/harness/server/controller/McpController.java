package com.harness.server.controller;

import com.harness.core.model.mcp.McpResourceReadResult;
import com.harness.mcp.model.McpServerUpsertRequest;
import com.harness.mcp.model.McpServerView;
import com.harness.mcp.service.McpHubService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 通用 MCPHub 管理与资源预览接口（/api/mcp/**）。
 *
 * <p>支持运行期动态增删改 MCP Server、一键重连刷新工具目录、启停开关、以及实时读取只读 Resource。</p>
 */
@RestController
@RequestMapping("/api/mcp")
public class McpController {

    private final McpHubService mcpHubService;

    public McpController(McpHubService mcpHubService) {
        this.mcpHubService = mcpHubService;
    }

    @GetMapping("/servers")
    public List<McpServerView> listServers() {
        return mcpHubService.listServers();
    }

    @PostMapping("/servers")
    public ResponseEntity<?> upsertServer(@RequestBody McpServerUpsertRequest request) {
        try {
            McpServerView saved = mcpHubService.upsertServer(request);
            return ResponseEntity.ok(Map.of(
                    "server", saved,
                    "servers", mcpHubService.listServers()
            ));
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(Map.of("error", ex.getMessage()));
        }
    }

    @PostMapping("/servers/{id}/reconnect")
    public ResponseEntity<?> reconnect(@PathVariable String id) {
        try {
            McpServerView updated = mcpHubService.reconnect(id);
            return ResponseEntity.ok(Map.of(
                    "server", updated,
                    "servers", mcpHubService.listServers()
            ));
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(Map.of("error", ex.getMessage()));
        }
    }

    @PostMapping("/servers/{id}/toggle")
    public ResponseEntity<?> toggle(@PathVariable String id) {
        try {
            McpServerView updated = mcpHubService.toggleEnabled(id);
            return ResponseEntity.ok(Map.of(
                    "server", updated,
                    "servers", mcpHubService.listServers()
            ));
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(Map.of("error", ex.getMessage()));
        }
    }

    @DeleteMapping("/servers/{id}")
    public ResponseEntity<?> delete(@PathVariable String id) {
        boolean deleted = mcpHubService.deleteServer(id);
        if (!deleted) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(Map.of("servers", mcpHubService.listServers()));
    }

    @GetMapping("/servers/{id}/resources/read")
    public ResponseEntity<?> readResource(
            @PathVariable String id,
            @RequestParam("uri") String uri
    ) {
        return mcpHubService.readResource(id, uri)
                .<ResponseEntity<?>>map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.status(404).body(Map.of(
                        "error", "无法读取资源 [" + uri + "]，请确认 MCP 服务器 [" + id + "] 已连接且 URI 有效。"
                )));
    }
}
