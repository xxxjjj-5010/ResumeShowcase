package com.agenthub.app.kb;

import com.agenthub.core.rag.HybridRetriever;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 精排端口（词面证据取舍）的单测。
 *
 * <p>这些用例钉住的不是"排序好不好"，而是<b>"拒答机制是否真的存在"</b> ——
 * 在精排接上之前，无论问什么，检索结果都是非空的，拒答分支一次也不可能走到。
 * 所以这里每个"返回空列表"的断言，对应的都是线上一条会犯错的路径。
 */
@DisplayName("精排端口：词面证据取舍")
class LexicalRerankTest {

    private static InMemoryKnowledgeCorpus corpus() {
        return new InMemoryKnowledgeCorpus(SeedKnowledge.docs());
    }

    @Nested
    @DisplayName("内容词条切分")
    class ContentTokens {

        @Test
        @DisplayName("单字被丢弃，二元组与 latin 保留 —— 这是判'无关'能力的地基")
        void dropsSingleCjkChars() {
            List<String> tokens = InMemoryKnowledgeCorpus.contentTokens("住宿费上限 600 元");

            assertThat(tokens).contains("住宿", "宿费", "上限", "600");
            assertThat(tokens).as("单字不应出现").doesNotContain("住", "宿", "费", "上", "限", "元");
        }

        @Test
        @DisplayName("单字被丢弃、二元组被保留 —— 内容词条与单字的边界就在这里")
        void dropsSingleCharsKeepsBigrams() {
            // 一个孤立的汉字既不是二元组也不是 latin，整条被丢掉
            assertThat(InMemoryKnowledgeCorpus.contentTokens("的")).isEmpty();
            // 而相邻两字会生成二元组并被保留：这条边界就是"检索能不能判无关"的分水岭
            assertThat(InMemoryKnowledgeCorpus.contentTokens("住宿")).containsExactly("住宿");
            // 混排时，latin 段按连续段保留（数字同理），单字仍然被丢掉
            assertThat(InMemoryKnowledgeCorpus.contentTokens("上限 600 元"))
                    .containsExactly("上限", "600");
        }
    }

    @Nested
    @DisplayName("证据打分")
    class Evidence {

        @Test
        @DisplayName("相关提问的证据分高于默认阈值 1.4（单位：文档独有词当量）")
        void relevantQuestionClearsThreshold() {
            InMemoryKnowledgeCorpus corpus = corpus();

            double evidence = corpus.lexicalEvidence("tenant-a", "差旅报销住宿费上限是多少", "A-EXPENSE-01");

            assertThat(evidence).isGreaterThanOrEqualTo(1.4d);
        }

        @Test
        @DisplayName("同一阈值在小租户上同样成立 —— 绝对 IDF 阈值会在这里整体误拒")
        void thresholdPortableAcrossTenantSizes() {
            InMemoryKnowledgeCorpus corpus = corpus();

            // tenant-b 只有 2 篇文档，任何词条的绝对 IDF 上限只有 log(1+2/2)≈0.69。
            // 归一化成"文档独有词当量"之后，两个租户才能共用同一个阈值 ——
            // 否则小租户会因为语料小而被整体判定为"没有依据"，与检索质量无关。
            double tenantB = corpus.lexicalEvidence("tenant-b", "年假上限是多少天", "B-LEAVE-01");

            assertThat(tenantB).isGreaterThanOrEqualTo(1.4d);
        }

        @Test
        @DisplayName("语料外提问对任何文档都打不出阈值 —— 这才是拒答的触发条件")
        void unrelatedQuestionScoresBelowThreshold() {
            InMemoryKnowledgeCorpus corpus = corpus();

            // 逐条断言：只要有一条能过阈值，拒答就漏了。比断言"最大值小于阈值"更能定位问题。
            for (String docId : List.of("A-EXPENSE-01", "A-LEAVE-01", "A-REFUND-01", "A-API-01", "A-CACHE-01")) {
                assertThat(corpus.lexicalEvidence("tenant-a", "今天天气怎么样", docId))
                        .as("无关问题不该在 %s 上拿到证据", docId)
                        .isZero();
            }
        }

