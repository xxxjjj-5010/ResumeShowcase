package com.agenthub.core.rag;

import com.agenthub.common.exception.AgentErrorCode;
import com.agenthub.common.exception.AgentException;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 混合检索器 —— 向量召回 + 全文召回 → RRF 融合 → Rerank 精排。
 *
 * <h2>为什么必须两路</h2>
 * <ul>
 *   <li><b>纯向量</b>：擅长语义相近，但对企业文档里的专有名词（产品代号、库表名、
 *       合同条款编号 {@code 7.2.3}）经常失灵 —— embedding 会把它们糊成一个模糊的语义团。</li>
 *   <li><b>纯全文</b>：BM25 抓精确词命中很准，但用户问"怎么退款"时，
 *       文档里写的是"申请退款的流程"，纯词匹配会漏。</li>
 * </ul>
 * 两者互补，融合后的召回率通常比单路高十几个点。这也就是 {@link RrfFusion} 的存在理由。
 *
 * <h2>三段式管线的分工</h2>
 * <pre>
 *   recall(粗, 快)    每路各取 perRouteTopN 条  —— 追求召回率，不怕脏
 *   fuse(融合)        RRF 排名次              —— 追求把两路的一致信号顶上来
 *   rerank(精, 慢)    交叉编码器重排           —— 追求精度，只处理 rerankCandidates 条
 * </pre>
 * Rerank 模型（cross-encoder）精度远高于向量点积，但复杂度是 O(candidates × 文档长度)，
 * 全库跑一遍不现实。所以它<b>只作用在候选集上</b>，这就是"粗排 + 精排"拆两段的原因。
 *
 * <h2>两条不可让步的约束</h2>
 * <ol>
 *   <li><b>租户必须下推到检索层</b>。{@code tenantId} 是每个 port 方法的第一个参数，
 *       而不是"检回来在应用层 filter 掉别人的数据"。后者有两个致命问题：
 *       别人的数据已经进了进程内存（合规上就说不清了），而且它占掉了 topN 名额，
 *       属于本租户的文档会被挤掉。</li>
 *   <li><b>单路故障降级而不是整体失败</b>。向量库抖动时退到纯全文检索，
 *       结果质量下降但业务可用；同时把 {@code vectorDegraded} 透出来，
 *       让上层能在响应里标注"本次结果未启用语义检索"。静默降级比降级本身更危险。</li>
 * </ol>
 */
public class HybridRetriever {

    private final VectorSearchPort vectorPort;
    private final KeywordSearchPort keywordPort;
    private final RerankPort rerankPort;
    private final Options options;

    public HybridRetriever(VectorSearchPort vectorPort,
                           KeywordSearchPort keywordPort,
                           RerankPort rerankPort,
                           Options options) {
        if (vectorPort == null || keywordPort == null) {
            throw new IllegalArgumentException("两路检索 port 都不可为 null");
        }
        if (options == null) {
            throw new IllegalArgumentException("options must not be null");
        }
        this.vectorPort = vectorPort;
        this.keywordPort = keywordPort;
        this.rerankPort = rerankPort;
        this.options = options;
    }

