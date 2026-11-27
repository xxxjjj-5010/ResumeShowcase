package com.agenthub.core.rag;

import com.agenthub.core.rag.TextChunker.Chunk;
import com.agenthub.core.rag.TextChunker.ChunkOptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("TextChunker 语义分块器")
class TextChunkerTest {

    /** 造一段指定长度的无标点文本。 */
    private static String run(String unit, int length) {
        return unit.repeat(length);
    }

    /** 断言块长的硬不变量：任何块（含 overlap 前缀）都不得超过 maxChars。 */
    private static void assertWithinLimit(List<Chunk> chunks, int maxChars) {
        for (Chunk c : chunks) {
            assertThat(c.text().length())
                    .as("第 %d 块长度必须 <= %d", c.index(), maxChars)
                    .isLessThanOrEqualTo(maxChars);
        }
    }

    /** 断言偏移量能精确还原原文，且块之间在原文上不重叠、严格递增。 */
    private static void assertOffsetsRestoreSource(List<Chunk> chunks, String normalized) {
        int previousEnd = -1;
        for (Chunk c : chunks) {
            assertThat(c.coreText())
                    .as("第 %d 块的 coreText 必须等于原文对应区间", c.index())
                    .isEqualTo(normalized.substring(c.startOffset(), c.endOffset()));
            assertThat(c.startOffset())
                    .as("第 %d 块不应与前一块在原文上重叠", c.index())
                    .isGreaterThanOrEqualTo(previousEnd);
            previousEnd = c.endOffset();
        }
    }

    @Nested
    @DisplayName("边界输入")
    class EdgeInputs {

        @Test
        @DisplayName("null / 空串 / 纯空白都返回空列表，不抛异常")
        void blankInputs() {
            assertThat(TextChunker.split(null)).isEmpty();
            assertThat(TextChunker.split("")).isEmpty();
            assertThat(TextChunker.split("   \n\n \t ")).isEmpty();
        }

        @Test
        @DisplayName("短文本就是一块，偏移量覆盖全文")
        void shortTextIsSingleChunk() {
            String text = "这是一段很短的说明文字。";
            List<Chunk> chunks = TextChunker.split(text);

            assertThat(chunks).hasSize(1);
            assertThat(chunks.get(0).text()).isEqualTo(text);
            assertThat(chunks.get(0).startOffset()).isZero();
            assertThat(chunks.get(0).endOffset()).isEqualTo(text.length());
            assertThat(chunks.get(0).overlapChars()).isZero();
            assertThat(chunks.get(0).index()).isZero();
        }

        @Test
        @DisplayName("CRLF 与零宽 BOM 被规范化，否则偏移量会整体错位")
        void normalization() {
            String raw = "\uFEFF第一段。\r\n\r\n第二段。";
            List<Chunk> chunks = TextChunker.split(raw);
            String normalized = TextChunker.normalize(raw);

            assertThat(normalized).doesNotContain("\r").doesNotContain("\uFEFF");
            assertOffsetsRestoreSource(chunks, normalized);
        }
    }

    @Nested
    @DisplayName("语义边界优先")
    class SemanticBoundaries {

        @Test
        @DisplayName("段落放得下时按段落切，段落之间的空行被保留在块内")
        void paragraphsBecomeChunks() {
            ChunkOptions options = new ChunkOptions(50, 0, 0);
            String text = run("甲", 30) + "\n\n" + run("乙", 30);

            List<Chunk> chunks = TextChunker.split(text, options);

            assertThat(chunks).hasSize(2);
            assertThat(chunks.get(0).coreText()).isEqualTo(run("甲", 30));
            assertThat(chunks.get(1).coreText()).isEqualTo(run("乙", 30));
            assertWithinLimit(chunks, 50);
        }

        @Test
        @DisplayName("超长段落退到句末标点切，每块都以句号收尾，不留半句话")
        void longParagraphSplitsAtSentenceEnd() {
            // 10 个句子，每句 50 字（49 字 + 句号）
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 10; i++) {
                sb.append(run("句", 49)).append('。');
            }
            String text = sb.toString();

            List<Chunk> chunks = TextChunker.split(text, new ChunkOptions(120, 0, 0));

            assertWithinLimit(chunks, 120);
            assertThat(chunks).hasSize(5);
            for (Chunk c : chunks) {
                assertThat(c.coreText())
                        .as("第 %d 块必须以句末标点收尾，不能被从句子中间切开", c.index())
                        .endsWith("。")
                        .hasSize(100);
            }
            assertOffsetsRestoreSource(chunks, TextChunker.normalize(text));
        }

