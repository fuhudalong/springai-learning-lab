package com.harness.rag.model;

import java.time.OffsetDateTime;

/**
 * 知识库文档视图（对应 kb_document 表）。
 */
public record KbDocumentView(
        String id,
        String kbId,
        String title,
        String sourceType,
        String status,
        String errorMessage,
        int chunkCount,
        String embeddingModel,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt
) {}
