package com.learning.ai.core.scene;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 后端地球场景唯一存档（事件溯源状态机，彻底瘦身：只认通用 SceneNode，不硬编码具体地图要素类型）。
 *
 * <h3>核心能力</h3>
 * <ol>
 *   <li><b>4 原语永不膨胀</b>：{@code UPSERT / PATCH / REMOVE / CLEAR}，新增建筑/图层/热力图本类 0 改动；</li>
 *   <li><b>原生图层归属与级联</b>：往新 {@code layerId} 标绘时自动懒创建 {@code layer.vector}；删除图层自动级联删层内要素；</li>
 *   <li><b>递归 Merge Patch</b>：修改任意 {@code spec} 子属性不丢其余字段，彻底消灭刷新回退 Bug；</li>
 *   <li><b>分层摘要 + 隐藏层折叠</b>：按图层组织给大模型看的摘要，隐藏图层折叠为 1 行省 Token。</li>
 * </ol>
 */
public class SceneState {

    public static final String DEFAULT_LAYER_ID = "layer-default";
    public static final String MILITARY_LAYER_ID = "layer-military";

    private static final int MAX_ENTITIES_PER_LAYER_SUMMARY = 25;

    private final Map<String, SceneNode> nodes = new LinkedHashMap<>();

    public static SceneState empty() {
        return new SceneState();
    }

    public static SceneState replay(List<ScenePatch> patches) {
        SceneState state = new SceneState();
        if (patches != null) {
            for (ScenePatch patch : patches) {
                state.apply(patch);
            }
        }
        return state;
    }

    public void apply(ScenePatch p) {
        if (p == null || p.op() == null) {
            return;
        }
        switch (p.op()) {
            case UPSERT -> applyUpsert(p);
            case PATCH -> applyPatch(p);
            case REMOVE -> applyRemove(p.id());
            case CLEAR -> applyClear(p.layerId());
        }
    }

    private void applyUpsert(ScenePatch p) {
        if (p.id() == null || p.id().isBlank() || p.kind() == null || p.kind().isBlank()) {
            return;
        }
        String id = p.id().trim();
        String kind = p.kind().trim();
        String effectiveLayerId = null;

        // 既不是 "$" 系统槽位，也不是 "layer.*" 图层容器 -> 普通地图要素，自动归属并确保目标矢量图层存在
        if (!id.startsWith("$") && !kind.startsWith("layer.")) {
            effectiveLayerId = (p.layerId() == null || p.layerId().isBlank())
                    ? DEFAULT_LAYER_ID
                    : p.layerId().trim();
            ensureVectorLayerExists(effectiveLayerId);
        }

        Map<String, Object> specCopy = p.spec() != null ? deepCopyMap(p.spec()) : new LinkedHashMap<>();
        nodes.put(id, new SceneNode(
                id,
                kind,
                effectiveLayerId,
                p.name() != null && !p.name().isBlank() ? p.name().trim() : id,
                p.summary(),
                specCopy
        ));
    }

    private void applyPatch(ScenePatch p) {
        if (p.id() == null || !nodes.containsKey(p.id())) {
            return;
        }
        SceneNode old = nodes.get(p.id());
        String nextLayerId = old.layerId();
        if (!old.isSystemSlot() && !old.isLayer() && p.layerId() != null && !p.layerId().isBlank()) {
            nextLayerId = p.layerId().trim();
            ensureVectorLayerExists(nextLayerId);
        }
        String nextName = (p.name() != null && !p.name().isBlank()) ? p.name().trim() : old.name();
        String nextSummary = (p.summary() != null && !p.summary().isBlank()) ? p.summary().trim() : old.summary();
        Map<String, Object> mergedSpec = deepMergeMap(old.spec(), p.spec());

        nodes.put(old.id(), new SceneNode(old.id(), old.kind(), nextLayerId, nextName, nextSummary, mergedSpec));
    }

    private void applyRemove(String id) {
        if (id == null || id.isBlank()) {
            return;
        }
        SceneNode removed = nodes.remove(id.trim());
        if (removed != null && removed.isLayer()) {
            // 删除图层节点时，级联删除归属该图层的全部要素节点
            nodes.values().removeIf(n -> id.trim().equals(n.layerId()));
        }
    }

    private void applyClear(String layerId) {
        if (layerId != null && !layerId.isBlank()) {
            String target = layerId.trim();
            nodes.values().removeIf(n -> target.equals(n.layerId()));
            return;
        }
        // 清空全图非系统节点（保留 $basemap / $basemap_filter / $environment / $camera）
        nodes.values().removeIf(n -> !n.isSystemSlot());
    }

    private void ensureVectorLayerExists(String layerId) {
        if (nodes.containsKey(layerId)) {
            return;
        }
        String displayName = switch (layerId) {
            case DEFAULT_LAYER_ID -> "默认标注层";
            case MILITARY_LAYER_ID -> "军事态势层";
            default -> layerId;
        };
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("visible", true);
        spec.put("opacity", 1.0);
        nodes.put(layerId, new SceneNode(layerId, "layer.vector", null, displayName, "矢量图层", spec));
    }

    public boolean hasNode(String id) {
        return id != null && nodes.containsKey(id);
    }

    public SceneNode getNode(String id) {
        return id != null ? nodes.get(id) : null;
    }

