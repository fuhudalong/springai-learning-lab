package com.harness.core.spi;

import com.harness.core.model.ContextBlock;
import com.harness.core.model.ContextRef;

import java.util.List;
import java.util.Optional;

/**
 * 通用动态上下文切片提供者 SPI（依赖倒置口）。
 *
 * <p>每个外部能力域（知识库、外部 MCP Resource、Docker 沙盒工作区、Skills 等）可各自实现一个独立的
 * {@code ContextProvider}，按强类型 {@link ContextRef} 产出轻量 {@link ContextBlock} 切片，
 * 交由 {@code ContextProjector} 统一拼装进本轮 {@code <turn_context>}。</p>
 */
@FunctionalInterface
public interface ContextProvider {

    Optional<ContextBlock> provide(Request request);

    record Request(
            String sessionId,
            String runId,
            String userInput,
            List<ContextRef> refs
    ) {
        public Request {
            refs = refs != null ? List.copyOf(refs) : List.of();
        }

        public Request(String sessionId, String runId, String userInput) {
            this(sessionId, runId, userInput, List.of());
        }

        /** 按类别安全过滤强类型引用（零魔法 Map key / 零强制类型转换） */
        public List<ContextRef> refsOfKind(String kind) {
            if (kind == null || kind.isBlank() || refs.isEmpty()) {
                return List.of();
            }
            String safeKind = kind.trim().toLowerCase();
            return refs.stream().filter(r -> safeKind.equals(r.kind())).toList();
        }
    }
}
