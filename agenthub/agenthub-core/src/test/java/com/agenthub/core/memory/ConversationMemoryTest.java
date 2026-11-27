package com.agenthub.core.memory;

import com.agenthub.core.memory.ConversationMemory.Options;
import com.agenthub.core.memory.ConversationMemory.Snapshot;
import com.agenthub.core.memory.Turn.Role;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("ConversationMemory 三级会话记忆")
class ConversationMemoryTest {

    private static final TokenEstimator ESTIMATOR = TokenEstimator.defaults();

    /** 记录调用轨迹的假摘要器，用来断言"什么时候折叠、折叠了几轮、旧摘要有没有传进去"。 */
    private static final class RecordingSummarizer implements Summarizer {

        private final List<String> previousSummaries = new ArrayList<>();
        private final List<Integer> batchSizes = new ArrayList<>();
        private boolean failNext;
        private String nextResult;

        @Override
        public String summarize(String previousSummary, List<Turn> turnsToFold) {
            previousSummaries.add(previousSummary);
            batchSizes.add(turnsToFold.size());
            if (failNext) {
                failNext = false;
                throw new IllegalStateException("模型限流");
            }
            if (nextResult != null) {
                String r = nextResult;
                nextResult = null;
                return r;
            }
            return "累计折叠 " + turnsToFold.size() + " 轮";
        }
    }

    private static String text(String unit, int length) {
        return unit.repeat(length);
    }

    private static ConversationMemory memory(Options options, Summarizer summarizer) {
        return new ConversationMemory(ESTIMATOR, summarizer, Recaller.keywordOverlap(), options);
    }

    @Nested
    @DisplayName("一级：原文窗口淘汰")
    class WindowEviction {

        @Test
        @DisplayName("窗口超出预算时从最旧的开始淘汰，最新的若干轮永远留着")
        void evictsOldestFirst() {
            // 窗口预算 100，每轮 30 token：只能容下 3 轮
            Options options = new Options(100, 10_000, 100, 0, 50, 200);
            ConversationMemory memory = memory(options, new RecordingSummarizer());

            for (int i = 0; i < 10; i++) {
                memory.append(Role.USER, text("甲", 30) + i, i);
            }

            assertThat(memory.windowSize()).isEqualTo(3);
            assertThat(memory.windowTokens()).isLessThanOrEqualTo(100);
            assertThat(memory.archiveSize()).as("被淘汰的 7 轮应进入归档").isEqualTo(7);
        }

        @Test
        @DisplayName("归档超过上限时丢弃最旧的，因为它们的摘要还在")
        void archiveIsBounded() {
            Options options = new Options(30, 10_000, 5, 0, 50, 200);
            ConversationMemory memory = memory(options, new RecordingSummarizer());

            for (int i = 0; i < 20; i++) {
                memory.append(Role.USER, text("甲", 30), i);
            }

            assertThat(memory.archiveSize()).as("归档上限 5，绝不能无限增长").isEqualTo(5);
        }

        @Test
        @DisplayName("单轮就超过整个窗口预算时，窗口也至少留 1 轮，不会被清空")
        void windowNeverEmptied() {
            Options options = new Options(100, 10_000, 100, 0, 50, 200);
            ConversationMemory memory = memory(options, new RecordingSummarizer());

            memory.append(Role.TOOL, text("丁", 500), 0);

            assertThat(memory.windowSize()).isEqualTo(1);
            assertThat(memory.windowTokens())
                    .as("单条超大轮次会让窗口账目暂时超预算，这是刻意的")
                    .isEqualTo(500);
        }
    }

    @Nested
    @DisplayName("二级：滚动摘要")
    class RollingSummary {

        @Test
        @DisplayName("待折叠轮次攒够一批才调模型，旧摘要会被传进去做增量合并")
        void foldsInBatchesAndPassesPreviousSummary() {
            Options options = new Options(60, 50, 100, 0, 50, 120);
            RecordingSummarizer summarizer = new RecordingSummarizer();
            ConversationMemory memory = memory(options, summarizer);

            for (int i = 0; i < 4; i++) {
                memory.append(Role.USER, text("甲", 30), i);
            }

            assertThat(summarizer.batchSizes).as("只应触发一次摘要，批次里 2 轮").containsExactly(2);
            assertThat(summarizer.previousSummaries).as("首次摘要是没有旧摘要的").containsExactly(
                    (String) null);
            assertThat(memory.summary()).isEqualTo("累计折叠 2 轮");
            assertThat(memory.foldsDone()).isEqualTo(1);
            assertThat(memory.pendingFoldSize()).as("折叠完成后待折叠区应清空").isZero();
        }