    /**
     * 执行一次混合检索。
     *
     * @param tenantId 租户 ID，会被下推到两个检索 port
     * @param query    用户原始问题
     * @return 融合并精排后的结果，附带各路健康状况
     * @throws AgentException 两路检索<b>同时</b>失败
     */
    public Result retrieve(String tenantId, String query) {
        if (tenantId == null || tenantId.isBlank()) {
            throw AgentException.of(AgentErrorCode.AUTH_REQUIRED, "租户 ID 缺失，拒绝检索");
        }
        if (query == null || query.isBlank()) {
            throw AgentException.of(AgentErrorCode.PARAM_INVALID, "检索词为空");
        }

        List<RrfFusion.RankedList> rankedLists = new ArrayList<>(2);
        boolean vectorDegraded = false;
        boolean keywordDegraded = false;

        try {
            rankedLists.add(RrfFusion.RankedList.of("vector",
                    ids(vectorPort.search(tenantId, query, options.perRouteTopN()))));
        } catch (Exception e) {
            vectorDegraded = true;
        }

        try {
            rankedLists.add(RrfFusion.RankedList.of("keyword",
                    ids(keywordPort.search(tenantId, query, options.perRouteTopN()))));
        } catch (Exception e) {
            keywordDegraded = true;
        }

        if (rankedLists.isEmpty()) {
            throw AgentException.retryable(AgentErrorCode.VECTOR_STORE_ERROR,
                    "向量检索与全文检索同时失败，无法降级", null);
        }

        // 权重在这里生效：给某一路更高的 weight，就是让它的名次在 RRF 里更值钱
        List<RrfFusion.RankedList> weighted = applyWeights(rankedLists, vectorDegraded);

        List<RrfFusion.FusedDoc> fused =
                RrfFusion.fuse(weighted, options.rrfK(), options.rerankCandidates());
        if (fused.isEmpty()) {
            return new Result(List.of(), vectorDegraded, keywordDegraded, false);
        }

        boolean reranked = false;
        List<ScoredDoc> finalDocs;
        if (rerankPort != null) {
            try {
                finalDocs = rerankPort.rerank(tenantId, query, ids2(fused), options.finalTopK());
                reranked = true;
            } catch (Exception e) {
                // 精排挂了不该毁掉整次检索：RRF 的顺序本身就是一个可用的粗排结果
                finalDocs = null;
            }
        } else {
            finalDocs = null;
        }

        if (finalDocs == null) {
            finalDocs = new ArrayList<>(fused.size());
            for (RrfFusion.FusedDoc d : fused) {
                finalDocs.add(new ScoredDoc(d.docId(), d.score()));
            }
        }

        return new Result(toHits(finalDocs, fused, options.finalTopK()),
                vectorDegraded, keywordDegraded, reranked);
    }

    /**
     * 把配置里的权重映射到实际参与融合的两路。
     *
     * <p>某一路已降级时它根本不在 {@code lists} 里，权重自然不生效 ——
     * 不需要额外判断，这也是把降级做成"不加入列表"而不是"乘 0"的好处。
     */
    private List<RrfFusion.RankedList> applyWeights(List<RrfFusion.RankedList> lists, boolean vectorDegraded) {
        List<RrfFusion.RankedList> out = new ArrayList<>(lists.size());
        for (RrfFusion.RankedList l : lists) {
            double weight = "vector".equals(l.name()) ? options.vectorWeight() : options.keywordWeight();
            out.add(new RrfFusion.RankedList(l.name(), weight, l.docIds()));
        }
        return out;
    }

    /**
     * 拼装输出：名次以最终顺序为准，同时把 RRF 分数与名次映射带出去，
     * 让"为什么这条排第一"可以在接口层被直接回答，不用回捞日志。
     */
    private List<Hit> toHits(List<ScoredDoc> finalDocs, List<RrfFusion.FusedDoc> fused, int finalTopK) {
        Map<String, RrfFusion.FusedDoc> byId = new java.util.HashMap<>();
        for (RrfFusion.FusedDoc d : fused) {
            byId.put(d.docId(), d);
        }
        int limit = finalTopK > 0 ? Math.min(finalTopK, finalDocs.size()) : finalDocs.size();
        List<Hit> hits = new ArrayList<>(limit);
        for (int i = 0; i < limit; i++) {
            ScoredDoc doc = finalDocs.get(i);
            RrfFusion.FusedDoc origin = byId.get(doc.docId());
            hits.add(new Hit(
                    doc.docId(),
                    i + 1,
                    origin == null ? doc.score() : origin.score(),
                    origin == null ? Map.of() : origin.ranks(),
                    origin == null ? 0 : origin.hitCount()));
        }
        return List.copyOf(hits);
    }

