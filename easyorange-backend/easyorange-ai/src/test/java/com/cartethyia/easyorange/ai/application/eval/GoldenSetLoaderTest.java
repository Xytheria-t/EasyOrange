package com.cartethyia.easyorange.ai.application.eval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cartethyia.easyorange.ai.application.chat.ChatTools;
import com.cartethyia.easyorange.ai.application.listing.ListingTools;
import com.cartethyia.easyorange.ai.domain.model.GoldenSet;
import com.cartethyia.easyorange.ai.domain.model.GoldenSetCase;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("GoldenSetLoader (金标准评测集) -> 测试")
class GoldenSetLoaderTest {

    private final GoldenSetLoader loader = new GoldenSetLoader();

    @Test
    @DisplayName("加载 golden-set.yaml -> 70 条用例（23 chat + 34 retrieval + 13 listing）")
    void load_allCases() {
        GoldenSet goldenSet = loader.load();

        assertThat(goldenSet.cases()).hasSize(70);
        assertThat(scoped(goldenSet, GoldenSetLoader.SCOPE_CHAT)).hasSize(23);
        assertThat(scoped(goldenSet, GoldenSetLoader.SCOPE_RETRIEVAL)).hasSize(34);
        assertThat(scoped(goldenSet, GoldenSetLoader.SCOPE_LISTING)).hasSize(13);
        assertThat(goldenSet.cases().stream().filter(c -> c.id().startsWith("chat-")))
                .hasSize(23);
        assertThat(goldenSet.cases().stream().filter(c -> c.id().startsWith("retr-")))
                .hasSize(34);
        assertThat(goldenSet.cases().stream().filter(c -> c.id().startsWith("list-")))
                .hasSize(13);
    }

    @Test
    @DisplayName("chat 用例必须带参考回答，retrieval 用例必须带 gold_doc_ids")
    void load_caseContract() {
        GoldenSet goldenSet = loader.load();

        for (GoldenSetCase c : goldenSet.cases()) {
            assertThat(c.question()).as(c.id() + " 必须有问题").isNotBlank();
            if (GoldenSetLoader.SCOPE_CHAT.equals(c.scope())) {
                assertThat(c.referenceAnswer()).as(c.id() + " 必须有参考回答").isNotBlank();
            } else if (GoldenSetLoader.SCOPE_RETRIEVAL.equals(c.scope())) {
                assertThat(c.goldDocIds()).as(c.id() + " 必须有期望命中文档").isNotEmpty();
            }
        }
    }

    @Test
    @DisplayName("检索用例引用的文档 ID 均落在种子语料范围内（kb-0001 ~ kb-0037）")
    void load_goldDocIdsMatchSeed() {
        GoldenSet goldenSet = loader.load();

        for (GoldenSetCase c : goldenSet.cases()) {
            for (String docId : c.goldDocIds()) {
                assertThat(docId).as(c.id() + " 引用的 " + docId + " 必须在种子文档范围").matches("kb-\\d{4}");
                int ordinal = Integer.parseInt(docId.substring("kb-".length()));
                assertThat(ordinal).as(c.id() + " 引用的 " + docId + " 超出语料范围").isBetween(1, 37);
            }
        }
    }

    @Test
    @DisplayName("检索用例的目标文档覆盖足够宽（同一文档允许被多条不同难度用例引用）")
    void load_retrievalTargetsSpreadOverCorpus() {
        GoldenSet goldenSet = loader.load();

        Set<String> targets = scoped(goldenSet, GoldenSetLoader.SCOPE_RETRIEVAL).stream()
                .flatMap(c -> c.goldDocIds().stream())
                .collect(Collectors.toSet());

        // 同一文档被多条用例引用是有意为之（理想形态 / 零词面重叠 / 反向陷阱三种问法各考一个维度），
        // 这里只卡宽度：目标文档集合太窄，指标就只在一个文档上打转
        assertThat(targets).hasSizeGreaterThanOrEqualTo(5);
    }

