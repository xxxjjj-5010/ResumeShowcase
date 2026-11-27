package com.agenthub.core.rag;

import com.agenthub.core.rag.RrfFusion.FusedDoc;
import com.agenthub.core.rag.RrfFusion.RankedList;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

@DisplayName("RrfFusion 多路召回融合")
class RrfFusionTest {

    private static final int K = 60;

    /** 取出融合结果里的 docId 顺序，断言时比逐个 get 更直观。 */
    private static List<String> ids(List<FusedDoc> fused) {
        List<String> ids = new ArrayList<>(fused.size());
        fused.forEach(d -> ids.add(d.docId()));
        return ids;
    }

    @Nested
    @DisplayName("分数计算")
    class Scoring {

        @Test
        @DisplayName("单路时分数就是 1/(k+rank)")
        void singleListFormula() {
            List<FusedDoc> fused = RrfFusion.fuse(
                    List.of(RankedList.of("vector", List.of("a", "b"))), K, 10);

            assertThat(fused).hasSize(2);
            assertThat(fused.get(0).docId()).isEqualTo("a");
            assertThat(fused.get(0).score()).isCloseTo(1.0d / 61, within(1e-12));
            assertThat(fused.get(1).score()).isCloseTo(1.0d / 62, within(1e-12));
            assertThat(fused.get(0).hitCount()).isEqualTo(1);
            assertThat(fused.get(0).ranks()).containsExactly(Map.entry("vector", 1));
        }

        @Test
        @DisplayName("被两路同时召回的文档，分数是两路之和，稳超只被一路召回的")
        void multiRouteWins() {
            List<FusedDoc> fused = RrfFusion.fuse(List.of(
                    RankedList.of("vector", List.of("d1", "d2", "d3")),
                    RankedList.of("keyword", List.of("d1", "d3", "d2"))), K, 10);

            assertThat(ids(fused)).containsExactly("d1", "d2", "d3");
            assertThat(fused.get(0).docId()).isEqualTo("d1");
            assertThat(fused.get(0).score()).isCloseTo(2.0d / 61, within(1e-12));
            assertThat(fused.get(0).hitCount()).isEqualTo(2);
            assertThat(fused.get(0).ranks())
                    .containsEntry("vector", 1)
                    .containsEntry("keyword", 1);
            assertThat(fused.get(0).ranks()).hasSize(2);
        }

        @Test
        @DisplayName("两路都靠前胜过单路第一 —— 这正是 RRF 想表达的置信度")
        void consistencyBeatsSingleRoutePeak() {
            // good: 两路都排第 3；peak: 只在向量路排第 1，全文路完全没召回
            List<FusedDoc> fused = RrfFusion.fuse(List.of(
                    RankedList.of("vector", List.of("peak", "x1", "good")),
                    RankedList.of("keyword", List.of("y1", "y2", "good"))), K, 10);

            assertThat(fused.get(0).docId())
                    .as("两路一致命中的文档应压过只在单路拔尖的文档")
                    .isEqualTo("good");
        }

        @Test
        @DisplayName("权重会改变排序：给某一路加权后它的一号位胜出")
        void weightChangesRanking() {
            List<FusedDoc> equalWeight = RrfFusion.fuse(List.of(
                    new RankedList("vector", 1.0d, List.of("a", "b")),
                    new RankedList("keyword", 1.0d, List.of("b", "a"))), K, 10);
            assertThat(equalWeight.get(0).docId()).as("等权时完全对称，由 docId 字典序裁决").isEqualTo("a");

            List<FusedDoc> vectorHeavy = RrfFusion.fuse(List.of(
                    new RankedList("vector", 3.0d, List.of("a", "b")),
                    new RankedList("keyword", 1.0d, List.of("b", "a"))), K, 10);
            assertThat(vectorHeavy.get(0).docId()).isEqualTo("a");
            assertThat(vectorHeavy.get(0).score())
                    .isCloseTo(3.0d / 61 + 1.0d / 62, within(1e-12));

            // 反过来给全文路加权，胜者应当翻转
            List<FusedDoc> keywordHeavy = RrfFusion.fuse(List.of(
                    new RankedList("vector", 1.0d, List.of("a", "b")),
                    new RankedList("keyword", 3.0d, List.of("b", "a"))), K, 10);
            assertThat(keywordHeavy.get(0).docId()).isEqualTo("b");
        }

