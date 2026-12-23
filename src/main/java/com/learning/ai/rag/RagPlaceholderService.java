package com.learning.ai.rag;

import org.springframework.stereotype.Service;

/**
 * RAG（检索增强生成）预留扩展位。
 *
 * 后续学习到 RAG 阶段时，只需在此实现：
 * 1. 文档加载与切分：DocumentReader (如 TikaDocumentReader) + TokenTextSplitter
 * 2. 向量化入库：VectorStore.add(chunks)（开发期可用 SimpleVectorStore，生产换 PgVector / Milvus / Redis）
 * 3. 检索问答：在 ChatClient 调用链上挂载 QuestionAnswerAdvisor
 */
@Service
public class RagPlaceholderService {

    public String status() {
        return "RAG 模块已预留扩展位：待接入 VectorStore 与 DocumentReader。";
    }
}
