package com.agenthub.core.rag;

import com.agenthub.common.exception.AgentErrorCode;
import com.agenthub.common.exception.AgentException;
import com.agenthub.core.rag.HybridRetriever.Hit;
import com.agenthub.core.rag.HybridRetriever.KeywordSearchPort;
import com.agenthub.core.rag.HybridRetriever.Options;
import com.agenthub.core.rag.HybridRetriever.RerankPort;
import com.agenthub.core.rag.HybridRetriever.Result;
import com.agenthub.core.rag.HybridRetriever.ScoredDoc;
import com.agenthub.core.rag.HybridRetriever.VectorSearchPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("HybridRetriever 混合检索")
class HybridRetrieverTest {

    private static final String TENANT = "tenant-a";
    private static final String QUERY = "订单号为什么用基因法";

    private static List<ScoredDoc> docs(String... ids) {
        List<ScoredDoc> list = new ArrayList<>(ids.length);
        for (int i = 0; i < ids.length; i++) {
            list.add(new ScoredDoc(ids[i], 1.0d - i * 0.01d));
        }
        return list;
    }

    private static List<String> ids(List<Hit> hits) {
        List<String> out = new ArrayList<>(hits.size());
        hits.forEach(h -> out.add(h.docId()));
        return out;
    }

    private static VectorSearchPort vector(String... ids) {
        return (tenantId, query, topN) -> docs(ids);
    }

    private static KeywordSearchPort keyword(String... ids) {
        return (tenantId, query, topN) -> docs(ids);
    }

    @Nested
    @DisplayName("三段式管线")
    class Pipeline {

        @Test
        @DisplayName("两路召回 -> RRF 融合 -> 精排重排，名次从 1 重新编号")
        void fullPipeline() {
            AtomicReference<List<String>> rerankCandidates = new AtomicReference<>();
            HybridRetriever retriever = new HybridRetriever(
                    vector("d1", "d2", "d3"),
                    keyword("d1", "d3", "d2"),
                    (tenantId, query, candidates, topN) -> {
                        rerankCandidates.set(candidates);
                        // 精排完全反转粗排顺序，用以证明最终顺序确实由精排决定
                        List<String> reversed = new ArrayList<>(candidates);
                        java.util.Collections.reverse(reversed);
                        return docs(reversed.toArray(new String[0]));
                    },
                    Options.defaults());

            Result result = retriever.retrieve(TENANT, QUERY);

            assertThat(rerankCandidates.get()).as("精排拿到的应是 RRF 粗排名次且顺序不能乱")
                    .containsExactly("d1", "d2", "d3");
            assertThat(ids(result.hits())).containsExactly("d3", "d2", "d1");
            assertThat(result.hits()).extracting(Hit::rank).containsExactly(1, 2, 3);
            assertThat(result.reranked()).isTrue();
            assertThat(result.degraded()).isFalse();
        }

        @Test
        @DisplayName("命中项带回各路原始名次与被几路召回，可以据此解释排序")
        void hitsCarryProvenance() {
            HybridRetriever retriever = new HybridRetriever(
                    vector("d1", "d2", "d3"),
                    keyword("d1", "d3", "d2"),
                    null,
                    Options.defaults());

            Result result = retriever.retrieve(TENANT, QUERY);

            Hit top = result.hits().get(0);
            assertThat(top.docId()).isEqualTo("d1");
            assertThat(top.hitCount()).isEqualTo(2);
            assertThat(top.ranks())
                    .containsEntry("vector", 1)
                    .containsEntry("keyword", 1);
        }

        @Test
        @DisplayName("finalTopK 限制最终条数")
        void finalTopKLimits() {
            HybridRetriever retriever = new HybridRetriever(
                    vector("a", "b", "c", "d", "e"),
                    keyword("a", "b", "c", "d", "e"),
                    null,
                    new Options(50, 1.0d, 1.0d, 40, 3, 60));

            Result result = retriever.retrieve(TENANT, QUERY);

            assertThat(result.hits()).hasSize(3);
        }

        @Test
        @DisplayName("没有精排端口时退化为 RRF 顺序，并如实标记 reranked=false")
        void noRerankPort() {
            HybridRetriever retriever = new HybridRetriever(
                    vector("d1", "d2"), keyword("d2", "d1"), null, Options.defaults());

            Result result = retriever.retrieve(TENANT, QUERY);

            assertThat(result.reranked()).isFalse();
            assertThat(result.hits()).hasSize(2);
        }
    }

    @Nested
    @DisplayName("降级")
    class Degradation {

