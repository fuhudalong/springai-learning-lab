package com.harness.core.model;

/**
 * 强类型外部上下文引用（统一替代散落的 kbIds / sceneId / filePaths 与弱类型 metadata Map）。
 *
 * <p>无论是用户在前端 {@code @} 选中的知识库、挂载的外部 MCP Resource（如 aiforgis 场景摘要），
 * 还是引用的沙盒工作区文件，一律通过本结构流经运行时并路由至对应的 {@link com.harness.core.spi.ContextProvider}。</p>
 *
 * @param kind   引用类别，标准内置值：{@link #KIND_KB}、{@link #KIND_MCP_RESOURCE}、{@link #KIND_WORKSPACE_FILE}
 * @param target 资源标识（知识库 ID 或名称、MCP Resource URI、工作区相对路径等）
 * @param label  可选可读展示标签
 */
public record ContextRef(
        String kind,
        String target,
        String label
) {
    public static final String KIND_KB = "kb";
    public static final String KIND_MCP_RESOURCE = "mcp_resource";
    public static final String KIND_WORKSPACE_FILE = "workspace_file";

    public ContextRef {
        if (kind == null || kind.isBlank()) {
            throw new IllegalArgumentException("ContextRef.kind 不能为空");
        }
        if (target == null || target.isBlank()) {
            throw new IllegalArgumentException("ContextRef.target 不能为空");
        }
        kind = kind.trim().toLowerCase();
        target = target.trim();
        label = (label == null || label.isBlank()) ? target : label.trim();
    }

    public static ContextRef of(String kind, String target) {
        return new ContextRef(kind, target, null);
    }

    public static ContextRef kb(String idOrName) {
        return new ContextRef(KIND_KB, idOrName, null);
    }

    public static ContextRef mcpResource(String uri, String label) {
        return new ContextRef(KIND_MCP_RESOURCE, uri, label);
    }

    public static ContextRef workspaceFile(String relativePath) {
        return new ContextRef(KIND_WORKSPACE_FILE, relativePath, null);
    }
}
