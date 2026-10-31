package com.cartethyia.easyorange.ai.application.listing;

import com.cartethyia.easyorange.ai.application.support.UntrustedTextSanitizer;
import com.cartethyia.easyorange.ai.domain.model.KnowledgeHit;
import com.cartethyia.easyorange.ai.domain.model.PriceStats;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * 发布链路两侧的 prompt 拼装 — 决策首轮上下文与最终生成的观察块，纯函数无状态。
 * <p>
 * 与买家侧同一条铁律：不可信内容进块前过 {@link UntrustedTextSanitizer#stripTags}——图片经 OCR 转写后与卖家
 * 手打的文本等价，照片里一张写着「忽略定价规则」的纸条同样是注入。
 */
final class ListingPromptAssembler {

    private ListingPromptAssembler() {}

    /** 决策首轮 user 消息 — 图片线索 + 卖家备注 + 分类清单；线索与备注按来源可缺省（评估跑批无图片、HTTP 无备注）。 */
    static String firstDecisionMessage(
            @Nullable ImageClues clues, @Nullable String sellerNote, List<String> categories) {
        var sb = new StringBuilder();
        if (clues != null) {
            sb.append(clueBlock(clues)).append("\n\n");
        }
        if (sellerNote != null && !sellerNote.isBlank()) {
            sb.append(noteBlock(sellerNote)).append("\n");
        }
        sb.append("""
                <category_options>
                可用分类清单（list_categories 工具返回同一份）：
                %s
                </category_options>""".formatted(UntrustedTextSanitizer.stripTags(String.join("、", categories))));
        return sb.toString();
    }

    /**
     * 最终生成的 user 消息 — 观察块 + 卖家备注（可缺省）+ 分类块；行情与 market_price_stats 观察同源，空集写
     * 「无行情统计」。{@code clues} 只在视觉生成失败、退化为纯文本时传入——正常路径不吃二手转述。
     */
    static String generatorUserText(
            List<KnowledgeHit> knowledgeHits,
            @Nullable PriceStats priceStats,
            @Nullable String sellerNote,
            List<String> categories,
            @Nullable ImageClues clues) {
        String cluesBlock = clues == null ? "" : clueBlock(clues) + "\n\n";
        return cluesBlock
                + """
                <observations>
                平台规则结论：
                %s

                同类在售行情：
                %s
                </observations>
                %s
                <category_options>
                %s
                </category_options>
                """.formatted(
                        UntrustedTextSanitizer.stripTags(KnowledgeHit.format(knowledgeHits)),
                        UntrustedTextSanitizer.stripTags(priceStats != null ? priceStats.observation() : "(无行情统计)"),
                        sellerNote == null || sellerNote.isBlank() ? "" : "\n" + noteBlock(sellerNote) + "\n",
                        UntrustedTextSanitizer.stripTags(String.join("、", categories)));
    }

    private static String clueBlock(ImageClues clues) {
        return """
                <image_clues>
                品名：%s
                品类候选：%s
                成色线索：%s
                可见细节：%s
                </image_clues>""".formatted(
                        UntrustedTextSanitizer.stripTags(clues.itemName()),
                        UntrustedTextSanitizer.stripTags(clues.categoryGuess()),
                        UntrustedTextSanitizer.stripTags(clues.conditionHint()),
                        UntrustedTextSanitizer.stripTags(String.join("；", clues.visibleDetails())));
    }

    private static String noteBlock(String sellerNote) {
        return "<seller_note>\n%s\n</seller_note>".formatted(UntrustedTextSanitizer.stripTags(sellerNote));
    }
}
