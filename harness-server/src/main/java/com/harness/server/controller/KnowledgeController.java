package com.harness.server.controller;

import com.harness.rag.model.KbChunkView;
import com.harness.rag.model.KbCollectionView;
import com.harness.rag.model.KbDocumentView;
import com.harness.rag.service.KnowledgeBaseService;
import com.harness.rag.model.KnowledgeHit;
import com.harness.rag.service.TextChunker;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 独立知识库 HTTP 接口（多库管理 + 文档入库/查看切片 + 语义召回测试）。
 */
@RestController
@RequestMapping("/api/kb")
public class KnowledgeController {

    private final KnowledgeBaseService kbService;

    public KnowledgeController(KnowledgeBaseService kbService) {
        this.kbService = kbService;
    }

    public record CollectionRequest(String name, String description) {}

    public record IngestTextRequest(String title, String content, String sourceType, Integer maxChars, Integer overlap) {}

    public record PreviewChunksRequest(String content, Integer maxChars, Integer overlap) {}

    public record SearchRequest(String query, List<String> kbIds, Integer topK) {}

    @GetMapping("/collections")
    public List<KbCollectionView> listCollections() {
        return kbService.listCollections();
    }

    @PostMapping("/collections")
    public ResponseEntity<?> createCollection(@RequestBody CollectionRequest req) {
        try {
            return ResponseEntity.status(HttpStatus.CREATED)
                    .body(kbService.createCollection(req.name(), req.description()));
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(Map.of("error", ex.getMessage()));
        }
    }

    @PutMapping("/collections/{kbId}")
    public ResponseEntity<?> updateCollection(
            @PathVariable String kbId,
            @RequestBody CollectionRequest req
    ) {
        try {
            return ResponseEntity.ok(kbService.updateCollection(kbId, req.name(), req.description()));
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(Map.of("error", ex.getMessage()));
        }
    }

    @DeleteMapping("/collections/{kbId}")
    public ResponseEntity<?> deleteCollection(@PathVariable String kbId) {
        boolean deleted = kbService.deleteCollection(kbId);
        return deleted ? ResponseEntity.ok(Map.of("deleted", true)) : ResponseEntity.notFound().build();
    }

    @GetMapping("/collections/{kbId}/documents")
    public List<KbDocumentView> listDocuments(@PathVariable String kbId) {
        return kbService.listDocuments(kbId);
    }

    @PostMapping("/collections/{kbId}/documents/text")
    public ResponseEntity<?> ingestText(
            @PathVariable String kbId,
            @RequestBody IngestTextRequest req
    ) {
        try {
            KbDocumentView doc = kbService.ingestText(
                    kbId, req.title(), req.content(), req.sourceType(), req.maxChars(), req.overlap()
            );
            return ResponseEntity.status(HttpStatus.CREATED).body(doc);
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(Map.of("error", ex.getMessage()));
        } catch (IllegalStateException ex) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("error", ex.getMessage()));
        }
    }

    @PostMapping("/chunks/preview")
    public List<TextChunker.Chunk> previewChunks(@RequestBody PreviewChunksRequest req) {
        return kbService.previewChunks(req.content(), req.maxChars(), req.overlap());
    }

    @GetMapping("/documents/{docId}/chunks")
    public List<KbChunkView> listChunks(@PathVariable String docId) {
        return kbService.listChunks(docId);
    }

    @DeleteMapping("/documents/{docId}")
    public ResponseEntity<?> deleteDocument(@PathVariable String docId) {
        boolean deleted = kbService.deleteDocument(docId);
        return deleted ? ResponseEntity.ok(Map.of("deleted", true)) : ResponseEntity.notFound().build();
    }

    @PostMapping("/search")
    public ResponseEntity<?> search(@RequestBody SearchRequest req) {
        try {
            long startNs = System.nanoTime();
            int topK = req.topK() != null ? req.topK() : 5;
            List<KnowledgeHit> hits = kbService.search(req.query(), req.kbIds(), topK);
            long tookMs = (System.nanoTime() - startNs) / 1_000_000L;
            return ResponseEntity.ok(Map.of(
                    "tookMs", tookMs,
                    "hits", hits
            ));
        } catch (IllegalStateException ex) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("error", ex.getMessage()));
        }
    }
}