        @Test
        @DisplayName("下一批折叠时会把上一版摘要一起传进去，做增量而不是重算")
        void secondFoldCarriesPreviousSummary() {
            Options options = new Options(60, 50, 100, 0, 50, 120);
            RecordingSummarizer summarizer = new RecordingSummarizer();
            ConversationMemory memory = memory(options, summarizer);

            for (int i = 0; i < 8; i++) {
                memory.append(Role.USER, text("甲", 30), i);
            }

            assertThat(summarizer.batchSizes.size()).isGreaterThanOrEqualTo(2);
            assertThat(summarizer.previousSummaries.get(0)).isNull();
            assertThat(summarizer.previousSummaries.get(1))
                    .as("第二次折叠必须拿到上一版摘要，否则等于每轮重算历史")
                    .isNotNull()
                    .startsWith("累计折叠");
        }

        @Test
        @DisplayName("摘要失败时不丢历史：待折叠轮次原样保留，下轮重试才成功")
        void summarizeFailureKeepsHistory() {
            Options options = new Options(60, 50, 100, 0, 50, 120);
            RecordingSummarizer summarizer = new RecordingSummarizer();
            ConversationMemory memory = memory(options, summarizer);

            for (int i = 0; i < 3; i++) {
                memory.append(Role.USER, text("甲", 30), i);
            }
            assertThat(memory.pendingFoldSize()).isEqualTo(1);

            summarizer.failNext = true;
            memory.append(Role.USER, text("甲", 30), 3);

            assertThat(memory.summarizeFailures()).isEqualTo(1);
            assertThat(memory.summary()).as("摘要没生成就不该写入").isNull();
            assertThat(memory.pendingFoldSize())
                    .as("待折叠轮次必须原样保留，否则这几轮历史永久蒸发")
                    .isEqualTo(2);
            assertThat(memory.foldsDone()).isZero();

            // 再补一轮，累计够批量后重试成功
            memory.append(Role.USER, text("甲", 30), 4);

            assertThat(memory.summary()).isNotNull();
            assertThat(memory.foldsDone()).isEqualTo(1);
            assertThat(memory.pendingFoldSize()).isZero();
            assertThat(memory.summarizeFailures()).as("失败计数保留供监控告警").isEqualTo(1);
        }

        @Test
        @DisplayName("摘要器返回空白也视为失败，不能把摘要清成空")
        void blankSummaryTreatedAsFailure() {
            Options options = new Options(60, 50, 100, 0, 50, 120);
            RecordingSummarizer summarizer = new RecordingSummarizer();
            ConversationMemory memory = memory(options, summarizer);

            for (int i = 0; i < 3; i++) {
                memory.append(Role.USER, text("甲", 30), i);
            }
            summarizer.nextResult = "   ";
            memory.append(Role.USER, text("甲", 30), 3);

            assertThat(memory.summary()).isNull();
            assertThat(memory.summarizeFailures()).isEqualTo(1);
            assertThat(memory.pendingFoldSize()).isEqualTo(2);
        }
    }

    @Nested
    @DisplayName("三级：归档按需召回")
    class Recall {

        @Test
        @DisplayName("只召回与当前问题相关的归档轮次")
        void recallsOnlyRelevantTurns() {
            // 窗口预算极小 -> 每轮都被挤进归档
            Options options = new Options(10, 10_000, 50, 2, 10, 50);
            ConversationMemory memory = memory(options, new RecordingSummarizer());

            memory.append(Role.USER, "订单号基因法把分片写进订单号", 1);
            memory.append(Role.USER, "今天天气不错适合出门", 2);
            memory.append(Role.USER, "再随便说点别的无关内容", 3);

            assertThat(memory.archiveSize()).isEqualTo(2);

            Snapshot snapshot = memory.snapshot("订单号相关的规则是什么");

            assertThat(snapshot.recalled()).hasSize(1);
            assertThat(snapshot.recalled().get(0).content()).contains("基因法");
        }

