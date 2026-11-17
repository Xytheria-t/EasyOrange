package com.cartethyia.easyorange.ai.domain.port;

import com.cartethyia.easyorange.ai.domain.enums.ModelCallScope;
import java.util.List;
import java.util.Optional;

/**
 * 语义缓存端口 — 按 scope + 查询文本缓存 AI 响应，近似问题命中即跳过模型调用。
 * <p>
 * 在链路里的位置：实现在 adapter/outbound 的 {@code SemanticCacheService}；唯一消费方是 {@code ChatAppService}
 * 的问答入口（{@code regenerate} 只跳过查找，写回照旧）。
 * 拆成三步而不是 get/put 两步，是为了让<b>一次查询只算一次向量</b>：查询向量化走供应商接口
 * （按次计费 + 秒级延迟），get 与 put 各自向量化会让未命中的请求对同一个问题算两遍。
 * <p>
 * <b>降级约定</b>：{@link #embedQuery} 在任何一步不可用时（缓存开关关闭 / embedding 模型未配置 /
 * 向量化异常）返回<b>空列表</b>，{@link #lookUp} 与 {@link #store} 收到空列表即不动作 ——
 * 「缓存不可用」在调用方眼里只有一种表现：没拿到 embedding → 正常走 LLM。
 */
public interface SemanticCachePort {

    List<Float> embedQuery(String query);

    /**
     * 按余弦相似度查最近的历史回答。<b>userId 是缓存键的一部分，不是过滤条件</b>：回答里注入了
     * 该用户的长期偏好与会话历史，不带用户维度的共享桶会把 A 的个性化答案返给 B。
     */
    <T> Optional<T> lookUp(
            ModelCallScope scope, String userId, String query, List<Float> queryEmbedding, Class<T> type);

    /** 写入缓存，条目超上限时淘汰最旧一条（userId 分桶与 {@link #lookUp} 同口径，空向量直接跳过）。 */
    void store(ModelCallScope scope, String userId, String query, List<Float> queryEmbedding, Object response);
}
