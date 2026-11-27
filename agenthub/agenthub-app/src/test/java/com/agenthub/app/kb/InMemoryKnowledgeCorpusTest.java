package com.agenthub.app.kb;

import com.agenthub.core.rag.HybridRetriever;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("内存知识库：向量化与两路召回")
class InMemoryKnowledgeCorpusTest {

    private static InMemoryKnowledgeCorpus corpus() {
        return new InMemoryKnowledgeCorpus(SeedKnowledge.docs());
    }

    /** 一路召回的最高分。无命中返回 0，便于直接和别的分数比 —— 比"先判空再取"少一层分支。 */
    private static double topScore(List<HybridRetriever.ScoredDoc> hits) {
        return hits.isEmpty() ? 0d : hits.get(0).score();
    }

    @Nested
    @DisplayName("哈希向量化")
    class Embedding {

        @Test
        @DisplayName("同一文本永远得到同一向量 —— 否则检索结果无法复现")
        void deterministic() {
            float[] a = HashEmbedding.embed("差旅报销制度");
            float[] b = HashEmbedding.embed("差旅报销制度");

            // 逐位相等：这才是本用例真正要钉死的东西（可复现性）。哈希向量没有任何随机成分，
            // 所以这里不需要容差 —— 一旦哪天引入了随机初始化或 Map 迭代顺序，这条会立刻炸。
            assertThat(a).containsExactly(b);

            // 自相似度用 1e-6 而不是 1e-9：向量是 float[] 而非 double[]，
            // 归一化 + 点积在 256 维上必然残留 ~1e-9 量级的舍入误差。
            // 断言"精确等于 1"等于在断言 float32 没有精度损失，那不是被测行为。
            assertThat(HashEmbedding.cosine(a, b))
                    .as("自己跟自己相似度应为 1（float32 精度内）")
                    .isCloseTo(1d, org.assertj.core.data.Offset.offset(1e-6));
        }

        @Test
        @DisplayName("向量是 L2 归一化的：点积即余弦")
        void normalized() {
            double norm = 0d;
            for (float v : HashEmbedding.embed("订单退款流程与到账时间")) {
                norm += v * (double) v;
            }
            assertThat(Math.sqrt(norm)).isCloseTo(1d, org.assertj.core.data.Offset.offset(1e-6));
        }

        @Test
        @DisplayName("共享词更多的文本相似度更高")
        void overlapRaisesSimilarity() {
            float[] query = HashEmbedding.embed("差旅报销住宿费上限");
            double near = HashEmbedding.cosine(query, HashEmbedding.embed("差旅报销制度 住宿费按城市分级 上限"));
            double far = HashEmbedding.cosine(query, HashEmbedding.embed("接口限流规范 默认配额 QPS"));

            assertThat(near).isGreaterThan(far);
        }
    }

    @Nested
    @DisplayName("租户隔离")
    class TenantIsolation {

        @Test
        @DisplayName("向量路与全文路都不会返回别的租户的文档")
        void bothRoutesAreIsolated() {
            InMemoryKnowledgeCorpus corpus = corpus();

            // 两个租户各有一条标题完全相同的《差旅报销制度》，这是最容易串号的场景
            List<HybridRetriever.ScoredDoc> vectorHits = corpus.vectorSearch("tenant-a", "差旅报销 住宿费 上限", 50);
            List<HybridRetriever.ScoredDoc> keywordHits = corpus.keywordSearch("tenant-a", "差旅报销 住宿费 上限", 50);

            assertThat(vectorHits).as("向量路").isNotEmpty()
                    .allSatisfy(hit -> assertThat(hit.docId()).startsWith("A-"));
            assertThat(keywordHits).as("全文路").isNotEmpty()
                    .allSatisfy(hit -> assertThat(hit.docId()).startsWith("A-"));

            assertThat(corpus.vectorSearch("tenant-b", "差旅报销 住宿费 上限", 50))
                    .isNotEmpty()
                    .allSatisfy(hit -> assertThat(hit.docId()).startsWith("B-"));
        }

        @Test
        @DisplayName("两路都为空的话术不会互相兜底，直接返回空")
        void unknownTenantGetsNothing() {
            assertThat(corpus().vectorSearch("tenant-nobody", "差旅报销", 50)).isEmpty();
            assertThat(corpus().keywordSearch("tenant-nobody", "差旅报销", 50)).isEmpty();
        }
    }

    @Nested
    @DisplayName("边界")
    class Edges {

        @Test
        @DisplayName("空查询返回空，不报错")
        void blankQuery() {
            assertThat(corpus().vectorSearch("tenant-a", "   ", 50)).isEmpty();
            assertThat(corpus().keywordSearch("tenant-a", null, 50)).isEmpty();
        }

        @Test
        @DisplayName("无关查询下全文路严格为空；向量路只给低分噪声，绝不给高分命中")
        void irrelevantQuery() {
            // 用纯拉丁乱串：语料里没有任何这类 token。
            //
            // 全文路是「精确 token 命中 + IDF 加权」，垃圾串一个 token 都命中不了 —— 必然为空。
            // 这是硬保证，所以这里可以断言 isEmpty()。
            assertThat(corpus().keywordSearch("tenant-a", "qzxwvbnm kljhhgfdsa", 50)).isEmpty();

            // 向量路<b>不能</b>断言为空：它是哈希替身，不同 token 有概率碰撞到同一维，
            // 于是"无关"文本也可能得到一个微小的正余弦。这正是它必须换成真模型的原因之一，
            // 也是这个断言不能照抄上面那一行的原因。
            // 能保证、且真正要紧的是它不给出高置信命中 —— 如果无关查询的分数和真实提问
            // 一个量级，说明向量已退化成噪声，RRF 融合会把噪声排到真实结果前面，检索层就坏了。
            double junkTop = topScore(corpus().vectorSearch("tenant-a", "qzxwvbnm kljhhgfdsa", 50));
            double realTop = topScore(corpus().vectorSearch("tenant-a", "差旅报销 住宿费 上限", 50));

            assertThat(realTop).as("真实提问必须先有明显命中，否则下面的对比毫无意义").isGreaterThan(0.1d);
            assertThat(junkTop)
                    .as("无关查询的向量最高分(%.4f)应远低于真实提问(%.4f)", junkTop, realTop)
                    .isLessThan(realTop / 2d);
        }

        @Test
        @DisplayName("topN 生效")
        void topNLimits() {
            assertThat(corpus().keywordSearch("tenant-a", "制度 报销 接口 退款 年假", 2)).hasSize(2);
        }

        @Test
        @DisplayName("空语料与重复 ID 直接拒绝")
        void validation() {
            assertThatThrownBy(() -> new InMemoryKnowledgeCorpus(List.of()))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new InMemoryKnowledgeCorpus(List.of(
                    new KnowledgeDoc("dup", "t", "标题", "正文"),
                    new KnowledgeDoc("dup", "t", "标题2", "正文2"))))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("重复");
        }
    }
}