        @Test
        @DisplayName("问题完全不相关时召回为空，不会硬塞历史进来")
        void noRecallWhenIrrelevant() {
            Options options = new Options(10, 10_000, 50, 2, 10, 50);
            ConversationMemory memory = memory(options, new RecordingSummarizer());

            memory.append(Role.USER, "订单号基因法把分片写进订单号", 1);
            memory.append(Role.USER, "库存三段式要防止超卖", 2);

            Snapshot snapshot = memory.snapshot("zzz qqq");

            assertThat(snapshot.recalled()).isEmpty();
        }

        @Test
        @DisplayName("recallTopK 为 0 时不召回，用于关闭第三级的场景")
        void recallCanBeDisabled() {
            Options options = new Options(10, 10_000, 50, 0, 10, 50);
            ConversationMemory memory = memory(options, new RecordingSummarizer());

            memory.append(Role.USER, "订单号基因法把分片写进订单号", 1);
            memory.append(Role.USER, "库存三段式要防止超卖", 2);

            assertThat(memory.snapshot("订单号").recalled()).isEmpty();
        }
    }

    @Nested
    @DisplayName("快照装配与预算")
    class SnapshotAssembly {

        @Test
        @DisplayName("快照总 token 数不超过总预算，且最新的对话一定在里面")
        void respectsTotalBudgetAndKeepsNewest() {
            Options options = new Options(100, 10_000, 100, 2, 50, 200);
            ConversationMemory memory = memory(options, new RecordingSummarizer());

            for (int i = 0; i < 12; i++) {
                memory.append(Role.USER, text("甲", 30) + "第" + i + "轮", i);
            }

            Snapshot snapshot = memory.snapshot("第 11 轮");

            assertThat(snapshot.estimatedTokens()).isLessThanOrEqualTo(200);
            assertThat(snapshot.window()).isNotEmpty();
            assertThat(snapshot.window().get(snapshot.window().size() - 1).content())
                    .as("最新一轮必须在窗口里，否则模型会不知道用户刚说了什么")
                    .contains("第11轮");
        }

        @Test
        @DisplayName("摘要超预算时头尾保留式截断，并标记 truncated")
        void summaryIsTruncated() {
            Options options = new Options(50, 50, 100, 0, 20, 100);
            RecordingSummarizer summarizer = new RecordingSummarizer();
            ConversationMemory memory = memory(options, summarizer);

            for (int i = 0; i < 2; i++) {
                memory.append(Role.USER, text("甲", 30), i);
            }
            summarizer.nextResult = text("字", 100);
            for (int i = 2; i < 4; i++) {
                memory.append(Role.USER, text("甲", 30), i);
            }

            assertThat(memory.summary()).hasSize(100);

            Snapshot snapshot = memory.snapshot("随便问问");

            assertThat(snapshot.summary()).isNotNull();
            assertThat(ESTIMATOR.estimate(snapshot.summary()))
                    .as("快照里的摘要必须被裁到摘要预留额度内")
                    .isLessThanOrEqualTo(20);
            assertThat(snapshot.summary()).contains("已省略");
            assertThat(snapshot.truncated()).isTrue();
        }

        @Test
        @DisplayName("单条超大轮次在快照里被内容级截断，而不是整条丢弃")
        void oversizedTurnIsTruncatedNotDropped() {
            Options options = new Options(50, 10_000, 100, 0, 50, 100);
            ConversationMemory memory = memory(options, new RecordingSummarizer());

            memory.append(Role.TOOL, text("丁", 1_000), 0);

            Snapshot snapshot = memory.snapshot("继续");

            assertThat(snapshot.window()).hasSize(1);
            assertThat(snapshot.window().get(0).content().length()).isLessThan(1_000);
            assertThat(snapshot.truncated()).isTrue();
            assertThat(snapshot.estimatedTokens()).isLessThanOrEqualTo(100);
        }