        @Test
        @DisplayName("完全无标点的长串才硬切，且块数正好是向上取整")
        void punctuationFreeTextIsHardSplit() {
            String text = run("x", 5_000);
            ChunkOptions options = new ChunkOptions(800, 0, 0);

            List<Chunk> chunks = TextChunker.split(text, options);

            assertThat(chunks).hasSize(7);
            assertWithinLimit(chunks, 800);
            assertThat(chunks.get(0).coreLength()).isEqualTo(800);
            assertThat(chunks.get(6).coreLength()).isEqualTo(5_000 - 800 * 6);
            assertOffsetsRestoreSource(chunks, TextChunker.normalize(text));
        }

        @Test
        @DisplayName("硬切时会向前回退到最近的逗号/顿号，不切断词语")
        void hardSplitBacksOffToPunctuation() {
            // 300 字后有个逗号，再 300 字无标点；上限 400 -> 应切在逗号之后而不是第 400 字
            String text = run("甲", 300) + "，" + run("乙", 300);
            List<Chunk> chunks = TextChunker.split(text, new ChunkOptions(400, 0, 0));

            assertThat(chunks.get(0).coreText()).endsWith("，");
            assertThat(chunks.get(0).coreLength()).isEqualTo(301);
            assertWithinLimit(chunks, 400);
        }
    }

    @Nested
    @DisplayName("重叠窗口")
    class Overlap {

        @Test
        @DisplayName("相邻块前缀重叠，且重叠内容等于上一块的尾巴")
        void overlapPrefixRepeatsPreviousTail() {
            // 三段各 70 字，上限 100：每块只能装一段，于是每块都带 20 字重叠
            String text = run("甲", 70) + "\n\n" + run("乙", 70) + "\n\n" + run("丙", 70);
            ChunkOptions options = new ChunkOptions(100, 20, 0);

            List<Chunk> chunks = TextChunker.split(text, options);

            assertThat(chunks).hasSize(3);
            assertWithinLimit(chunks, 100);

            Chunk first = chunks.get(0);
            Chunk second = chunks.get(1);
            assertThat(first.overlapChars()).isZero();
            assertThat(second.overlapChars()).isEqualTo(20);
            assertThat(second.text())
                    .startsWith(first.text().substring(first.text().length() - 20))
                    .endsWith(run("乙", 70));
        }

        @Test
        @DisplayName("重叠前缀会向前对齐到句首，不会从半句话开始")
        void overlapAlignsToSentenceStart() {
            // 第一段：60 字 + 句号 + 10 字（共 71）；第二段 70 字
            String paragraph1 = run("结", 60) + "。" + run("尾", 10);
            String text = paragraph1 + "\n\n" + run("丙", 70);

            List<Chunk> chunks = TextChunker.split(text, new ChunkOptions(100, 20, 0));

            assertThat(chunks).hasSize(2);
            Chunk second = chunks.get(1);
            // 重叠窗口本应取 20 字，但句号只允许它从"尾"字开始，于是实际只有 10 字
            assertThat(second.overlapChars()).isEqualTo(10);
            assertThat(second.text()).startsWith(run("尾", 10));
            assertThat(second.coreText()).isEqualTo(run("丙", 70));
        }

        @Test
        @DisplayName("重叠不得把首段挤出上限：预算紧张时重叠自动收缩到 0")
        void overlapShrinksWhenBudgetIsTight() {
            // 段落长度正好等于 maxChars，没有任何余量给重叠
            String text = run("甲", 100) + "\n\n" + run("乙", 100);
            ChunkOptions options = new ChunkOptions(100, 20, 0);

            List<Chunk> chunks = TextChunker.split(text, options);

            assertThat(chunks).hasSize(2);
            assertThat(chunks).allSatisfy(c -> assertThat(c.overlapChars()).isZero());
            assertWithinLimit(chunks, 100);
        }

        @Test
        @DisplayName("块太小且后面还有内容时，会放弃重叠把下一段并进来")
        void tinyChunkFallsBackWithoutOverlap() {
            // 甲 70 -> 第一块；乙 40 单独成块会小于 minChunkChars=60，
            // 于是第二块放弃 40 字重叠，把乙+丙（82 字）一起装下
            String text = run("甲", 70) + "\n\n" + run("乙", 40) + "\n\n" + run("丙", 40);
            ChunkOptions options = new ChunkOptions(100, 40, 60);

            List<Chunk> chunks = TextChunker.split(text, options);

            assertThat(chunks).hasSize(2);
            assertThat(chunks.get(0).coreText()).isEqualTo(run("甲", 70));
            assertThat(chunks.get(1).overlapChars()).as("回退后不应再带重叠").isZero();
            assertThat(chunks.get(1).coreText()).isEqualTo(run("乙", 40) + "\n\n" + run("丙", 40));
            assertThat(chunks.get(1).coreLength()).isGreaterThan(60);
            assertWithinLimit(chunks, 100);
        }
    }

    @Nested
    @DisplayName("结构与不变量")
    class Invariants {

        private static final String DOCUMENT = """
                # 订单号设计

                订单号由时间戳、分片基因与序列三部分组成，共 22 位纯数字。

                ## 为什么用基因法

                订单表按 userId 分库分表。若订单号里不带分片信息，用订单号查订单就必须广播到全部分片。
                基因法把分片序号直接写进订单号，查询退化成一次主键点查。代价是分片数变更后老号会"过期"。

                ## 唯一性

                时间戳精确到毫秒，同毫秒内序列递增；多实例部署时序列必须换成 Redis 全局发号器。
                序列耗尽时抛可重试异常，绝不回绕。
                """;

        @Test
        @DisplayName("真实文档：块长有界、偏移可还原、索引连续")
        void realWorldDocument() {
            String normalized = TextChunker.normalize(DOCUMENT);
            List<Chunk> chunks = TextChunker.split(DOCUMENT, new ChunkOptions(120, 20, 40));

            assertThat(chunks).isNotEmpty();
            assertWithinLimit(chunks, 120);
            assertOffsetsRestoreSource(chunks, normalized);
            for (int i = 0; i < chunks.size(); i++) {
                assertThat(chunks.get(i).index()).isEqualTo(i);
            }
            // 全文的关键信息必须至少出现在某一块里，否则检索必然漏
            assertThat(chunks).anySatisfy(c -> assertThat(c.text()).contains("22 位纯数字"));
            assertThat(chunks).anySatisfy(c -> assertThat(c.text()).contains("可重试异常"));
        }

        @Test
        @DisplayName("同一输入重复切分结果完全一致（检索结果可复现的前提）")
        void deterministic() {
            List<Chunk> first = TextChunker.split(DOCUMENT, ChunkOptions.of(150));
            List<Chunk> second = TextChunker.split(DOCUMENT, ChunkOptions.of(150));

            List<String> firstTexts = new ArrayList<>();
            first.forEach(c -> firstTexts.add(c.index() + ":" + c.text() + "@" + c.startOffset()));
            List<String> secondTexts = new ArrayList<>();
            second.forEach(c -> secondTexts.add(c.index() + ":" + c.text() + "@" + c.startOffset()));

            assertThat(firstTexts).isEqualTo(secondTexts);
        }

        @Test
        @DisplayName("长度超过上限的文本，切出来的块数一定够多，不会丢内容")
        void noContentLoss() {
            String text = run("字", 3_000);
            List<Chunk> chunks = TextChunker.split(text, new ChunkOptions(200, 20, 50));

            assertWithinLimit(chunks, 200);
            int coreTotal = chunks.stream().mapToInt(Chunk::coreLength).sum();
            assertThat(coreTotal).as("各块核心长度之和应等于原文长度").isEqualTo(text.length());
        }
    }

    @Nested
    @DisplayName("参数校验")
    class Validation {

        @Test
        @DisplayName("重叠超过上限一半直接拒绝，否则相邻块几乎重复会霸榜检索结果")
        void overlapTooLargeRejected() {
            assertThatThrownBy(() -> new ChunkOptions(100, 50, 0))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("不得超过 maxChars 的一半");
            assertThat(new ChunkOptions(100, 49, 0).overlapChars()).isEqualTo(49);
        }

        @Test
        @DisplayName("非法数值一律拒绝")
        void illegalNumbers() {
            assertThatThrownBy(() -> new ChunkOptions(0, 0, 0)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new ChunkOptions(100, -1, 0)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new ChunkOptions(100, 10, -1)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> ChunkOptions.of(0)).isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("of(maxChars) 在极小 maxChars 下也能算出合法参数")
        void ofHandlesTinyMaxChars() {
            for (int maxChars = 1; maxChars <= 20; maxChars++) {
                ChunkOptions options = ChunkOptions.of(maxChars);
                assertThat(options.overlapChars() * 2).isLessThan(maxChars);
            }
        }
    }
}