    public boolean hasLayer(String layerId) {
        SceneNode n = getNode(layerId);
        return n != null && n.isLayer();
    }

    /**
     * 输出当前场景完整存档（系统槽位 → 图层节点 → 要素节点有序排列，供前端声明式一次性同步）。
     */
    public List<SceneNode> snapshot() {
        List<SceneNode> sys = new ArrayList<>();
        List<SceneNode> layers = new ArrayList<>();
        List<SceneNode> features = new ArrayList<>();
        for (SceneNode n : nodes.values()) {
            if (n.isSystemSlot()) {
                sys.add(n);
            } else if (n.isLayer()) {
                layers.add(n);
            } else {
                features.add(n);
            }
        }
        List<SceneNode> ordered = new ArrayList<>(nodes.size());
        ordered.addAll(sys);
        ordered.addAll(layers);
        ordered.addAll(features);
        return List.copyOf(ordered);
    }

    /**
     * 生成按图层分组的精简场景摘要（供 getScene 与上下文注入；隐藏图层自动折叠成 1 行省 Token）。
     */
    public String toSummaryText() {
        StringBuilder sb = new StringBuilder();
        SceneNode basemap = nodes.get("$basemap");
        SceneNode filter = nodes.get("$basemap_filter");
        SceneNode env = nodes.get("$environment");
        SceneNode cam = nodes.get("$camera");

        sb.append("底图：").append(basemap != null ? basemap.name() : "默认底图");
        if (filter != null && filter.summary() != null) {
            sb.append("（滤镜: ").append(filter.summary()).append("）");
        }
        sb.append(" | 环境：").append(env != null && env.summary() != null ? env.summary() : "正午默认");
        if (cam != null && cam.summary() != null) {
            sb.append(" | 镜头：").append(cam.summary());
        }
        sb.append("\n");

        List<SceneNode> layers = nodes.values().stream().filter(SceneNode::isLayer).toList();
        if (layers.isEmpty()) {
            sb.append("当前地球无标绘图层与要素。");
            return sb.toString().trim();
        }

        Map<String, List<SceneNode>> featuresByLayer = new LinkedHashMap<>();
        for (SceneNode layer : layers) {
            featuresByLayer.put(layer.id(), new ArrayList<>());
        }
        for (SceneNode node : nodes.values()) {
            if (!node.isSystemSlot() && !node.isLayer()) {
                String lid = node.layerId() != null ? node.layerId() : DEFAULT_LAYER_ID;
                featuresByLayer.computeIfAbsent(lid, k -> new ArrayList<>()).add(node);
            }
        }

        sb.append("图层数：").append(layers.size()).append("\n");
        for (SceneNode layer : layers) {
            List<SceneNode> children = featuresByLayer.getOrDefault(layer.id(), List.of());
            boolean visible = layer.isVisible();
            sb.append("▸ 图层 [").append(layer.id()).append("] ").append(layer.name())
                    .append(" (").append(layer.kind())
                    .append(", ").append(visible ? "可见" : "已隐藏")
                    .append(", 透明度=").append(String.format("%.1f", layer.opacity()))
                    .append(", 要素数=").append(children.size()).append(")");
            if (!visible && !children.isEmpty()) {
                sb.append(" [已隐藏折叠]\n");
                continue;
            }
            sb.append("\n");
            int shown = 0;
            for (SceneNode child : children) {
                if (shown >= MAX_ENTITIES_PER_LAYER_SUMMARY) {
                    sb.append("  ... 其余 ").append(children.size() - shown).append(" 个要素已省略\n");
                    break;
                }
                sb.append("  - id=").append(child.id())
                        .append(" | kind=").append(child.kind())
                        .append(" | name=").append(child.name());
                if (child.summary() != null && !child.summary().isBlank()) {
                    sb.append(" | ").append(child.summary());
                }
                sb.append("\n");
                shown++;
            }
        }
        return sb.toString().trim();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> deepCopyMap(Map<String, Object> src) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : src.entrySet()) {
            Object v = e.getValue();
            if (v instanceof Map<?, ?> m) {
                out.put(e.getKey(), deepCopyMap((Map<String, Object>) m));
            } else if (v instanceof List<?> l) {
                out.put(e.getKey(), new ArrayList<>(l));
            } else {
                out.put(e.getKey(), v);
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> deepMergeMap(Map<String, Object> base, Map<String, Object> patch) {
        Map<String, Object> merged = base != null ? deepCopyMap(base) : new LinkedHashMap<>();
        if (patch == null) {
            return merged;
        }
        for (Map.Entry<String, Object> e : patch.entrySet()) {
            Object pv = e.getValue();
            Object bv = merged.get(e.getKey());
            if (pv instanceof Map<?, ?> pm && bv instanceof Map<?, ?> bm) {
                merged.put(e.getKey(), deepMergeMap((Map<String, Object>) bm, (Map<String, Object>) pm));
            } else if (pv instanceof Map<?, ?> pm) {
                merged.put(e.getKey(), deepCopyMap((Map<String, Object>) pm));
            } else if (pv instanceof List<?> pl) {
                merged.put(e.getKey(), new ArrayList<>(pl));
            } else {
                merged.put(e.getKey(), pv);
            }
        }
        return merged;
    }
}
