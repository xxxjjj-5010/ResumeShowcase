package com.agenthub.core.memory;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("会话记忆的状态导出与导入")
class ConversationMemoryStateTest {

    /** 计数的摘要器。用来证明"恢复状态不会触发摘要"这件事。 */
    private static final class CountingSummarizer implements Summarizer {

        int calls;
        int lastBatchSize;

        @Override
        public String summarize(String previousSummary, List<Turn> turnsToFold) {
            calls++;
            lastBatchSize = turnsToFold.size();
            return "摘要# " + calls + "（本轮折叠 " + turnsToFold.size() + " 条）";
        }
    }

    private static final TokenEstimator ESTIMATOR = TokenEstimator.defaults();

    /** 窗口预算很小，好让几十轮很快就溢出、触发淘汰与折叠。 */
    private static ConversationMemory.Options smallWindow() {
        return new ConversationMemory.Options(60, 40, 200, 3, 100, 400);
    }

    private static Turn turn(Turn.Role role, String content, long at) {
        return Turn.of(role, content, at, ESTIMATOR);
    }

    /** 灌入若干轮，足以溢出窗口并完成至少一次折叠。 */
    private static ConversationMemory filled(CountingSummarizer summarizer) {
        ConversationMemory memory = ConversationMemory.withOptions(summarizer, smallWindow());
        for (int i = 0; i < 30; i++) {
            memory.append(turn(Turn.Role.USER, "第 " + i + " 个问题，内容大约二十个字符", 1_000L + i));
            memory.append(turn(Turn.Role.ASSISTANT, "第 " + i + " 个回答，内容大约二十个字符", 1_001L + i));
        }
        return memory;
    }

    @Nested
    @DisplayName("导入导出往返")
    class RoundTrip {

        @Test
        @DisplayName("导出再导入：三级内容与计数器完全一致，且不重新调用摘要器")
        void roundTripIsLosslessAndDoesNotSummarizeAgain() {
            CountingSummarizer summarizer = new CountingSummarizer();
            ConversationMemory source = filled(summarizer);
            assertThat(summarizer.calls).as("先确认这个场景真的折叠过，否则本用例证明不了什么").isPositive();
            int callsBeforeExport = summarizer.calls;

            ConversationMemory.State state = source.exportState();
            ConversationMemory restored = ConversationMemory.withOptions(summarizer, smallWindow());
            restored.importState(state);

            assertThat(summarizer.calls)
                    .as("导入状态触发了一次摘要调用 —— 这正是「存轮次重放」的做法必须避免的副作用："
                            + "摘要要花钱，且结果会漂移，于是重启服务等于悄悄改写历史")
                    .isEqualTo(callsBeforeExport);
            assertThat(restored.summary()).isEqualTo(source.summary());
            assertThat(restored.windowSize()).isEqualTo(source.windowSize());
            assertThat(restored.archiveSize()).isEqualTo(source.archiveSize());
            assertThat(restored.pendingFoldSize()).isEqualTo(source.pendingFoldSize());
            assertThat(restored.windowTokens()).isEqualTo(source.windowTokens());
            assertThat(restored.pendingFoldTokens()).isEqualTo(source.pendingFoldTokens());
            assertThat(restored.foldsDone()).isEqualTo(source.foldsDone());
            assertThat(restored.summarizeFailures()).isEqualTo(source.summarizeFailures());
        }

        @Test
        @DisplayName("恢复后的快照与恢复前逐字一致 —— 换实例不该让模型看到不同的上下文")
        void snapshotIsIdenticalAfterRestore() {
            ConversationMemory source = filled(new CountingSummarizer());
            String question = "年假上限是多少天";

            String before = source.snapshot(question).render();
            ConversationMemory restored = ConversationMemory.withOptions(new CountingSummarizer(), smallWindow());
            restored.importState(source.exportState());

            assertThat(restored.snapshot(question).render()).isEqualTo(before);
        }
    }

    @Nested
    @DisplayName("导入的语义")
    class ImportSemantics {

        @Test
        @DisplayName("导入是替换而不是追加")
        void importReplacesExistingContent() {
            ConversationMemory memory = ConversationMemory.withOptions(new CountingSummarizer(), smallWindow());
            memory.append(Turn.Role.USER, "旧内容", 1L);

            memory.importState(new ConversationMemory.State(null, List.of(), List.of(), List.of(), 0, 0));

            assertThat(memory.windowSize()).isZero();
            assertThat(memory.summary()).isNull();
        }

        @Test
        @DisplayName("导入不触发淘汰：超大窗口原样进来，下一次 append 才被裁")
        void importDoesNotEvict() {
            ConversationMemory.Options options = smallWindow();
            List<Turn> oversized = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                oversized.add(turn(Turn.Role.USER, "导入进来的第 " + i + " 条，大约二十个字符", 500L + i));
            }

            ConversationMemory memory = ConversationMemory.withOptions(new CountingSummarizer(), options);
            memory.importState(new ConversationMemory.State(null, oversized, List.of(), List.of(), 0, 0));

