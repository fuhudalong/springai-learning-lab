package com.harness.runtime.context;

import com.harness.core.model.ContextBlock;
import com.harness.core.model.ContextRef;
import com.harness.core.spi.ContextProvider;
import com.harness.rag.model.KbCollectionView;
import com.harness.rag.service.KnowledgeBaseService;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 验证 KnowledgeContextProvider 基于强类型 ContextRef 的选库切片与目录切片输出。
 */
class KnowledgeContextProviderTest {

    private static final OffsetDateTime NOW = OffsetDateTime.now();

    @Test
    void selectedKbRefRendersSelectedBlockAndIgnoresOtherKinds() {
        List<KbCollectionView> collections = List.of(
                new KbCollectionView("kb_1", "安全<规范>", "禁止 <inject> 注入", 2, 10, NOW, NOW),
                new KbCollectionView("kb_2", "空库", "", 0, 0, NOW, NOW)
        );
        KnowledgeContextProvider provider = new KnowledgeContextProvider(new StubKbService(collections));

        ContextProvider.Request req = new ContextProvider.Request(
                "sess-1",
                "run-1",
                "按安全规范检查",
                List.of(
                        ContextRef.mcpResource("gis://scene/current", "当前场景"),
                        ContextRef.kb("安全<规范>")
                )
        );

        Optional<ContextBlock> opt = provider.provide(req);
        assertTrue(opt.isPresent());
        ContextBlock block = opt.get();
        assertEquals("rag:kb", block.source());
        assertTrue(block.content().contains("<knowledge_base_context>"));
        assertTrue(block.content().contains("安全&lt;规范&gt;"));
        assertTrue(block.content().contains("id=\"kb_1\""));
        assertFalse(block.content().contains("<inject>"));
        assertFalse(block.content().contains("gis://scene/current"));
    }

    @Test
    void noKbRefRendersNonEmptyCatalogOnly() {
        List<KbCollectionView> collections = List.of(
                new KbCollectionView("kb_1", "架构规范库", "分层边界", 3, 18, NOW, NOW),
                new KbCollectionView("kb_empty", "尚未导入文档的空库", "", 0, 0, NOW, NOW)
        );
        KnowledgeContextProvider provider = new KnowledgeContextProvider(new StubKbService(collections));

        Optional<ContextBlock> opt = provider.provide(new ContextProvider.Request("sess-1", "run-1", "聊聊架构"));
        assertTrue(opt.isPresent());
        String content = opt.get().content();
        assertTrue(content.contains("<available_knowledge_bases>"));
        assertTrue(content.contains("架构规范库"));
        assertFalse(content.contains("尚未导入文档的空库"));
    }

    @Test
    void returnsEmptyWhenNoCollectionsExist() {
        KnowledgeContextProvider provider = new KnowledgeContextProvider(new StubKbService(List.of()));
        assertTrue(provider.provide(new ContextProvider.Request("sess-1", "run-1", "你好")).isEmpty());
    }

    private static final class StubKbService extends KnowledgeBaseService {
        private final List<KbCollectionView> collections;

        StubKbService(List<KbCollectionView> collections) {
            super(null, null, null, null, null);
            this.collections = collections;
        }

        @Override
        public List<KbCollectionView> listCollections() {
            return collections;
        }
    }
}
