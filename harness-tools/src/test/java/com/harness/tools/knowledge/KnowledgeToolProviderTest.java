package com.harness.tools.knowledge;

import com.harness.core.model.tool.ToolCallContext;
import com.harness.core.model.tool.ToolResult;
import com.harness.core.spi.ContextProvider;
import com.harness.rag.model.KbCollectionView;
import com.harness.rag.model.KnowledgeHit;
import com.harness.rag.service.KnowledgeBaseService;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 验证 KnowledgeToolProvider 的单一职责、库名/ID 容错解析与找不到库时的自愈提示。
 */
class KnowledgeToolProviderTest {

    private static final OffsetDateTime NOW = OffsetDateTime.now();

    private static final List<KbCollectionView> COLLECTIONS = List.of(
            new KbCollectionView("kb_arch_001", "架构规范库", "系统架构与分层规范", 3, 24, NOW, NOW),
            new KbCollectionView("kb_api_002", "GeoAPI Docs", "接口手册", 2, 12, NOW, NOW)
    );

    @Test
    void doesNotImplementContextProvider() {
        KnowledgeToolProvider provider = new KnowledgeToolProvider(new FakeKnowledgeBaseService(COLLECTIONS, List.of()));
        assertFalse(provider instanceof ContextProvider, "工具提供方不应越权实现 ContextProvider");
    }

    @Test
    void resolvesByExactIdNameAndCaseInsensitiveName() {
        FakeKnowledgeBaseService kbService = new FakeKnowledgeBaseService(
                COLLECTIONS,
                List.of(new KnowledgeHit(1L, "kb_arch_001", "架构规范库", "doc_1", "分层设计.md", "三层边界", "core 零依赖", 0.912))
        );
        KnowledgeToolProvider provider = new KnowledgeToolProvider(kbService);

        ToolResult result = provider.callTool(
                KnowledgeToolProvider.TOOL_SEARCH_KNOWLEDGE,
                Map.of("query", "分层边界", "kbIds", List.of("架构规范库", "geoapi docs", "kb_arch_001"), "topK", 3),
                new ToolCallContext("sess-1", "run-1", "main", "call-1", 1, null, Map.of())
        );

        assertFalse(result.isError());
        assertEquals(List.of("kb_arch_001", "kb_api_002"), kbService.lastKbIds);
        assertEquals(3, kbService.lastTopK);
        assertTrue(result.output().contains("《分层设计.md》"));
        assertTrue(result.output().contains("0.912"));
    }

    @Test
    void unmatchedCollectionReturnsSelfHealingErrorWithoutSearching() {
        FakeKnowledgeBaseService kbService = new FakeKnowledgeBaseService(COLLECTIONS, List.of());
        KnowledgeToolProvider provider = new KnowledgeToolProvider(kbService);

        ToolResult result = provider.callTool(
                KnowledgeToolProvider.TOOL_SEARCH_KNOWLEDGE,
                Map.of("query", "部署方案", "kbIds", List.of("不存在的库")),
                new ToolCallContext("sess-1", "run-1", "main", "call-1", 1, null, Map.of())
        );

        assertTrue(result.isError());
        assertFalse(kbService.searchCalled, "库名/ID 全部无法匹配时不应继续查库");
        assertTrue(result.output().contains("不存在的库"));
        assertTrue(result.output().contains("架构规范库"));
        assertTrue(result.output().contains("kb_arch_001"));
    }

    @Test
    void emptyKbIdsSearchesAllCollections() {
        FakeKnowledgeBaseService kbService = new FakeKnowledgeBaseService(COLLECTIONS, List.of());
        KnowledgeToolProvider provider = new KnowledgeToolProvider(kbService);

        ToolResult result = provider.callTool(
                KnowledgeToolProvider.TOOL_SEARCH_KNOWLEDGE,
                Map.of("query", "未命中关键词"),
                new ToolCallContext("sess-1", "run-1", "main", "call-1", 1, null, Map.of())
        );

        assertFalse(result.isError());
        assertTrue(kbService.searchCalled);
        assertNull(kbService.lastKbIds);
        assertTrue(result.output().contains("未检索到"));
    }

    private static final class FakeKnowledgeBaseService extends KnowledgeBaseService {
        private final List<KbCollectionView> collections;
        private final List<KnowledgeHit> hits;
        private boolean searchCalled;
        private List<String> lastKbIds;
        private int lastTopK;

        FakeKnowledgeBaseService(List<KbCollectionView> collections, List<KnowledgeHit> hits) {
            super(null, null, null, null, null);
            this.collections = collections;
            this.hits = hits;
        }

        @Override
        public List<KbCollectionView> listCollections() {
            return collections;
        }

        @Override
        public List<KnowledgeHit> search(String query, List<String> kbIds, int topK) {
            this.searchCalled = true;
            this.lastKbIds = kbIds;
            this.lastTopK = topK;
            return hits;
        }
    }
}