        @Test
        @DisplayName("k 越小头部越独占：k=1 时第一名相对第二名的优势远大于 k=60")
        void smallKFlattensLess() {
            List<FusedDoc> sharp = RrfFusion.fuse(
                    List.of(RankedList.of("vector", List.of("a", "b"))), 1, 10);
            List<FusedDoc> flat = RrfFusion.fuse(
                    List.of(RankedList.of("vector", List.of("a", "b"))), K, 10);

            double sharpRatio = sharp.get(0).score() / sharp.get(1).score();
            double flatRatio = flat.get(0).score() / flat.get(1).score();

            assertThat(sharpRatio).as("k=1 时 (1/2)/(1/3)=1.5").isCloseTo(1.5d, within(1e-9));
            assertThat(flatRatio).isLessThan(sharpRatio);
        }
    }

    @Nested
    @DisplayName("稳定性与去重")
    class Stability {

        @Test
        @DisplayName("分数相同时按 docId 字典序裁决，保证跨进程结果一致")
        void deterministicTieBreak() {
            List<FusedDoc> first = RrfFusion.fuse(List.of(
                    RankedList.of("vector", List.of("d1", "d2", "d3")),
                    RankedList.of("keyword", List.of("d1", "d3", "d2"))), K, 10);
            List<FusedDoc> second = RrfFusion.fuse(List.of(
                    RankedList.of("vector", List.of("d1", "d2", "d3")),
                    RankedList.of("keyword", List.of("d1", "d3", "d2"))), K, 10);

            assertThat(ids(first)).containsExactly("d1", "d2", "d3");
            assertThat(ids(second)).isEqualTo(ids(first));
        }

        @Test
        @DisplayName("同一路里重复出现的 docId 只保留最好的名次，不刷分")
        void duplicatesWithinOneListKeepBestRank() {
            List<FusedDoc> fused = RrfFusion.fuse(
                    List.of(RankedList.of("vector", List.of("a", "b", "a", "a"))), K, 10);

            assertThat(fused).hasSize(2);
            assertThat(fused.get(0).docId()).isEqualTo("a");
            assertThat(fused.get(0).score())
                    .as("重复出现三次也只能算一次第一名")
                    .isCloseTo(1.0d / 61, within(1e-12));
            assertThat(fused.get(0).hitCount()).isEqualTo(1);
        }

        @Test
        @DisplayName("只被一路召回不补假名次：hitCount 如实反映被几路命中")
        void missingRouteIsNotFabricated() {
            List<FusedDoc> fused = RrfFusion.fuse(List.of(
                    RankedList.of("vector", List.of("only-vector")),
                    RankedList.of("keyword", List.of("only-keyword"))), K, 10);

            assertThat(fused).hasSize(2);
            assertThat(fused.get(0).hitCount()).isEqualTo(1);
            assertThat(fused.get(0).ranks()).hasSize(1);
        }
    }

    @Nested
    @DisplayName("边界与参数")
    class Edges {

        @Test
        @DisplayName("空输入返回空结果，不抛异常")
        void emptyInputs() {
            assertThat(RrfFusion.fuse(null, K, 10)).isEmpty();
            assertThat(RrfFusion.fuse(List.of(), K, 10)).isEmpty();
            assertThat(RrfFusion.fuse(List.of(RankedList.of("vector", List.of())), K, 10)).isEmpty();
        }

        @Test
        @DisplayName("topN 截断只保留前 N 条")
        void topNTruncates() {
            List<FusedDoc> fused = RrfFusion.fuse(
                    List.of(RankedList.of("vector", List.of("a", "b", "c", "d"))), K, 2);

            assertThat(ids(fused)).containsExactly("a", "b");
        }

        @Test
        @DisplayName("非法参数直接拒绝")
        void validation() {
            assertThatThrownBy(() -> RrfFusion.fuse(
                    List.of(RankedList.of("vector", List.of("a"))), 0, 10))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("k must be positive");
            assertThatThrownBy(() -> new RankedList("vector", 0d, List.of("a")))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new RankedList("  ", 1d, List.of("a")))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("docIds 里的空值与 null 被忽略")
        void skipsBlankDocIds() {
            List<String> withBlanks = new ArrayList<>();
            withBlanks.add("a");
            withBlanks.add(null);
            withBlanks.add("  ");
            withBlanks.add("b");

            List<FusedDoc> fused = RrfFusion.fuse(
                    List.of(RankedList.of("vector", withBlanks)), K, 10);

            assertThat(ids(fused)).containsExactly("a", "b");
            assertThat(fused.get(0).score()).isCloseTo(1.0d / 61, within(1e-12));
            assertThat(fused.get(1).score())
                    .as("空值不该占名次，b 仍然是第二名")
                    .isCloseTo(1.0d / 62, within(1e-12));
        }
    }
}
