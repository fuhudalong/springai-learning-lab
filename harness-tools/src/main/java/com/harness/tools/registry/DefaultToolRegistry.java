package com.harness.tools.registry;

import com.harness.core.model.tool.RegisteredToolView;
import com.harness.core.model.tool.ToolCallContext;
import com.harness.core.model.tool.ToolResult;
import com.harness.core.model.tool.ToolSpec;
import com.harness.core.spi.ToolProvider;
import com.harness.core.spi.ToolRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * 自研统一工具注册表（对标 ba/host/tool_host/registry.py ToolRegistry，承担 MCPHub 动态聚合与并发安全路由）。
 *
 * <h3>核心能力</h3>
 * <ol>
 *   <li><b>启动自动装配 + 运行期热插拔</b>：自动收集 Spring 容器内全部 {@link ToolProvider} Bean，
 *       同时支持运行期 {@link #register} / {@link #unregister} / {@link #replace} 动态挂载或断开外部 MCP Server；</li>
 *   <li><b>双层命名空间防撞名</b>：内部 {@code provider:local}、外部 MCP 对模型暴露 {@code provider__local}（必要时自动追加后缀）；</li>
 *   <li><b>数量门禁告警</b>：总工具数超过 {@value #RECOMMENDED_MAX_TOOLS} 时告警提示收口或拆分至子智能体；</li>
 *   <li><b>只读子集裁剪</b>：{@link #subset} 返回独立快照子视图，天然支撑多角色 / 子智能体最小权限控制。</li>
 * </ol>
 */
@Component
public class DefaultToolRegistry implements ToolRegistry {

    private static final Logger log = LoggerFactory.getLogger(DefaultToolRegistry.class);

    public static final int RECOMMENDED_MAX_TOOLS = 18;

    private record RegisteredEntry(
            RegisteredToolView view,
            ToolProvider provider
    ) {
    }

    private final ReadWriteLock lock = new ReentrantReadWriteLock();
    private final Map<String, ToolProvider> providers = new LinkedHashMap<>();
    private final Map<String, List<RegisteredEntry>> providerEntries = new LinkedHashMap<>();
    private final Map<String, RegisteredEntry> byRuntimeName = new LinkedHashMap<>();
    private final Map<String, String> llmToRuntime = new LinkedHashMap<>();

    public DefaultToolRegistry() {
        this(List.of());
    }

    @Autowired
    public DefaultToolRegistry(List<ToolProvider> initialProviders) {
        if (initialProviders != null) {
            for (ToolProvider provider : initialProviders) {
                if (provider != null) {
                    register(provider);
                }
            }
        }
    }

    @Override
    public void register(ToolProvider provider) {
        if (provider == null || provider.name() == null || provider.name().isBlank()) {
            throw new IllegalArgumentException("ToolProvider 及 provider.name() 不能为空");
        }
        String providerName = provider.name().trim();
        lock.writeLock().lock();
        try {
            if (providers.containsKey(providerName)) {
                throw new ToolConflictException("工具提供方 [" + providerName + "] 已注册，如需热更新请先注销或使用 replace()");
            }
            registerUnlocked(providerName, provider);
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * 原子热替换指定提供方（典型场景：外部 MCP Server 工具列表变更后重新同步）。
     */
    public void replace(ToolProvider provider) {
        if (provider == null || provider.name() == null || provider.name().isBlank()) {
            throw new IllegalArgumentException("ToolProvider 及 provider.name() 不能为空");
        }
        String providerName = provider.name().trim();
        lock.writeLock().lock();
        try {
            unregisterUnlocked(providerName);
            registerUnlocked(providerName, provider);
        } finally {
            lock.writeLock().unlock();
        }
    }

    @Override
    public void unregister(String providerName) {
        if (providerName == null || providerName.isBlank()) {
            return;
        }
        lock.writeLock().lock();
        try {
            unregisterUnlocked(providerName.trim());
        } finally {
            lock.writeLock().unlock();
        }
    }

    @Override
    public List<RegisteredToolView> listRegisteredTools() {
        lock.readLock().lock();
        try {
            List<RegisteredToolView> views = new ArrayList<>(byRuntimeName.size());
            for (RegisteredEntry entry : byRuntimeName.values()) {
                views.add(entry.view());
            }
            return List.copyOf(views);
        } finally {
            lock.readLock().unlock();
        }
    }

    @Override
    public List<String> providerNames() {
        lock.readLock().lock();
        try {
            return List.copyOf(providers.keySet());
        } finally {
            lock.readLock().unlock();
        }
    }

    @Override
    public Optional<String> resolveFromLlm(String llmToolName) {
        if (llmToolName == null || llmToolName.isBlank()) {
            return Optional.empty();
        }
        lock.readLock().lock();
        try {
            return Optional.ofNullable(llmToRuntime.get(llmToolName.trim()));
        } finally {
            lock.readLock().unlock();
        }
    }

    @Override
    public ToolResult callByLlmName(String llmToolName, Map<String, Object> arguments, ToolCallContext context) {
        String safeLlmName = llmToolName != null ? llmToolName.trim() : "";
        Optional<String> runtimeName = resolveFromLlm(safeLlmName);
        if (runtimeName.isEmpty()) {
            return ToolResult.error("未知工具 [" + safeLlmName + "]，请从当前可用工具列表中选择正确的工具名重新调用。");
        }
        return callByRuntimeName(runtimeName.get(), arguments, context);
    }

    @Override
    public ToolResult callByRuntimeName(String runtimeName, Map<String, Object> arguments, ToolCallContext context) {
        RegisteredEntry entry;
        lock.readLock().lock();
        try {
            entry = byRuntimeName.get(runtimeName);
        } finally {
            lock.readLock().unlock();
        }
        if (entry == null) {
            return ToolResult.error("未找到运行时工具 [" + runtimeName + "]。");
        }
        Map<String, Object> safeArgs = arguments != null ? arguments : Map.of();
        ToolResult result = entry.provider().callTool(entry.view().localName(), safeArgs, context);
        return result != null ? result : ToolResult.ok("");
    }

    @Override
    public ToolRegistry subset(Set<String> includeProviders, Set<String> excludeTools) {
        Set<String> excluded = excludeTools != null ? excludeTools : Set.of();
        boolean filterByProvider = includeProviders != null && !includeProviders.isEmpty();

        DefaultToolRegistry child = new DefaultToolRegistry();
        lock.readLock().lock();
        try {
            for (Map.Entry<String, List<RegisteredEntry>> pe : providerEntries.entrySet()) {
                String providerName = pe.getKey();
                if (filterByProvider && !includeProviders.contains(providerName)) {
                    continue;
                }
                ToolProvider originProvider = providers.get(providerName);
                List<ToolSpec> keptSpecs = new ArrayList<>();
                for (RegisteredEntry e : pe.getValue()) {
                    RegisteredToolView v = e.view();
                    if (excluded.contains(v.runtimeName())
                            || excluded.contains(v.llmName())
                            || excluded.contains(v.localName())) {
                        continue;
                    }
                    keptSpecs.add(v.spec());
                }
                if (!keptSpecs.isEmpty()) {
                    child.register(new SubsetToolProvider(originProvider, keptSpecs));
                }
            }
        } finally {
            lock.readLock().unlock();
        }
        return child;
    }

    private void registerUnlocked(String providerName, ToolProvider provider) {
        List<ToolSpec> specs = provider.listTools();
        if (specs == null) {
            specs = List.of();
        }
        boolean builtin = provider.isBuiltin();

        Set<String> pendingRuntime = new LinkedHashSet<>();
        Set<String> pendingLlm = new LinkedHashSet<>();
        List<RegisteredEntry> newEntries = new ArrayList<>(specs.size());

        for (ToolSpec spec : specs) {
            if (spec == null) {
                continue;
            }
            String localName = ToolNameMapper.normalizeLocalName(providerName, spec.name());
            String runtimeName = ToolNameMapper.toRuntimeName(providerName, localName);
            String llmBase = ToolNameMapper.toLlmBaseName(providerName, localName, builtin);
            String llmName = llmBase;

            // 外部 MCP / 第三方提供方若因字符规整后出现碰撞，自动追加序号防冲突；内置工具则严格 Fail-Fast
            if (!builtin) {
                int suffix = 2;
                while (llmToRuntime.containsKey(llmName) || pendingLlm.contains(llmName)) {
                    llmName = llmBase + "_" + suffix;
                    suffix++;
                }
            }

            if (byRuntimeName.containsKey(runtimeName) || pendingRuntime.contains(runtimeName)) {
                throw new ToolConflictException("检测到重名运行时工具 [" + runtimeName + "]");
            }
            if (llmToRuntime.containsKey(llmName) || pendingLlm.contains(llmName)) {
                throw new ToolConflictException("检测到重名大模型工具 [" + llmName + "]（来自提供方 " + providerName + "）");
            }

            pendingRuntime.add(runtimeName);
            pendingLlm.add(llmName);
            RegisteredToolView view = new RegisteredToolView(runtimeName, llmName, providerName, localName, builtin, spec);
            newEntries.add(new RegisteredEntry(view, provider));
        }

        providers.put(providerName, provider);
        providerEntries.put(providerName, List.copyOf(newEntries));
        for (RegisteredEntry entry : newEntries) {
            byRuntimeName.put(entry.view().runtimeName(), entry);
            llmToRuntime.put(entry.view().llmName(), entry.view().runtimeName());
        }

        log.info("[ToolRegistry] 已注册提供方 [{}] (builtin={})，新增 {} 个工具：{}",
                providerName, builtin, newEntries.size(),
                newEntries.stream().map(e -> e.view().llmName()).toList());

        if (byRuntimeName.size() > RECOMMENDED_MAX_TOOLS) {
            log.warn("[ToolRegistry] 当前活跃工具总数={} 超过建议阈值({})，请考虑用 subset() 裁剪或拆分到子智能体",
                    byRuntimeName.size(), RECOMMENDED_MAX_TOOLS);
        }
    }

    private void unregisterUnlocked(String providerName) {
        providers.remove(providerName);
        List<RegisteredEntry> removed = providerEntries.remove(providerName);
        if (removed == null) {
            return;
        }
        for (RegisteredEntry entry : removed) {
            byRuntimeName.remove(entry.view().runtimeName());
            llmToRuntime.remove(entry.view().llmName());
        }
        log.info("[ToolRegistry] 已热卸载提供方 [{}]，移除 {} 个工具", providerName, removed.size());
    }

    /** 裁剪子视图包装器（将调用透明转发给底层原 ToolProvider） */
    private static final class SubsetToolProvider implements ToolProvider {
        private final ToolProvider delegate;
        private final List<ToolSpec> allowedSpecs;

        SubsetToolProvider(ToolProvider delegate, List<ToolSpec> allowedSpecs) {
            this.delegate = delegate;
            this.allowedSpecs = List.copyOf(allowedSpecs);
        }

        @Override
        public String name() {
            return delegate.name();
        }

        @Override
        public boolean isBuiltin() {
            return delegate.isBuiltin();
        }

        @Override
        public List<ToolSpec> listTools() {
            return allowedSpecs;
        }

        @Override
        public ToolResult callTool(String localToolName, Map<String, Object> arguments, ToolCallContext context) {
            return delegate.callTool(localToolName, arguments, context);
        }
    }
}
