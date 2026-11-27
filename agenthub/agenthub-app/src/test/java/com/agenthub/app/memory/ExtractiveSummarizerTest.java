package com.agenthub.app.memory;

import com.agenthub.core.memory.TokenEstimator;
import com.agenthub.core.memory.Turn;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("抽取式摘要器：绝不空白 / 确定性 / 长度有界")
class ExtractiveSummarizerTest {

    private static final TokenEstimator ESTIMATOR = TokenEstimator.defaults();

    private static Turn turn(Turn.Role role, String content) {
        return Turn.of(role, content, 1L, ESTIMATOR);
    }

    private static List<Turn> turns(String... contents) {
        List<Turn> out = new ArrayList<>();
        for (int i = 0; i < contents.length; i++) {
            out.add(turn(i % 2 == 0 ? Turn.Role.USER : Turn.Role.ASSISTANT, contents[i]));
        }
        return out;
    }

    @Test
    @DisplayName("要点一：任何非空输入都不得返回空白 —— 空白会被上层当成失败并无限重试")
    void neverReturnsBlank() {
        int[] limits = {8, 12, 20, 60, 200, 5_000};
        List<List<Turn>> batches = List.of(
                turns("一问"),
                turns("一".repeat(500)),
                turns("用户问了一个很长很长的问题，长到远超摘要器的产出上限，用来验证兜底逻辑是否真的生效。",
                        "助手回答得也很长。".repeat(50)),
                turns("短", "也短"));

        for (int limit : limits) {
            ExtractiveSummarizer summarizer = new ExtractiveSummarizer(limit);
            for (List<Turn> batch : batches) {
                String summary = summarizer.summarize(null, batch);
                assertThat(summary)
                        .as("maxChars=%d 时返回了空白，等于告诉上层「摘要失败」", limit)
                        .isNotNull()
                        .isNotBlank();
            }
        }
    }

    @Test
    @DisplayName("要点二：产出长度恒不超过上限 —— 摘要本身也占 prompt 预算")
    void outputRespectsCharacterBudget() {
        // 起点是 8 而不是 1：造不出来的时候不该接受更小的配置，
        // 那条下界由 invalidLimitFailsFast 单独钉住（这里若从 1 起跑，两个用例互相矛盾）。
        for (int limit : new int[]{8, 10, 50, 120, 360}) {
            ExtractiveSummarizer summarizer = new ExtractiveSummarizer(limit);
            String summary = summarizer.summarize(
                    "此前有一段很长的摘要。".repeat(30),
                    turns("用户的第一个问题。", "助手的第一个回答。",
                            "用户的第二个问题。", "助手的第二个回答。"));
            assertThat(summary.length())
                    .as("maxChars=%d 时产出了 %d 个字符", limit, summary.length())
                    .isLessThanOrEqualTo(limit);
        }
    }

    @Test
    @DisplayName("要点三：确定性 —— 同一输入两次调用必须给出同一结果")
    void isDeterministic() {
        ExtractiveSummarizer summarizer = new ExtractiveSummarizer(200);
        List<Turn> batch = turns("问题一。", "回答一。", "问题二。", "回答二。");

        String first = summarizer.summarize("旧摘要", batch);
        String second = summarizer.summarize("旧摘要", batch);

        assertThat(first).isEqualTo(second);
    }

    @Test
    @DisplayName("空待折叠 -> 返回 null（显式失败），而不是捏造一段没有内容的摘要")
    void emptyInputIsAnExplicitFailure() {
        ExtractiveSummarizer summarizer = new ExtractiveSummarizer(200);
        assertThat(summarizer.summarize("旧摘要", List.of())).isNull();
        assertThat(summarizer.summarize("旧摘要", null)).isNull();
    }

    @Test
    @DisplayName("此前摘要被保留并标记来源，不会与新轮次混在一起")
    void previousSummaryIsKeptAndLabelled() {
        ExtractiveSummarizer summarizer = new ExtractiveSummarizer(200);

        String summary = summarizer.summarize("用户在开头说我们用的是 PG 不是 MySQL",
                turns("年假上限是多少天？"));

        assertThat(summary).contains("【此前摘要】").contains("PG");
        assertThat(summary).contains("【用户】").contains("年假上限是多少天？");
    }

    @Test
    @DisplayName("空间不足时先丢最旧的轮次，保住最新的")
    void dropsOldestTurnsFirst() {
        // 上限只够装下最近一两轮，此前摘要也要占一份
        ExtractiveSummarizer summarizer = new ExtractiveSummarizer(60);

        String summary = summarizer.summarize(null, turns(
                "最老的一轮内容，应当最先被丢掉。",
                "中间的一轮内容。",
                "最新的一轮内容，必须留下。"));

        assertThat(summary).contains("最新的一轮");
        assertThat(summary).doesNotContain("最老的一轮");
    }

    @Test
    @DisplayName("每轮取首句：句末标点处断开，换行也断")
    void firstSentenceStopsAtSentenceEnd() {
        assertThat(ExtractiveSummarizer.firstSentence("第一句。第二句。")).isEqualTo("第一句。");
        assertThat(ExtractiveSummarizer.firstSentence("问了一句？后面还有。")).isEqualTo("问了一句？");
        assertThat(ExtractiveSummarizer.firstSentence("第一行\n第二行")).isEqualTo("第一行");
        assertThat(ExtractiveSummarizer.firstSentence("没有标点的一整段话"))
                .isEqualTo("没有标点的一整段话");
    }

    @Test
    @DisplayName("超长首句会被截断，不会撑爆单行预算")
    void overlongFirstSentenceIsTruncated() {
        String sentence = "很长的一句话".repeat(40) + "。";
        String extracted = ExtractiveSummarizer.firstSentence(sentence);

        assertThat(extracted.length()).isLessThanOrEqualTo(80);
        assertThat(extracted).endsWith("…");
    }

    @Test
    @DisplayName("产出上限的边界：太小就拒绝配置，而不是每次对话静默失败")
    void invalidLimitFailsFast() {
        assertThatThrownBy(() -> new ExtractiveSummarizer(0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ExtractiveSummarizer(7))
                .as("7 个字符放不下「【用户】」加一个字，任何产出都是垃圾")
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(new ExtractiveSummarizer(8).maxChars()).isEqualTo(8);
    }
}
