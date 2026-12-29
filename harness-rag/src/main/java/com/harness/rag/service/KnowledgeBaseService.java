package com.harness.rag.service;

import com.harness.rag.model.KbChunkView;
import com.harness.rag.model.KbCollectionView;
import com.harness.rag.model.KbDocumentView;
import com.harness.rag.model.KnowledgeHit;
import com.harness.rag.spi.EmbeddingProvider;

import com.harness.rag.persistence.KbChunkEntity;
import com.harness.rag.persistence.KbCollectionEntity;
import com.harness.rag.persistence.KbDocumentEntity;
import com.harness.rag.persistence.KbChunkRepository;
import com.harness.rag.persistence.KbCollectionRepository;
import com.harness.rag.persistence.KbDocumentRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 独立 RAG 知识库领域服务（多库管理 + 切片向量化入库 + pgvector 余弦相似度召回）。
 *
 * <p>持久化完全收口在 {@code rag/repo/} JPA 仓库层，本服务不含任何裸 SQL；
 * 外部 Embedding HTTP 请求放在数据库事务外执行，避免慢网络请求长时间占住数据库连接池。</p>
 */
@Service
public class KnowledgeBaseService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeBaseService.class);
    private static final int EXPECTED_VECTOR_DIM = 1024;
    private static final int EMBED_BATCH_SIZE = 16;

    private final KbCollectionRepository collectionRepo;
    private final KbDocumentRepository documentRepo;
    private final KbChunkRepository chunkRepo;
    private final TransactionTemplate transactionTemplate;
    private final EmbeddingProvider embeddingProvider;
    private final TextChunker chunker = new TextChunker();

    public KnowledgeBaseService(
            KbCollectionRepository collectionRepo,
            KbDocumentRepository documentRepo,
            KbChunkRepository chunkRepo,
            TransactionTemplate transactionTemplate,
            EmbeddingProvider embeddingProvider
    ) {
        this.collectionRepo = collectionRepo;
        this.documentRepo = documentRepo;
        this.chunkRepo = chunkRepo;
        this.transactionTemplate = transactionTemplate;
        this.embeddingProvider = embeddingProvider;
    }

    // ==================== 1. 知识库集合 CRUD ====================

    public List<KbCollectionView> listCollections() {
        return collectionRepo.findAllWithStats().stream()
                .map(KnowledgeBaseService::toCollectionView)
                .toList();
    }

    @Transactional
    public KbCollectionView createCollection(String name, String description) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("知识库名称不能为空");
        }
        OffsetDateTime now = OffsetDateTime.now();
        KbCollectionEntity entity = new KbCollectionEntity();
        entity.setId("kb_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12));
        entity.setName(name.trim());
        entity.setDescription(description == null ? "" : description.trim());
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        collectionRepo.save(entity);
        return new KbCollectionView(entity.getId(), entity.getName(), entity.getDescription(), 0, 0, now, now);
    }

    @Transactional
    public KbCollectionView updateCollection(String kbId, String name, String description) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("知识库名称不能为空");
        }
        KbCollectionEntity entity = collectionRepo.findById(kbId)
                .orElseThrow(() -> new IllegalArgumentException("知识库不存在：" + kbId));
        entity.setName(name.trim());
        entity.setDescription(description == null ? "" : description.trim());
        entity.setUpdatedAt(OffsetDateTime.now());
        collectionRepo.save(entity);
        return getCollectionOrThrow(kbId);
    }

    @Transactional
    public boolean deleteCollection(String kbId) {
        if (!collectionRepo.existsById(kbId)) {
            return false;
        }
        collectionRepo.deleteById(kbId);
        return true;
    }

    public KbCollectionView getCollectionOrThrow(String kbId) {
        return collectionRepo.findWithStatsById(kbId)
                .map(KnowledgeBaseService::toCollectionView)
                .orElseThrow(() -> new IllegalArgumentException("知识库不存在：" + kbId));
    }

    // ==================== 2. 文档管理与向量化入库 ====================

    public List<KbDocumentView> listDocuments(String kbId) {
        return documentRepo.findByKbIdOrderByCreatedAtDesc(kbId).stream()
                .map(KnowledgeBaseService::toDocumentView)
                .toList();
    }

    public List<KbChunkView> listChunks(String docId) {
        return chunkRepo.findByDocIdOrderByChunkIndexAsc(docId).stream()
                .map(KnowledgeBaseService::toChunkView)
                .toList();
    }

    @Transactional
    public boolean deleteDocument(String docId) {
        if (!documentRepo.existsById(docId)) {
            return false;
        }
        documentRepo.deleteById(docId);
        return true;
    }

    public KbDocumentView ingestText(String kbId, String title, String content, String sourceType) {
        return ingestText(kbId, title, content, sourceType, null, null);
    }

    /**
     * 仅预览切片切分效果（不调 Embedding API、不落库，供前端调节 maxChars / overlap 实时观察）。
     */
    public List<TextChunker.Chunk> previewChunks(String content, Integer maxChars, Integer overlap) {
        int safeMax = maxChars != null ? Math.max(150, Math.min(maxChars, 2000)) : TextChunker.DEFAULT_MAX_CHARS;
        int safeOverlap = overlap != null ? Math.max(0, Math.min(overlap, safeMax / 2)) : TextChunker.DEFAULT_OVERLAP;
        return chunker.split(content, safeMax, safeOverlap);
    }

    /**
     * 离线建索引：切片 → 分批调 Embedding 模型 → 事务原子落库。
     */
    public KbDocumentView ingestText(
            String kbId,
            String title,
            String content,
            String sourceType,
            Integer maxChars,
            Integer overlap
    ) {
        if (!collectionRepo.existsById(kbId)) {
            throw new IllegalArgumentException("知识库不存在：" + kbId);
        }
        if (title == null || title.isBlank()) {
            throw new IllegalArgumentException("文档标题不能为空");
        }
        if (content == null || content.isBlank()) {
            throw new IllegalArgumentException("文档正文不能为空");
        }

        List<TextChunker.Chunk> chunks = previewChunks(content, maxChars, overlap);
        if (chunks.isEmpty()) {
            throw new IllegalArgumentException("文档正文切片结果为空");
        }

        // 在事务外调用外部 Embedding API，避免长耗时 HTTP 占住数据库连接
        List<float[]> allVectors = new ArrayList<>(chunks.size());
        String usedModel = null;
        for (int i = 0; i < chunks.size(); i += EMBED_BATCH_SIZE) {
            int end = Math.min(i + EMBED_BATCH_SIZE, chunks.size());
            List<String> batchTexts = chunks.subList(i, end).stream()
                    .map(c -> c.heading().isBlank() ? c.content() : c.heading() + "\n" + c.content())
                    .toList();
            EmbeddingProvider.EmbeddingResult res = embeddingProvider.embedBatch(batchTexts);
            usedModel = res.modelName();
            if (res.vectors().size() != batchTexts.size()) {
                throw new IllegalStateException("Embedding 返回条数与切片数不匹配");
            }
            for (float[] vec : res.vectors()) {
                validateDimension(vec, usedModel);
                allVectors.add(vec);
            }
        }

        OffsetDateTime now = OffsetDateTime.now();
        KbDocumentEntity docEntity = new KbDocumentEntity();
        docEntity.setId("doc_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12));
        docEntity.setKbId(kbId);
        docEntity.setTitle(title.trim());
        docEntity.setSourceType((sourceType == null || sourceType.isBlank()) ? "text" : sourceType.trim());
        docEntity.setStatus("ready");
        docEntity.setChunkCount(chunks.size());
        docEntity.setEmbeddingModel(usedModel);
        docEntity.setCreatedAt(now);
        docEntity.setUpdatedAt(now);

        // 原子写入文档行与全部切片向量，杜绝半截脏数据
        transactionTemplate.executeWithoutResult(status -> {
            documentRepo.saveAndFlush(docEntity);
            for (int i = 0; i < chunks.size(); i++) {
                TextChunker.Chunk c = chunks.get(i);
                chunkRepo.insertWithVector(
                        kbId,
                        docEntity.getId(),
                        c.index(),
                        c.heading(),
                        c.content(),
                        toPgVectorLiteral(allVectors.get(i))
                );
            }
            collectionRepo.touchUpdatedAt(kbId, now);
        });

        log.info("[RAG] 文档入库成功 kbId={} docId={} title='{}' chunks={} model={}",
                kbId, docEntity.getId(), docEntity.getTitle(), chunks.size(), usedModel);
        return toDocumentView(docEntity);
    }

    // ==================== 3. 在线语义召回（pgvector 余弦相似度） ====================

    public List<KnowledgeHit> search(String query, List<String> kbIds, int topK) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        int safeTopK = Math.max(1, Math.min(topK, 20));
        float[] queryVec = embeddingProvider.embed(query.trim());
        validateDimension(queryVec, "query");
        String vecLiteral = toPgVectorLiteral(queryVec);

        List<String> cleanKbIds = kbIds == null ? List.of() : kbIds.stream()
                .filter(id -> id != null && !id.isBlank())
                .map(String::trim)
                .distinct()
                .toList();

        List<KbChunkRepository.ChunkHitRow> rows = cleanKbIds.isEmpty()
                ? chunkRepo.searchAll(vecLiteral, safeTopK)
                : chunkRepo.searchInKbs(vecLiteral, cleanKbIds, safeTopK);

        return rows.stream()
                .map(r -> new KnowledgeHit(
                        r.getChunkId(),
                        r.getKbId(),
                        r.getKbName(),
                        r.getDocId(),
                        r.getDocTitle(),
                        r.getHeading(),
                        r.getContent(),
                        r.getScore() != null ? r.getScore() : 0.0
                ))
                .toList();
    }

    private static KbCollectionView toCollectionView(KbCollectionRepository.CollectionStatsRow r) {
        return new KbCollectionView(
                r.getId(),
                r.getName(),
                r.getDescription(),
                (int) r.getDocumentCount(),
                (int) r.getChunkCount(),
                r.getCreatedAt(),
                r.getUpdatedAt()
        );
    }

    private static KbDocumentView toDocumentView(KbDocumentEntity e) {
        return new KbDocumentView(
                e.getId(),
                e.getKbId(),
                e.getTitle(),
                e.getSourceType(),
                e.getStatus(),
                e.getErrorMessage(),
                e.getChunkCount(),
                e.getEmbeddingModel(),
                e.getCreatedAt(),
                e.getUpdatedAt()
        );
    }

    private static KbChunkView toChunkView(KbChunkEntity e) {
        return new KbChunkView(
                e.getId(),
                e.getDocId(),
                e.getChunkIndex(),
                e.getHeading(),
                e.getContent()
        );
    }

    private static void validateDimension(float[] vec, String modelHint) {
        if (vec == null || vec.length != EXPECTED_VECTOR_DIM) {
            int actual = vec == null ? 0 : vec.length;
            throw new IllegalStateException(
                    "Embedding 向量维度不匹配（期望 " + EXPECTED_VECTOR_DIM + "，实际 " + actual + "，模型=" + modelHint + "）。"
                            + "请确认 EMBEDDING 角色使用的是 1024 维模型（如 BAAI/bge-m3）。"
            );
        }
    }

    private static String toPgVectorLiteral(float[] vec) {
        StringBuilder sb = new StringBuilder(vec.length * 10);
        sb.append('[');
        for (int i = 0; i < vec.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(vec[i]);
        }
        sb.append(']');
        return sb.toString();
    }
}