        @Test
        @DisplayName("跨租户文档恒为 0 分 —— 隔离判定不依赖调用方先做过滤")
        void crossTenantScoresZero() {
            InMemoryKnowledgeCorpus corpus = corpus();

            // tenant-b 的 "差旅报销制度" 与 tenant-a 的同名文档标题完全一样，
            // 词面证据必然很高；这里分值必须是 0，且原因只能是租户不匹配。
            assertThat(corpus.lexicalEvidence("tenant-a", "差旅报销制度住宿费上限", "B-EXPENSE-01")).isZero();
            assertThat(corpus.lexicalEvidence("tenant-b", "差旅报销制度住宿费上限", "B-EXPENSE-01"))
                    .isGreaterThan(0d);
        }

        @Test
        @DisplayName("不存在的文档与空查询都返回 0，不抛异常")
        void defensiveInputs() {
            InMemoryKnowledgeCorpus corpus = corpus();

            assertThat(corpus.lexicalEvidence("tenant-a", "住宿费", "NOT-EXIST")).isZero();
            assertThat(corpus.lexicalEvidence("tenant-a", "   ", "A-EXPENSE-01")).isZero();
            assertThat(corpus.lexicalEvidence(null, "住宿费", "A-EXPENSE-01")).isZero();
        }
    }

    @Nested
    @DisplayName("精排取舍")
    class Rerank {

        @Test
        @DisplayName("相关提问：命中文档被保留，并按证据分降序")
        void keepsRelevantDocs() {
            List<HybridRetriever.ScoredDoc> kept = new LexicalRerank(corpus())
                    .rerank("tenant-a", "差旅报销住宿费上限是多少",
                            List.of("A-LEAVE-01", "A-EXPENSE-01", "A-CONTRACT-01"), 8);

            assertThat(kept).isNotEmpty();
            assertThat(kept.get(0).docId()).as("住宿费问题应由差旅报销制度排第一").isEqualTo("A-EXPENSE-01");
            assertThat(kept).extracting(HybridRetriever.ScoredDoc::score).isSortedAccordingTo(java.util.Comparator.reverseOrder());
        }

        @Test
        @DisplayName("语料外提问：返回空列表，而不是把低分候选放行")
        void unrelatedQuestionKeptNothing() {
            List<HybridRetriever.ScoredDoc> kept = new LexicalRerank(corpus())
                    .rerank("tenant-a", "推荐几部科幻电影", List.of("A-EXPENSE-01", "A-LEAVE-01"), 8);

            // 空列表是本类最重要的返回值：它一路传下去就是"知识库没有依据"，
            // 最终体现为用户看到一句如实拒答，而不是一段编出来的制度条文。
            assertThat(kept).isEmpty();
        }

        @Test
        @DisplayName("候选中混入别的租户文档时被丢弃")
        void dropsCrossTenantCandidates() {
            List<HybridRetriever.ScoredDoc> kept = new LexicalRerank(corpus())
                    .rerank("tenant-a", "住宿费上限是多少", List.of("B-EXPENSE-01"), 8);

            assertThat(kept).isEmpty();
        }

        @Test
        @DisplayName("阈值可调：抬到极高时相关提问也会被拒 —— 它就是那个会调错的旋钮")
        void thresholdIsTheKnob() {
            List<HybridRetriever.ScoredDoc> kept = new LexicalRerank(corpus(), 999d)
                    .rerank("tenant-a", "差旅报销住宿费上限是多少", List.of("A-EXPENSE-01"), 8);

            assertThat(kept).isEmpty();
        }

        @Test
        @DisplayName("候选为空时直接返回空，不做无谓打分")
        void emptyCandidates() {
            assertThat(new LexicalRerank(corpus()).rerank("tenant-a", "住宿费", List.of(), 8)).isEmpty();
            assertThat(new LexicalRerank(corpus()).rerank("tenant-a", "住宿费", null, 8)).isEmpty();
        }

        @Test
        @DisplayName("非法构造参数被拒绝")
        void rejectsBadArgs() {
            assertThatThrownBy(() -> new LexicalRerank(null)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new LexicalRerank(corpus(), -1d)).isInstanceOf(IllegalArgumentException.class);
        }
    }
}