    private static List<String> ids(List<ScoredDoc> docs) {
        if (docs == null || docs.isEmpty()) {
            return List.of();
        }
        List<String> ids = new ArrayList<>(docs.size());
        for (ScoredDoc d : docs) {
            if (d != null && d.docId() != null && !d.docId().isBlank()) {
                ids.add(d.docId());
            }
        }
        return ids;
    }

    private static List<String> ids2(List<RrfFusion.FusedDoc> docs) {
        List<String> ids = new ArrayList<>(docs.size());
        for (RrfFusion.FusedDoc d : docs) {
            ids.add(d.docId());
        }
        return ids;
    }

    // ------------------------------------------------------------------
    // 对外接口
    // ------------------------------------------------------------------

    /** 向量检索端口。实现方负责把 {@code tenantId} 变成 SQL 的 where 条件。 */
    public interface VectorSearchPort {

        List<ScoredDoc> search(String tenantId, String query, int topN);
    }

    /** 全文检索端口（BM25 / tsvector / ES）。 */
    public interface KeywordSearchPort {

        List<ScoredDoc> search(String tenantId, String query, int topN);
    }

    /**
     * 精排端口。
     *
     * <p>{@code candidates} 是 RRF 融合后的 docId 列表，顺序即为粗排名次 ——
     * 有些 rerank 服务会把粗排名次作为特征，所以顺序不能打乱。
     */
    public interface RerankPort {

        List<ScoredDoc> rerank(String tenantId, String query, List<String> candidates, int topN);
    }

    /** 检索命中项。 */
    public record ScoredDoc(String docId, double score) {
    }

    /**
     * 检索结果。
     *
     * @param hits           最终结果，名次从 1 开始
     * @param vectorDegraded 向量路失败已降级
     * @param keywordDegraded 全文路失败已降级
     * @param reranked       是否成功走过精排；false 说明用的是 RRF 粗排顺序
     */
    public record Result(List<Hit> hits, boolean vectorDegraded, boolean keywordDegraded, boolean reranked) {

        /** 是否存在任何降级。上层可以据此在响应里给出"结果质量可能下降"的提示。 */
        public boolean degraded() {
            return vectorDegraded || keywordDegraded;
        }
    }

    /**
     * 单条命中。
     *
     * @param docId      文档 ID
     * @param rank       最终名次（1-based）
     * @param score      RRF 融合分
     * @param ranks      各路原始名次，如 {@code {vector=3, keyword=1}}；缺某路即该路未召回
     * @param hitCount   被几路召回
     */
    public record Hit(String docId, int rank, double score, Map<String, Integer> ranks, int hitCount) {
    }

    /**
     * 检索参数。
     *
     * @param perRouteTopN    每路粗排取多少条。放大它能提升召回，但要为后续融合与精排付成本
     * @param vectorWeight    向量路权重。语义型问答场景可调到 1.5~2.0
     * @param keywordWeight   全文路权重。面向"查代号 / 查编号 / 查人名"的场景应调高
     * @param rerankCandidates 送进精排的候选数。这是延迟的大头，通常 30~50
     * @param finalTopK       最终返回条数。会被拼进 prompt，条数过多会稀释上下文，通常 5~10
     * @param rrfK            RRF 阻尼系数
     */
    public record Options(int perRouteTopN,
                          double vectorWeight,
                          double keywordWeight,
                          int rerankCandidates,
                          int finalTopK,
                          int rrfK) {

        public Options {
            if (perRouteTopN <= 0 || rerankCandidates <= 0 || finalTopK <= 0) {
                throw new IllegalArgumentException("topN / rerankCandidates / finalTopK 必须为正");
            }
            if (vectorWeight <= 0 || keywordWeight <= 0) {
                throw new IllegalArgumentException("权重必须为正");
            }
            if (rrfK <= 0) {
                throw new IllegalArgumentException("rrfK 必须为正");
            }
        }

        public static Options defaults() {
            return new Options(50, 1.0d, 1.0d, 40, 8, RrfFusion.DEFAULT_K);
        }
    }
}
