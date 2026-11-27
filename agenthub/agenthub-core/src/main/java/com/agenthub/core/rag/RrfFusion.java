package com.agenthub.core.rag;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * RRF（Reciprocal Rank Fusion）多路召回融合。
 *
 * <h2>为什么不用"归一化后加权求和"</h2>
 * 向量检索给的是余弦相似度（0~1），BM25 给的是无上界的正数，两者的分数<b>量纲不可比</b>。
 * 常见做法是各自 min-max 归一化到 [0,1] 再按权重相加，但这条路有两个坑：
 * <ol>
 *   <li>归一化依赖<b>本次查询的分布</b>：同一批文档换个 query，名次不变分数却全变了，
 *       权重对最终排序的影响会随分布漂移，调参调出来的最优权重换个数据集就失效；</li>
 *   <li>向量库通常只返回 topN，拿不到真实分布，归一化的分母其实是截断后的假分布。</li>
 * </ol>
 * RRF 只用<b>名次</b>，彻底绕开量纲问题：
 *
 * <pre>
 *   score(d) = Σ over retrievers  weight_r / (k + rank_r(d))
 * </pre>
 *
 * 这也正是 Elasticsearch 的 {@code rrf} 检索器采用的算法。
 *
 * <h2>k 的物理含义</h2>
 * k 是"压平头部"的阻尼。k 很小时（例如 0），rank=1 得 1、rank=2 得 0.5，
 * 单路的第一名直接压倒其他所有信号；取 k=60 时 rank=1 得 0.0164、rank=2 得 0.0161，
 * 单路内部的前几名几乎等价，而"两个检索器都排进前 20"会稳定超过"只有一个排第 1"。
 * 这恰好是混合检索想要的语义：<b>多路一致性比单路极值更可信</b>。
 *
 * <h2>两个刻意的约束</h2>
 * <ul>
 *   <li>只被一路召回的文档<b>不补零名次</b>，只是拿不到另一路的分。补一个假名次（例如 rank=topN+1）
 *       会让"两路都没它的位置"和"两路都排在很后面"变成同一个分数，反而丢掉信号。</li>
 *   <li>分数相同时按 docId 字典序做最终裁决。依赖 Map 遍历顺序意味着同一个 query
 *       在不同 JVM 上返回不同的结果，线上复现线上问题会变成玄学。</li>
 * </ul>
 */
public final class RrfFusion {

    /** 默认阻尼系数。60 是 RRF 原论文与 ES 实现的默认值，实践中很少需要改。 */
    public static final int DEFAULT_K = 60;

    private RrfFusion() {
    }

    /**
     * 融合多路召回结果。
     *
     * @param lists 各路召回结果，顺序不影响结果（分数按加法聚合，与次序无关）
     * @param k     阻尼系数，必须为正；不确定就用 {@link #DEFAULT_K}
     * @param topN  返回前 N 条；{@code <=0} 表示全部返回
     * @return 按融合分数降序排列的结果
     */
    public static List<FusedDoc> fuse(List<RankedList> lists, int k, int topN) {
        if (lists == null || lists.isEmpty()) {
            return List.of();
        }
        if (k <= 0) {
            throw new IllegalArgumentException("k must be positive");
        }

        // 用 LinkedHashMap 只为了可预期的调试输出；最终排序不依赖它的顺序
        Map<String, Accumulator> accumulators = new LinkedHashMap<>();

        for (RankedList list : lists) {
            if (list == null || list.docIds() == null || list.docIds().isEmpty()) {
                continue;
            }
            if (list.weight() <= 0) {
                throw new IllegalArgumentException("weight must be positive: list=" + list.name());
            }
            // 同一路里重复出现的 docId 只算它最好（最靠前）的那次名次，
            // 否则一路内部的重复会把分数刷高，等于给了这一路额外权重
            Map<String, Integer> bestRankInList = new HashMap<>();
            List<String> docIds = list.docIds();
            int position = 0;
            for (String docId : docIds) {
                if (docId == null || docId.isBlank()) {
                    // 空值不是检索结果，不占名次。让它占位会悄悄把后面所有真实结果的名次压下去，
                    // 融合分数随之整体偏低，而且这种偏差没有任何日志会体现出来。
                    continue;
                }
                position++;
                bestRankInList.putIfAbsent(docId, position);
            }

            String listName = list.name();
            double weight = list.weight();
            for (Map.Entry<String, Integer> entry : bestRankInList.entrySet()) {
                int rank = entry.getValue();
                Accumulator acc = accumulators.computeIfAbsent(entry.getKey(), Accumulator::new);
                acc.add(listName, rank, weight / (k + rank));
            }
        }

        List<FusedDoc> fused = new ArrayList<>(accumulators.size());
        for (Accumulator acc : accumulators.values()) {
            fused.add(acc.toDoc());
        }

        fused.sort(Comparator
                .comparingDouble(FusedDoc::score).reversed()
                .thenComparing(FusedDoc::docId));

        if (topN > 0 && fused.size() > topN) {
            return List.copyOf(fused.subList(0, topN));
        }
        return List.copyOf(fused);
    }

    /** 默认 k 的便捷重载。 */
    public static List<FusedDoc> fuse(List<RankedList> lists, int topN) {
        return fuse(lists, DEFAULT_K, topN);
    }

    /**
     * 一路召回结果。
     *
     * @param name   检索器名，例如 {@code vector} / {@code keyword}，会出现在融合结果的 ranks 里
     * @param weight 该路的权重，默认 1.0；混合检索里常给向量路略高的权重
     * @param docIds 按相关度<b>降序</b>排列的文档 ID；允许含 {@code null} 或空白项，
     *               它们会在融合时被跳过（详见 {@link #fuse}）
     */
    public record RankedList(String name, double weight, List<String> docIds) {

        public RankedList {
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("name must not be blank");
            }
            if (weight <= 0) {
                throw new IllegalArgumentException("weight must be positive: " + name);
            }
            // 刻意不用 List.copyOf：它遇到 null 元素直接抛 NPE，而"检索器返回了 null id"
            // 是上游向量库/倒排索引的常见脏数据。一个脏 id 不该让整次检索报废 ——
            // 过滤统一由 fuse 里的 position 计数负责（跳过它且不让它占名次），
            // 这里只保证不可变，不替上游做校验。
            docIds = docIds == null
                    ? List.of()
                    : Collections.unmodifiableList(new ArrayList<>(docIds));
        }

        /** 等权构造。 */
        public static RankedList of(String name, List<String> docIds) {
            return new RankedList(name, 1.0d, docIds);
        }
    }

    /**
     * 融合后的文档。
     *
     * @param docId    文档 ID
     * @param score    融合分数，值域约 {@code (0, Σweight/(k+1)]}
     * @param ranks    各路的原始名次（1-based），缺某一路说明该路没召回它
     * @param hitCount 被几路召回 —— 这是排查"为什么这条排第一"的第一手信息
     */
    public record FusedDoc(String docId, double score, Map<String, Integer> ranks, int hitCount) {
    }

    /** 累加器。融合过程里只增不改，避免中间态被外部看到。 */
    private static final class Accumulator {

        private final String docId;
        private final Map<String, Integer> ranks = new LinkedHashMap<>();
        private double score;

        private Accumulator(String docId) {
            this.docId = docId;
        }

        private void add(String listName, int rank, double contribution) {
            score += contribution;
            // 同一路对同一 docId 只会贡献一次（上游 bestRankInList 已去重），put 即可
            ranks.put(listName, rank);
        }

        private FusedDoc toDoc() {
            return new FusedDoc(docId, score, Map.copyOf(ranks), ranks.size());
        }
    }
}
