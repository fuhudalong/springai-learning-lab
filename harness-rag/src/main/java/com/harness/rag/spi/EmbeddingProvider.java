package com.harness.rag.spi;

import java.util.List;

/**
 * 向量化（Embedding）依赖倒置 SPI 接口（归属独立 rag 模块）。
 *
 * <p>为什么接口放在 rag 包里？
 * 因为 rag 模块严禁反向依赖 host/llm；由 host/llm/ModelRouter 实现本接口，
 * 既复用了全系统唯一的模型注册表与 AES 加密密钥，又保持 rag 彻底独立可随时拆成微服务。</p>
 */
public interface EmbeddingProvider {

    /**
     * 批量向量化返回结果（同时记录实际使用的模型名，便于入库溯源）。
     */
    record EmbeddingResult(String endpointId, String modelName, List<float[]> vectors) {}

    /**
     * 将多段文本一次性转为向量列表（顺序与输入严格一致）。
     */
    EmbeddingResult embedBatch(List<String> texts);

    /**
     * 将单条查询文本转为向量。
     */
    default float[] embed(String text) {
        EmbeddingResult res = embedBatch(List.of(text));
        if (res.vectors() == null || res.vectors().isEmpty()) {
            throw new IllegalStateException("Embedding 模型未返回任何向量");
        }
        return res.vectors().get(0);
    }
}
