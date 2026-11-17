package com.cartethyia.easyorange.ai.application.chat;

import com.cartethyia.easyorange.ai.application.support.UntrustedTextSanitizer;
import com.cartethyia.easyorange.ai.domain.model.ChatTurn;
import com.cartethyia.easyorange.ai.domain.model.KnowledgeHit;
import com.cartethyia.easyorange.ai.domain.model.ProductDetail;
import com.cartethyia.easyorange.ai.domain.model.ProductHit;
import com.cartethyia.easyorange.ai.domain.model.UserPreference;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;

/**
 * 决策与生成两侧的 prompt 装配 — 纯函数，只管「消息长什么样」（什么时候生成、拿什么生成在 {@link ChatAppService}，
 * 循环怎么跑在 {@link ChatToolLoop}）。决策侧给首轮 user 消息（历史 / 偏好 / 问题），生成侧给
 * system + 多轮历史 + 末尾带召回物的当前消息。
 * <p>
 * 两条必须守住的约定：历史按原始角色传多消息 —— 跨轮前缀稳定，供应商的上下文缓存折扣才有效；不可信内容一律进标签块，
 * 且进块前过 {@link UntrustedTextSanitizer#stripTags}（两侧都要剥：决策侧决定调哪个工具）。
 */
final class ChatPromptAssembler {

    private ChatPromptAssembler() {}

    static List<Message> assemble(
            String systemPrompt,
            String question,
            List<ChatTurn> history,
            List<UserPreference> prefs,
            ChatToolLoop.Result run) {
        List<Message> messages = new ArrayList<>(history.size() + 2);
        messages.add(new SystemMessage(systemPrompt));
        for (ChatTurn turn : history) {
            messages.add(turn.role().isUser() ? new UserMessage(turn.content()) : new AssistantMessage(turn.content()));
        }
        messages.add(new UserMessage(buildCurrentUserMessage(question, prefs, run)));
        return messages;
    }

    /**
     * 决策侧首条 user 消息 — 每请求固定、全部轮次共享：改一个字节这轮的 KV cache 就作废。块序按
     * 「已写字节不再重写」排：历史追加式增长（跨轮前缀逐字节复用）→ 偏好少变 → 问题每轮必变，殿后兼取「数据在前、
     * 任务在后」。三个分量剥掉标签形态后统一进块（与生成侧同形）—— 这条上下文决定调哪个工具，散文小标题能被块内
     * 用户文本仿写，剥掉后仿不出来。
     */
    static String decisionMessage(String question, List<ChatTurn> history, List<UserPreference> prefs) {
        String historyText = UntrustedTextSanitizer.stripTags(formatHistory(history));
        String preferencesText = UntrustedTextSanitizer.stripTags(UserPreference.format(prefs));
        String questionText = UntrustedTextSanitizer.stripTags(question);
        return """
                <history>
                %s
                </history>

                <user_preferences>
                %s
                </user_preferences>

                <user_question>
                %s
                </user_question>
                """.formatted(historyText, preferencesText, questionText);
    }

    private static String formatHistory(List<ChatTurn> history) {
        if (history.isEmpty()) {
            return "(无)";
        }
        return history.stream()
                .map(turn -> (turn.role().isUser() ? "用户" : "助手") + ": " + turn.content())
                .collect(Collectors.joining("\n"));
    }

    private static String buildCurrentUserMessage(
            String question, List<UserPreference> prefs, ChatToolLoop.Result run) {
        String questionText = UntrustedTextSanitizer.stripTags(question);
        String preferencesText = UntrustedTextSanitizer.stripTags(UserPreference.format(prefs));
        String knowledgeText = UntrustedTextSanitizer.stripTags(KnowledgeHit.format(run.knowledgeHits()));
        String productText = UntrustedTextSanitizer.stripTags(formatProductHits(run.productHits()));
        String detailText = UntrustedTextSanitizer.stripTags(formatProductDetails(run.details()));
        return """
                <user_question>
                %s
                </user_question>

                <user_preferences>
                %s
                </user_preferences>

                <knowledge_hits>
                %s
                </knowledge_hits>

                <product_hits>
                %s
                </product_hits>

                <product_details>
                %s
                </product_details>
                """.formatted(questionText, preferencesText, knowledgeText, productText, detailText);
    }

    /** 商品块带 id 与价格：提示词已硬约束不得编造商品与数字，这里把可核对的 id 显式给到，让约束有据可依。 */
    private static String formatProductHits(List<ProductHit> productHits) {
        if (productHits.isEmpty()) {
            return "(无可推荐商品)";
        }
        var sb = new StringBuilder();
        for (ProductHit product : productHits) {
            sb.append("[%s] %s | ¥%s | %s | %s\n"
                    .formatted(
                            product.productId(),
                            product.title(),
                            product.price() == null
                                    ? "面议"
                                    : product.price().stripTrailingZeros().toPlainString(),
                            product.categoryName() == null ? "未分类" : product.categoryName(),
                            product.conditionDesc() == null ? "成色未标注" : product.conditionDesc()));
        }
        return sb.toString();
    }

    /** 详情块承接 product_detail 轮次的观察：描述全文进 prompt，推荐理由才有据可写（商品块只有一行摘要）。 */
    private static String formatProductDetails(List<ProductDetail> details) {
        if (details.isEmpty()) {
            return "(无)";
        }
        var sb = new StringBuilder();
        for (ProductDetail detail : details) {
            sb.append("[%s] %s\n描述：%s\n"
                    .formatted(
                            detail.productId(),
                            detail.title(),
                            detail.description() == null ? "无描述" : detail.description()));
        }
        return sb.toString();
    }
}