        @Test
        @DisplayName("向量库挂了退到纯全文，结果仍可用但必须标记降级")
        void vectorDownFallsBackToKeyword() {
            HybridRetriever retriever = new HybridRetriever(
                    (tenantId, query, topN) -> {
                        throw new IllegalStateException("pgvector connection refused");
                    },
                    keyword("k1", "k2"),
                    null,
                    Options.defaults());

            Result result = retriever.retrieve(TENANT, QUERY);

            assertThat(result.vectorDegraded()).isTrue();
            assertThat(result.keywordDegraded()).isFalse();
            assertThat(result.degraded()).isTrue();
            assertThat(ids(result.hits())).containsExactly("k1", "k2");
        }

        @Test
        @DisplayName("全文路挂了退到纯向量")
        void keywordDownFallsBackToVector() {
            HybridRetriever retriever = new HybridRetriever(
                    vector("v1", "v2"),
                    (tenantId, query, topN) -> {
                        throw new IllegalStateException("ES timeout");
                    },
                    null,
                    Options.defaults());

            Result result = retriever.retrieve(TENANT, QUERY);

            assertThat(result.keywordDegraded()).isTrue();
            assertThat(ids(result.hits())).containsExactly("v1", "v2");
        }

        @Test
        @DisplayName("两路同时挂才整体失败，且异常可重试")
        void bothDownThrowsRetryable() {
            HybridRetriever retriever = new HybridRetriever(
                    (tenantId, query, topN) -> {
                        throw new IllegalStateException("vector down");
                    },
                    (tenantId, query, topN) -> {
                        throw new IllegalStateException("keyword down");
                    },
                    null,
                    Options.defaults());

            assertThatThrownBy(() -> retriever.retrieve(TENANT, QUERY))
                    .isInstanceOf(AgentException.class)
                    .satisfies(e -> {
                        AgentException ae = (AgentException) e;
                        assertThat(ae.getCode()).isEqualTo(AgentErrorCode.VECTOR_STORE_ERROR.getCode());
                        assertThat(ae.isRetryable()).isTrue();
                    });
        }

        @Test
        @DisplayName("精排挂了保留 RRF 粗排顺序，不毁掉整次检索")
        void rerankFailureKeepsCoarseOrder() {
            HybridRetriever retriever = new HybridRetriever(
                    vector("d1", "d2"),
                    keyword("d1", "d2"),
                    (tenantId, query, candidates, topN) -> {
                        throw new IllegalStateException("rerank service 503");
                    },
                    Options.defaults());

            Result result = retriever.retrieve(TENANT, QUERY);

            assertThat(result.reranked()).isFalse();
            assertThat(result.degraded()).as("精排失败不属于检索路降级").isFalse();
            assertThat(ids(result.hits())).containsExactly("d1", "d2");
        }

        @Test
        @DisplayName("精排返回了候选集之外的 docId：照样返回，但暴露 hitCount=0 让人能发现异常")
        void rerankHallucinatingUnknownDocIsVisible() {
            HybridRetriever retriever = new HybridRetriever(
                    vector("d1"),
                    keyword("d1"),
                    (tenantId, query, candidates, topN) -> docs("ghost"),
                    Options.defaults());

            Result result = retriever.retrieve(TENANT, QUERY);

            assertThat(ids(result.hits())).containsExactly("ghost");
            Hit ghost = result.hits().get(0);
            assertThat(ghost.hitCount()).as("没有召回来源，一眼能看出精排返回了脏数据").isZero();
            assertThat(ghost.ranks()).isEmpty();
        }
    }

    @Nested
    @DisplayName("多租户与参数")
    class Isolation {

        @Test
        @DisplayName("tenantId 必须下推到两个检索 port，不能靠返回后再过滤")
        void tenantIdPushedDown() {
            AtomicReference<String> vectorTenant = new AtomicReference<>();
            AtomicReference<String> keywordTenant = new AtomicReference<>();
            AtomicReference<String> rerankTenant = new AtomicReference<>();

            HybridRetriever retriever = new HybridRetriever(
                    (tenantId, query, topN) -> {
                        vectorTenant.set(tenantId);
                        return docs("d1");
                    },
                    (tenantId, query, topN) -> {
                        keywordTenant.set(tenantId);
                        return docs("d1");
                    },
                    (tenantId, query, candidates, topN) -> {
                        rerankTenant.set(tenantId);
                        return docs("d1");
                    },
                    Options.defaults());

            retriever.retrieve(TENANT, QUERY);

            assertThat(vectorTenant.get()).isEqualTo(TENANT);
            assertThat(keywordTenant.get()).isEqualTo(TENANT);
            assertThat(rerankTenant.get()).isEqualTo(TENANT);
        }