            assertThat(memory.windowSize()).as("导入是赋值，不做淘汰判断").isEqualTo(20);
            assertThat(memory.windowTokens()).isGreaterThan(options.windowTokenBudget());

            // 下一次真实写入才走淘汰链路 —— 淘汰逻辑只存在于一个地方
            memory.append(Turn.Role.USER, "新的一条", 999L);
            assertThat(memory.windowSize()).isLessThan(20);
            assertThat(memory.windowTokens())
                    .as("淘汰把窗口压回预算之内，而这一轮刚写进去的那条必须留着")
                    .isLessThanOrEqualTo(options.windowTokenBudget());
        }

        @Test
        @DisplayName("token 计数按当前估算器重算，不采信存储里的值")
        void derivedTokenCountsAreRecomputed() {
            // 存一个 token 数与内容不符的轮次：如果实现相信存储里的数字，
            // 预算账目就会与实际内容脱节，且永远不会被纠正。
            Turn liar = new Turn(Turn.Role.USER, "这是一条内容很长的提问，用来让估算值与谎报值明显不同", 1L, 0);
            ConversationMemory memory = ConversationMemory.withOptions(new CountingSummarizer(), smallWindow());

            memory.importState(new ConversationMemory.State(null, List.of(liar), List.of(), List.of(), 0, 0));

            assertThat(memory.windowTokens())
                    .as("按内容重算应当是正数，而不是存储里那个 0")
                    .isEqualTo(ESTIMATOR.estimate(liar.content()));
        }

        @Test
        @DisplayName("待折叠轮次原样恢复，且不会被立刻折进摘要")
        void pendingFoldIsRestoredWithoutFolding() {
            CountingSummarizer summarizer = new CountingSummarizer();
            ConversationMemory memory = ConversationMemory.withOptions(summarizer, smallWindow());
            List<Turn> pending = List.of(
                    turn(Turn.Role.USER, "待折叠的第一条", 1L),
                    turn(Turn.Role.ASSISTANT, "待折叠的第二条", 2L));

            memory.importState(new ConversationMemory.State(null, List.of(), List.of(), pending, 3, 1));

            assertThat(memory.pendingFoldSize()).isEqualTo(2);
            assertThat(memory.pendingFoldTokens()).isEqualTo(
                    ESTIMATOR.estimate("待折叠的第一条") + ESTIMATOR.estimate("待折叠的第二条"));
            assertThat(summarizer.calls).as("导入只赋值，不折叠").isZero();
            assertThat(memory.foldsDone()).as("计数器也要恢复，否则长期指标每次重启都归零").isEqualTo(3);
            assertThat(memory.summarizeFailures()).isEqualTo(1);
        }

        @Test
        @DisplayName("null 状态直接拒绝")
        void nullStateIsRejected() {
            ConversationMemory memory = ConversationMemory.withOptions(new CountingSummarizer(), smallWindow());
            assertThatThrownBy(() -> memory.importState(null))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Nested
    @DisplayName("状态自身的约束")
    class StateValidation {

        @Test
        @DisplayName("空状态可识别 —— 调用方据此省掉一次多余的反序列化与比较")
        void emptyStateIsRecognisable() {
            assertThat(new ConversationMemory.State(null, List.of(), List.of(), List.of(), 0, 0).isEmpty()).isTrue();
            assertThat(new ConversationMemory.State("有摘要", List.of(), List.of(), List.of(), 0, 0).isEmpty()).isFalse();
            assertThat(new ConversationMemory.State(null, List.of(turn(Turn.Role.USER, "x", 1L)),
                    List.of(), List.of(), 0, 0).isEmpty()).isFalse();
        }

        @Test
        @DisplayName("三个列表允许传 null，视为空 —— 反序列化缺失字段时不该炸")
        void nullListsBecomeEmpty() {
            ConversationMemory.State state = new ConversationMemory.State(null, null, null, null, 0, 0);
            assertThat(state.window()).isEmpty();
            assertThat(state.archive()).isEmpty();
            assertThat(state.pendingFold()).isEmpty();
        }

        @Test
        @DisplayName("计数器为负直接拒绝：它意味着状态已经不可信")
        void negativeCountersAreRejected() {
            assertThatThrownBy(() -> new ConversationMemory.State(null, List.of(), List.of(), List.of(), -1, 0))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new ConversationMemory.State(null, List.of(), List.of(), List.of(), 0, -1))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("导出的是快照：之后继续写入不会改动已导出的状态")
        void exportIsSnapshotNotView() {
            ConversationMemory memory = ConversationMemory.withOptions(new CountingSummarizer(), smallWindow());
            memory.append(Turn.Role.USER, "第一条", 1L);

            ConversationMemory.State snapshot = memory.exportState();
            int sizeAtExport = snapshot.window().size();
            memory.append(Turn.Role.USER, "第二条", 2L);

            assertThat(snapshot.window()).as("导出的列表必须是不可变的拷贝").hasSize(sizeAtExport);
            assertThatThrownBy(() -> snapshot.window().add(turn(Turn.Role.USER, "第三条", 3L)))
                    .isInstanceOf(UnsupportedOperationException.class);
        }
    }
}