        @Test
        @DisplayName("snapshot 不改动任何状态，连续调用结果一致（幂等读取）")
        void snapshotIsIdempotent() {
            Options options = new Options(100, 10_000, 100, 2, 50, 200);
            ConversationMemory memory = memory(options, new RecordingSummarizer());

            for (int i = 0; i < 8; i++) {
                memory.append(Role.USER, "订单号第 " + i + " 轮讨论", i);
            }

            Snapshot first = memory.snapshot("订单号");
            Snapshot second = memory.snapshot("订单号");

            assertThat(second.estimatedTokens()).isEqualTo(first.estimatedTokens());
            assertThat(second.render()).isEqualTo(first.render());
            assertThat(memory.windowSize()).as("读取不该改变窗口").isEqualTo(8);
            assertThat(memory.archiveSize()).isZero();
        }

        @Test
        @DisplayName("render 只输出有内容的段落，不产生空标题")
        void renderSkipsEmptySections() {
            Options options = new Options(100, 10_000, 100, 0, 50, 200);
            ConversationMemory memory = memory(options, new RecordingSummarizer());
            memory.append(Role.USER, "只有窗口，没有摘要也没有召回", 1);

            String rendered = memory.snapshot("x").render();

            assertThat(rendered).contains("【最近对话】").contains("只有窗口");
            assertThat(rendered).doesNotContain("【历史摘要】").doesNotContain("【相关历史片段】");
        }
    }

    @Nested
    @DisplayName("截断策略与参数校验")
    class TruncationAndValidation {

        @Test
        @DisplayName("截断保留头部与尾部，末尾的结论不会被切掉")
        void truncateKeepsHeadAndTail() {
            Options options = new Options(100, 10_000, 100, 0, 50, 200);
            ConversationMemory memory = memory(options, new RecordingSummarizer());
            String content = text("头", 296) + "末尾结论";

            String truncated = memory.truncateToTokens(content, 50);

            assertThat(truncated.length()).isLessThan(content.length());
            assertThat(truncated).startsWith("头").endsWith("末尾结论");
            assertThat(ESTIMATOR.estimate(truncated)).isLessThanOrEqualTo(50);
        }

        @Test
        @DisplayName("预算小到放不下省略标记时，退化为纯头部截取且仍满足预算")
        void truncateExtremeSmallBudget() {
            Options options = new Options(100, 10_000, 100, 0, 50, 200);
            ConversationMemory memory = memory(options, new RecordingSummarizer());
            String content = text("字", 500);

            for (int budget = 1; budget <= 30; budget++) {
                String truncated = memory.truncateToTokens(content, budget);
                assertThat(ESTIMATOR.estimate(truncated))
                        .as("预算 %d 时也必须满足上限", budget)
                        .isLessThanOrEqualTo(budget);
            }
        }

        @Test
        @DisplayName("token 估算：中文按字、拉丁按 4 字符，且不为空串算出正数")
        void estimatorBasics() {
            assertThat(ESTIMATOR.estimate(null)).isZero();
            assertThat(ESTIMATOR.estimate("")).isZero();
            assertThat(ESTIMATOR.estimate("订单号")).isEqualTo(3);
            assertThat(ESTIMATOR.estimate("order")).isEqualTo(2);
            // "订单号" 3 字 + " abcd" 共 5 个拉丁字符 -> ceil(5/4)=2
            assertThat(ESTIMATOR.estimate("订单号 abcd")).isEqualTo(5);
        }

        @Test
        @DisplayName("窗口预留与摘要预支之和超过总预算直接拒绝，让饿死某一级成为不可能")
        void budgetOvercommitRejected() {
            assertThatThrownBy(() -> new Options(800, 100, 100, 1, 400, 1_000))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("不得超过总预算");
            assertThatThrownBy(() -> new Options(0, 100, 100, 1, 400, 1_000))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new Options(100, 0, 100, 1, 400, 1_000))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("clear 把三级全部清空")
        void clearResetsEverything() {
            Options options = new Options(60, 50, 100, 2, 50, 120);
            ConversationMemory memory = memory(options, new RecordingSummarizer());

            for (int i = 0; i < 6; i++) {
                memory.append(Role.USER, text("甲", 30), i);
            }
            assertThat(memory.summary()).isNotNull();

            memory.clear();

            assertThat(memory.summary()).isNull();
            assertThat(memory.windowSize()).isZero();
            assertThat(memory.archiveSize()).isZero();
            assertThat(memory.pendingFoldSize()).isZero();
            assertThat(memory.windowTokens()).isZero();
            assertThat(memory.snapshot("x").render()).isEmpty();
        }
    }
}