        @Test
        @DisplayName("每路只取 perRouteTopN 条")
        void perRouteTopNLimit() {
            AtomicReference<Integer> vectorTopN = new AtomicReference<>();
            HybridRetriever retriever = new HybridRetriever(
                    (tenantId, query, topN) -> {
                        vectorTopN.set(topN);
                        return docs("d1");
                    },
                    keyword("d1"),
                    null,
                    new Options(7, 1.0d, 1.0d, 40, 5, 60));

            retriever.retrieve(TENANT, QUERY);

            assertThat(vectorTopN.get()).isEqualTo(7);
        }

        @Test
        @DisplayName("权重能翻转最终顺序")
        void weightFlipsOrder() {
            HybridRetriever vectorHeavy = new HybridRetriever(
                    vector("a", "b"), keyword("b", "a"), null,
                    new Options(50, 3.0d, 1.0d, 40, 2, 60));

            assertThat(ids(vectorHeavy.retrieve(TENANT, QUERY).hits())).containsExactly("a", "b");

            HybridRetriever keywordHeavy = new HybridRetriever(
                    vector("a", "b"), keyword("b", "a"), null,
                    new Options(50, 1.0d, 3.0d, 40, 2, 60));

            assertThat(ids(keywordHeavy.retrieve(TENANT, QUERY).hits())).containsExactly("b", "a");
        }

        @Test
        @DisplayName("缺租户或问空问题直接拒绝，绝不退化成不限租户的查询")
        void rejectsMissingTenantAndEmptyQuery() {
            HybridRetriever retriever = new HybridRetriever(
                    vector("d1"), keyword("d1"), null, Options.defaults());

            assertThatThrownBy(() -> retriever.retrieve("  ", QUERY))
                    .isInstanceOf(AgentException.class)
                    .satisfies(e -> assertThat(((AgentException) e).getCode())
                            .isEqualTo(AgentErrorCode.AUTH_REQUIRED.getCode()));
            assertThatThrownBy(() -> retriever.retrieve(null, QUERY))
                    .isInstanceOf(AgentException.class);
            assertThatThrownBy(() -> retriever.retrieve(TENANT, " "))
                    .isInstanceOf(AgentException.class)
                    .satisfies(e -> assertThat(((AgentException) e).getCode())
                            .isEqualTo(AgentErrorCode.PARAM_INVALID.getCode()));
        }

        @Test
        @DisplayName("非法参数直接拒绝")
        void optionsValidation() {
            assertThatThrownBy(() -> new Options(0, 1d, 1d, 40, 8, 60))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new Options(50, 0d, 1d, 40, 8, 60))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new Options(50, 1d, 1d, 40, 8, 0))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Nested
    @DisplayName("空结果")
    class EmptyResults {

        @Test
        @DisplayName("两路都返回空时给出空结果，不进入精排")
        void emptyFromBothRoutes() {
            AtomicReference<Boolean> rerankCalled = new AtomicReference<>(false);
            HybridRetriever retriever = new HybridRetriever(
                    vector(), keyword(),
                    (tenantId, query, candidates, topN) -> {
                        rerankCalled.set(true);
                        return List.of();
                    },
                    Options.defaults());

            Result result = retriever.retrieve(TENANT, QUERY);

            assertThat(result.hits()).isEmpty();
            assertThat(result.reranked()).isFalse();
            assertThat(rerankCalled.get()).as("没有候选就不该浪费一次精排调用").isFalse();
        }

        @Test
        @DisplayName("单路返回空但另一路有结果，正常融合")
        void oneRouteEmpty() {
            HybridRetriever retriever = new HybridRetriever(
                    vector(), keyword("k1", "k2"), null, Options.defaults());

            Result result = retriever.retrieve(TENANT, QUERY);

            assertThat(ids(result.hits())).containsExactly("k1", "k2");
            assertThat(result.degraded()).as("返回空不算故障，不该标降级").isFalse();
        }

        @Test
        @DisplayName("port 返回 null 也能兜住，不抛 NPE")
        void nullFromPort() {
            HybridRetriever retriever = new HybridRetriever(
                    (tenantId, query, topN) -> null,
                    keyword("k1"),
                    null,
                    Options.defaults());

            assertThat(ids(retriever.retrieve(TENANT, QUERY).hits())).containsExactly("k1");
        }

        @Test
        @DisplayName("port 返回含 null 元素的列表，空值被忽略")
        void nullElementsIgnored() {
            HybridRetriever retriever = new HybridRetriever(
                    (tenantId, query, topN) -> Arrays.asList(new ScoredDoc("v1", 1d), null),
                    keyword("k1"),
                    null,
                    Options.defaults());

            // 两路各一条且都是各自的第一名，RRF 分数相同 -> 由 docId 字典序裁决
            assertThat(ids(retriever.retrieve(TENANT, QUERY).hits())).containsExactly("k1", "v1");
        }
    }
}
