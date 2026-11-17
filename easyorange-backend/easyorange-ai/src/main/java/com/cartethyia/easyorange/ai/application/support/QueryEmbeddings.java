package com.cartethyia.easyorange.ai.application.support;

import com.cartethyia.easyorange.ai.application.llm.ModelCaller;
import com.cartethyia.easyorange.ai.domain.enums.ModelCallScope;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.embedding.EmbeddingModel;

/**
 * 查询向量化的降级口径 — 知识 / 商品两条检索共用一份：向量化失败退化空向量，索引侧只跑 BM25 一路。
 * 少一路召回好过整条检索空掉；占位模型（AI key 未配置）也是调用即抛，这条路径同时承担「密钥可选、不影响启动」的契约。
 * <p>
 * 单点的理由：一条检索抛、另一条吞，故障期的召回表现就不可比，而口径漂移只看代码很难发现。
 */
@Slf4j
public final class QueryEmbeddings {

    private QueryEmbeddings() {}

    /**
     * @param subject 日志里的检索对象（{@code knowledge} / {@code sourcing}）—— 两条链路排查时要能分开看
     */
    public static List<Float> embedOrEmpty(
            ModelCaller modelCaller, EmbeddingModel model, ModelCallScope scope, String query, String subject) {
        try {
            List<Float> embedding = modelCaller.embed(model, scope, query);
            if (embedding.isEmpty()) {
                log.warn("Empty embedding for {} query, falling back to BM25-only retrieval, query={}", subject, query);
            }
            return embedding;
        } catch (Exception e) {
            log.warn("Query embed failed, {} falls back to BM25-only retrieval, query={}", subject, query, e);
            return List.of();
        }
    }
}
