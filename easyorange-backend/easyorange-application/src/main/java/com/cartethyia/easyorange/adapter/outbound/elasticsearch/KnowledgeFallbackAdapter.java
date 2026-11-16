package com.cartethyia.easyorange.adapter.outbound.elasticsearch;

import com.cartethyia.easyorange.ai.domain.model.KnowledgeChunk;
import com.cartethyia.easyorange.ai.domain.model.KnowledgeChunkHit;
import com.cartethyia.easyorange.ai.domain.port.KnowledgeIndexPort;
import com.cartethyia.easyorange.ai.domain.repository.KnowledgeRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * 知识库检索降级适配器（ES 关闭时激活）— 标题/正文 LIKE 检索，仅保证可用不保证召回质量。
 * <p>
 * isAvailable=false 让摄入侧保持 PENDING（启动补索引重试），检索侧走 LIKE 兜底，
 * 与商品搜索「ES 关闭 → MySQL search_text」的降级策略一致。
 * <p>
 * <b>降级必须可观测</b>：召回质量与 ES 路径差距悬殊（同一金标准集下 LIKE 只命中关键词字面重叠，
 * ES 路径是 kNN + BM25 排名融合，两者不在一个量级；具体分数见 doc/工程指标.md 与评测 CI 输出）。
 * 静默降级会让「RAG 不可用」看起来像「RAG 正常但答得差」。因此这里启动打一条 WARN 说明后果，
 * 并按调用次数累计 {@code easyorange.ai.rag.degraded}，供告警与大盘区分两条路径。
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "easyorange.search.elasticsearch.enabled", havingValue = "false", matchIfMissing = true)
public class KnowledgeFallbackAdapter implements KnowledgeIndexPort {

    private final KnowledgeRepository repository;
    /** 降级调用计数 —— 构造期一次注册（op 只有 search 一个值），热路径直接增。 */
    private final Counter degradedSearchCounter;

    public KnowledgeFallbackAdapter(KnowledgeRepository repository, MeterRegistry meterRegistry) {
        this.repository = repository;
        this.degradedSearchCounter = meterRegistry.counter("easyorange.ai.rag.degraded", "op", "search");
    }

    @PostConstruct
    void warnDegradedPath() {
        log.warn("RAG 检索运行在降级路径（ES 未启用）：召回退化为标题/正文 LIKE，"
                + "只能命中关键词字面重叠，与 ES 路径（kNN + BM25 排名融合）不在一个量级。"
                + "生产环境应设 easyorange.search.elasticsearch.enabled=true（ProdSearchGuard 会强制校验）。"
                + "降级调用计数见指标 easyorange.ai.rag.degraded");
    }

    @Override
    public void ingestChunks(List<KnowledgeChunk> chunks) {
        log.debug("Knowledge index disabled, ingest skipped (docs stay PENDING)");
    }

    @Override
    public void removeDoc(String docId) {
        // 无索引可删
    }

    @Override
    public List<KnowledgeChunkHit> search(String query, List<Float> queryEmbedding, int topK) {
        degradedSearchCounter.increment();
        return repository.searchByContent(query, topK).stream()
                .map(doc -> new KnowledgeChunkHit(doc.id(), 0, doc.title(), doc.content(), 0))
                .toList();
    }

    @Override
    public boolean isAvailable() {
        return false;
    }
}
