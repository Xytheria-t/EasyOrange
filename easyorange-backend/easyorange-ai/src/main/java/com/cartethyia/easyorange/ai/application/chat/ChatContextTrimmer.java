package com.cartethyia.easyorange.ai.application.chat;

import com.cartethyia.easyorange.ai.config.AiProperties;
import com.cartethyia.easyorange.ai.domain.model.ChatTurn;
import com.cartethyia.easyorange.ai.domain.model.TokenEstimator;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 多轮对话上下文的 token 级裁剪 —— 轮数窗口（存储侧）之上的第二道预算：历史注入 prompt 前按估算 token 裁到预算内。
 * <p>
 * 在链路里的位置：由 {@code ChatTurnGenerator} 在装配历史时调用一次，裁剪结果进 {@code ChatToolLoop.Input#history}。
 * 从最新一条向前累计，保留放得进预算的<b>最新连续窗口</b>（丢旧不丢新、不跳条——对话连续性比多留一条旧消息值钱）；
 * 单条超预算时仍保最新一条，永不返回空历史。检索片段 / 商品详情等固定块不在裁剪范围——由 topK 与分块上限天然约束，
 * 会无界膨胀的只有对话原文。
 * <p>
 * 超预算时一次裁到<b>半额</b>（量化驱逐）：贴着预算裁会让注入窗口每轮前移一次，供应商前缀缓存的跨轮复用段每轮整段失效；
 * 裁到半额换多数轮次的逐字节追加，代价是均摊历史变短。
 * <p>
 * 不做 LLM 摘要压缩（有意取舍）：步数上限与轮数窗口都不大时压缩收益小，而每轮摘要多一次模型调用、直接翻倍延迟与成本。
 */
@Component
@RequiredArgsConstructor
public class ChatContextTrimmer {

    private final AiProperties aiProperties;
    private final ChatMetrics metrics;

    /** 裁剪入口：预算内原样返回；超预算则保留「最新连续窗口」并一次裁到半额。 */
    public List<ChatTurn> trim(List<ChatTurn> history) {
        int budget = aiProperties.chat().maxHistoryTokens();
        // 预算 <=0 视为关闭 token 裁剪（退回纯轮数窗口），不记数据点
        if (budget <= 0) {
            return history;
        }
        int[] tokens = new int[history.size()];
        int total = 0;
        for (int i = 0; i < tokens.length; i++) {
            tokens[i] = TokenEstimator.estimate(history.get(i).content());
            total += tokens[i];
        }
        if (total <= budget) {
            metrics.contextWithin(total);
            return history;
        }
        // 最新一条无条件保留（超长单条也注入，由 maxTokensPerCall 兜住生成侧），其余从最新向前累计到半额
        int evictTo = Math.max(budget / 2, 1);
        int keptFrom = tokens.length - 1;
        int kept = tokens[keptFrom];
        for (int i = keptFrom - 1; i >= 0; i--) {
            if (kept + tokens[i] > evictTo) {
                break;
            }
            kept += tokens[i];
            keptFrom = i;
        }
        metrics.contextTrimmed(kept);
        return List.copyOf(history.subList(keptFrom, history.size()));
    }
}