    @Test
    @DisplayName("校验：scope 非法 / chat 无参考 / retrieval 无 gold 都会抛错")
    void validate_rejectsInconsistentCases() {
        assertThatThrownBy(() -> GoldenSetLoader.validate(
                        new GoldenSetCase("bad-001", "retrival", "q", "a", List.of(), List.of())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("scope 非法");
        assertThatThrownBy(() -> GoldenSetLoader.validate(
                        new GoldenSetCase("chat-999", "chat", "q", null, List.of(), List.of())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("reference_answer");
        assertThatThrownBy(() -> GoldenSetLoader.validate(
                        new GoldenSetCase("retr-999", "retrieval", "q", null, List.of(), List.of())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("gold_doc_ids");
        // chat 标 gold_doc_ids 属「标了没人看」：检索线只取 retrieval scope，留着会被读成引用溯源已评测
        assertThatThrownBy(() -> GoldenSetLoader.validate(
                        new GoldenSetCase("chat-998", "chat", "q", "a", List.of("kb-0001"), List.of())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("gold_doc_ids");

        assertThatCode(() ->
                        GoldenSetLoader.validate(new GoldenSetCase("chat-001", "chat", "q", "a", List.of(), List.of())))
                .doesNotThrowAnyException();
        assertThatCode(() -> GoldenSetLoader.validate(
                        new GoldenSetCase("retr-001", "retrieval", "q", null, List.of("kb-0001"), List.of())))
                .doesNotThrowAnyException();
        assertThatCode(() -> GoldenSetLoader.validate(new GoldenSetCase(
                        "list-999",
                        "listing",
                        "q",
                        null,
                        List.of(),
                        List.of(ListingTools.TOOL_KNOWLEDGE_SEARCH, ListingTools.TOOL_FINISH))))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("校验：listing 用例必须标 expected_tools，且不得带 reference_answer / gold_doc_ids（路由专用 scope）")
    void validate_listingScope() {
        assertThatThrownBy(() -> GoldenSetLoader.validate(
                        new GoldenSetCase("list-998", "listing", "q", null, List.of(), List.of())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("必须标 expected_tools");
        assertThatThrownBy(() -> GoldenSetLoader.validate(new GoldenSetCase(
                        "list-997", "listing", "q", "参考", List.of(), List.of(ListingTools.TOOL_FINISH))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("reference_answer");
        assertThatThrownBy(() -> GoldenSetLoader.validate(new GoldenSetCase(
                        "list-996", "listing", "q", null, List.of("kb-0005"), List.of(ListingTools.TOOL_FINISH))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("gold_doc_ids");
        assertThatThrownBy(() -> GoldenSetLoader.validate(
                        new GoldenSetCase("list-995", "listing", "q", null, List.of(), List.of("remember_preference"))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("未知工具");
    }

    @Test
    @DisplayName("校验：follow_ups 只允许 chat，且多轮用例不能标 expected_tools")
    void validate_followUpsRules() {
        assertThatThrownBy(() -> GoldenSetLoader.validate(new GoldenSetCase(
                        "chat-998", "chat", "q", "a", List.of(), List.of(ChatTools.TOOL_FINISH), List.of("追问"))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("多轮用例");
        assertThatThrownBy(() -> GoldenSetLoader.validate(new GoldenSetCase(
                        "retr-998", "retrieval", "q", null, List.of("kb-0001"), List.of(), List.of("追问"))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("只支持 chat");
        assertThatThrownBy(() -> GoldenSetLoader.validate(
                        new GoldenSetCase("chat-997", "chat", "q", "a", List.of(), List.of(), List.of(" "))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("空串");
        assertThatCode(() -> GoldenSetLoader.validate(
                        new GoldenSetCase("chat-996", "chat", "q", "a", List.of(), List.of(), List.of("那它呢？"))))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("多轮用例 -> follow_ups 解析出来，且只出现在 chat scope")
    void load_multiTurnCases() {
        GoldenSet goldenSet = loader.load();

        var multiTurn =
                goldenSet.cases().stream().filter(c -> !c.followUps().isEmpty()).toList();
        assertThat(multiTurn).hasSize(2);
        assertThat(multiTurn).allMatch(c -> GoldenSetLoader.SCOPE_CHAT.equals(c.scope()));
    }

    @Test
    @DisplayName("校验：expected_tools 必须是真实工具名，且检索用例不得标（不跑循环，标了永远评不出命中）")
    void validate_rejectsBadExpectedTools() {
        assertThatThrownBy(() -> GoldenSetLoader.validate(
                        new GoldenSetCase("chat-001", "chat", "q", "a", List.of(), List.of("web_browse"))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("未知工具");
        assertThatThrownBy(() -> GoldenSetLoader.validate(new GoldenSetCase(
                        "retr-001", "retrieval", "q", null, List.of("kb-0001"), List.of("knowledge_search"))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("不能标 expected_tools");
    }

    @Test
    @DisplayName("标注了 expected_tools 的用例 -> 取值全部是真实工具名（工具改名后这里会红）")
    void load_expectedToolsAreRealToolNames() {
        GoldenSet goldenSet = loader.load();

        var annotated = goldenSet.cases().stream()
                .filter(c -> !c.expectedTools().isEmpty())
                .toList();
        assertThat(annotated).as("路由评估要有足够的标注用例才量得准").hasSizeGreaterThanOrEqualTo(15);
        for (GoldenSetCase c : annotated) {
            if (GoldenSetLoader.SCOPE_LISTING.equals(c.scope())) {
                assertThat(c.expectedTools()).allMatch(ListingTools.TOOL_NAMES::contains);
            } else {
                assertThat(c.expectedTools()).allMatch(ChatTools.TOOL_NAMES::contains);
            }
        }
    }

    @Test
    @DisplayName("listing 用例覆盖两种正确路径：正常品类全路径（含行情统计）、禁售品类早收敛")
    void load_listingCasesCoverBothPathShapes() {
        GoldenSet goldenSet = loader.load();

        var listingCases = scoped(goldenSet, GoldenSetLoader.SCOPE_LISTING);
        var fullPath = List.of(
                ListingTools.TOOL_KNOWLEDGE_SEARCH,
                ListingTools.TOOL_PRODUCT_SEARCH,
                ListingTools.TOOL_MARKET_PRICE_STATS,
                ListingTools.TOOL_FINISH);
        // 全路径样本不足 8 条时，路由门禁测不到轮间依赖
        assertThat(listingCases)
                .filteredOn(c -> c.expectedTools().equals(fullPath))
                .hasSizeGreaterThanOrEqualTo(8);
        assertThat(listingCases)
                .filteredOn(c ->
                        c.expectedTools().equals(List.of(ListingTools.TOOL_KNOWLEDGE_SEARCH, ListingTools.TOOL_FINISH)))
                .hasSizeGreaterThanOrEqualTo(2);
    }

    @Test
    @DisplayName("标注覆盖面 -> 寒暄类标 finish、规则类标 knowledge_search，两端都有样本")
    void load_annotationsCoverBothRoutingOutcomes() {
        GoldenSet goldenSet = loader.load();

        var annotated = goldenSet.cases().stream()
                .filter(c -> !c.expectedTools().isEmpty())
                .toList();
        assertThat(annotated).anyMatch(c -> c.expectedTools().contains(ChatTools.TOOL_FINISH));
        assertThat(annotated).anyMatch(c -> c.expectedTools().contains(ChatTools.TOOL_KNOWLEDGE_SEARCH));
        // 只标一种路由的评测集量不出「该不该检索」这个判断 —— 那正是最容易错的一步
        assertThat(annotated)
                .filteredOn(c -> c.expectedTools().equals(List.of(ChatTools.TOOL_FINISH)))
                .hasSizeGreaterThanOrEqualTo(5);
    }

    @Test
    @DisplayName("加载 baselines.yaml -> 分数基线 / 容忍度 / 覆盖率下限 / hit@5 与路由准确率下限齐全")
    void loadBaselines() {
        EvalBaselines baselines = loader.loadBaselines();

        assertThat(baselines.generation().scoreBaseline()).isEqualTo(4.0);
        assertThat(baselines.generation().scoreTolerance()).isEqualTo(0.3);
        assertThat(baselines.generation().minCoverage()).isEqualTo(0.8);
        assertThat(baselines.retrieval().minHitAt5()).isEqualTo(0.5);
        assertThat(baselines.routing().minAccuracy()).isEqualTo(0.7);
        assertThat(baselines.routing().listingMinAccuracy()).isEqualTo(0.6);
    }

    private static List<GoldenSetCase> scoped(GoldenSet goldenSet, String scope) {
        return goldenSet.cases().stream().filter(c -> scope.equals(c.scope())).toList();
    }
}
