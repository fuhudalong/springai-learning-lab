package com.harness.core.agent;

import com.harness.core.model.tool.RegisteredToolView;
import com.harness.core.spi.ToolRegistry;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.List;

/**
 * 边缘薄桥接（包级私有，仅 25 行）：将自研 {@link ToolRegistry} 中的 {@code ToolSpec} 包装为
 * 仅供 Spring AI {@code ChatModel} 发送 JSON Schema 的只读 {@link ToolCallback}。
 *
 * <p>由于循环始终开启 {@code internalToolExecutionEnabled(false)}，本桥接绝不执行任何工具逻辑；
 * 全部工具查找、审批、执行与多模态结果封装 100% 由自研 {@link ToolRegistry} 与 {@link ToolStepExecutor} 掌控。
 * 未来剥离 Spring AI {@code ChatModel} 切自研 LLM 网关时，只需直接删除本类即可。</p>
 */
final class ToolSchemaBridge {

    private ToolSchemaBridge() {
    }

    static ToolCallback[] toSchemaOnlyCallbacks(ToolRegistry registry) {
        if (registry == null) {
            return new ToolCallback[0];
        }
        List<RegisteredToolView> tools = registry.listRegisteredTools();
        ToolCallback[] out = new ToolCallback[tools.size()];
        for (int i = 0; i < tools.size(); i++) {
            RegisteredToolView view = tools.get(i);
            ToolDefinition def = DefaultToolDefinition.builder()
                    .name(view.llmName())
                    .description(view.spec().description())
                    .inputSchema(view.spec().inputSchemaJson())
                    .build();
            out[i] = new SchemaOnlyCallback(def);
        }
        return out;
    }

    private record SchemaOnlyCallback(ToolDefinition definition) implements ToolCallback {
        @Override
        public ToolDefinition getToolDefinition() {
            return definition;
        }

        @Override
        public String call(String toolInput) {
            throw new UnsupportedOperationException("工具执行必须由 Harness ToolRegistry 接管，严禁走 Spring AI 默认回调");
        }
    }
}
