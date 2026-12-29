package com.harness.rag.model;

import java.time.OffsetDateTime;

/**
 * 知识库集合视图（对应 kb_collection 表 + 聚合文档/切片计数）。
 */
public record KbCollectionView(
        String id,
        String name,
        String description,
        int documentCount,
        int chunkCount,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt
) {}
