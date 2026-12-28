package com.learning.ai.core.tool;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 工具集治理与裁剪器（对标 ba 的 ToolRegistry.subset）。
 *
 * <h3>提供 3 项核心工程护栏</h3>
 * <ol>
 *   <li><b>重名 Fail-Fast</b>：同名工具立刻抛 {@link IllegalStateException}，防止隐式覆盖导致调用错乱；</li>
 *   <li><b>工具数量门禁（&gt;18 告警）</b>：提醒控制单智能体工具规模在模型最佳甜点区（5~18 个）；</li>
 *   <li><b>声明式裁剪</b>：{@link #subset(Set)} 与 {@link #excluding(Set)} 让主/子智能体优雅共享同一工具池。</li>
 * </ol>
 */
public final class Toolset {

    private static final Logger log = LoggerFactory.getLogger(Toolset.class);
    public static final int RECOMMENDED_MAX_TOOLS = 18;

    private final Map<String, ToolCallback> callbacksByName;

    private Toolset(Map<String, ToolCallback> callbacksByName) {
        this.callbacksByName = Map.copyOf(callbacksByName);
    }

    public static Toolset from(List<Object> toolBeans) {
        ToolCallback[] raw = ToolCallbacks.from(toolBeans.toArray());
        Map<String, ToolCallback> unique = new LinkedHashMap<>();
        for (ToolCallback cb : raw) {
            if (cb == null || cb.getToolDefinition() == null) {
                continue;
            }
            String name = cb.getToolDefinition().name();
            if (unique.containsKey(name)) {
                throw new IllegalStateException("检测到重名工具 [" + name + "]，请检查工具注册列表！");
            }
            unique.put(name, cb);
        }
        if (unique.size() > RECOMMENDED_MAX_TOOLS) {
            log.warn("[Toolset] 当前工具总数={} 超过建议阈值({})，请考虑合并相似工具或拆分到子智能体：{}",
                    unique.size(), RECOMMENDED_MAX_TOOLS, unique.keySet());
        }
        return new Toolset(unique);
    }

    public ToolCallback[] subset(Set<String> allowedNames) {
        return callbacksByName.entrySet().stream()
                .filter(e -> allowedNames.contains(e.getKey()))
                .map(Map.Entry::getValue)
                .toArray(ToolCallback[]::new);
    }

    public ToolCallback[] excluding(Set<String> excludedNames) {
        return callbacksByName.entrySet().stream()
                .filter(e -> !excludedNames.contains(e.getKey()))
                .map(Map.Entry::getValue)
                .toArray(ToolCallback[]::new);
    }

    public int size() {
        return callbacksByName.size();
    }
}
