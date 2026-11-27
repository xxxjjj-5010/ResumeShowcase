package com.agenthub.app.eval;

import com.agenthub.core.rag.HybridRetriever;
import com.agenthub.core.rag.RrfFusion;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 检索级召回率统计：纯向量 / 纯全文 / 双路 RRF 融合，三路同一套口径。
 *
 * <h2>为什么召回率必须在"召回这一层"量，而不是看端到端</h2>
 * 端到端答案对，可能是模型把不相关的候选也编得像模像样；
 * 端到端答案错，可能是召回没拿到、也可能是精排把它丢了。
 * 这两种情况在端到端指标里长得一模一样，而处理方向完全相反。
 * 所以这里只量"该拿的文档有没有进候选集"，把精排那一层留给
 * {@code LexicalRerank} 的取舍逻辑与 qa-eval 去管。
 *
 * <h2>三路的口径一致性怎么保证</h2>
 * 三路都只做一件事：<b>把 {docId} 排个序，取前 k 个</b>。分数只影响名次、不参与判定。
 * 这样"进程内 vs 真库"的差异（哈希余弦 vs HNSW、mini-BM25 vs ts_rank_cd）
 * 就不会从"分数尺度"混进"名次质量"里 —— 后者才是我们要量的东西。
 * 融合路用 {@link RrfFusion}（只用名次），所以它对两个引擎的分数尺度天然免疫。
 *
 * <h2>k 的取法</h2>
 * 本演示语料只有 13 篇（tenant-a 11 / tenant-b 2），
 * <b>Recall@5 已经接近上限</b>，在这个档位上"混合 vs 纯向量"必然打成平手，
 * 报它等于什么都没说。有区分度的是 Recall@1 与 Recall@3：
 * 前者对应"第一条就是对的吗"（决定精排有没有机会），
 * 后者对应"候选窗口里有没有正确答案"。</p>
 * 报数时必须把 k 一起写出来，只写"召回率 X%"而不写 k 是无意义的。
 */
public final class RetrievalRecallEval {

    /** 统计档位。 */
    public static final int[] KS = {1, 3, 5};

    private RetrievalRecallEval() {
    }

    /**
     * 一路召回的形态。
     *
     * <p>进程内实现（{@code corpus::vectorSearch}）与真库实现（{@code store::vectorSearch}）
     * 的方法签名逐字相同，所以它们能塞进同一个统计函数 —— 这是"窄端口"设计在
     * 验证阶段给出的回报：对照实验不需要写两套统计代码，也就不会出现
     * "两边的统计口径不一样"这种让对照失效的错误。
     */
    @FunctionalInterface
    public interface Route {

        List<HybridRetriever.ScoredDoc> search(String tenantId, String query, int topN);
    }

    /** 单条用例的命中情况，用于明细表与 MRR。 */
    public record CaseHit(String caseId, String kind, List<String> relevant,
                          List<String> returned, int firstHitRank) {

        public boolean hitAt(int k) {
            return firstHitRank > 0 && firstHitRank <= k;
        }

        /** 该用例在 k 档的召回率（相关文档里被召回的比例）。 */
        public double recallAt(int k) {
            if (relevant.isEmpty()) {
                return 0d;
            }
            int found = 0;
            int limit = Math.min(k, returned.size());
            for (int i = 0; i < limit; i++) {
                if (relevant.contains(returned.get(i))) {
                    found++;
                }
            }
            return (double) found / relevant.size();
        }
    }

    /**
     * 一路（或一路融合结果）的汇总分。
     *
     * @param label     展示名，例如 {@code pg-hybrid}
     * @param scope     统计范围：{@code all} / {@code semantic} / {@code exact}
     * @param cases     参与统计的用例数
     * @param recallAtK 与 {@link #KS} 一一对应的平均召回率
     * @param mrr       平均倒数排名（Mean Reciprocal Rank）。
     *                  它比 Recall@k 更细：把正确答案排在第 1 和第 3 区分得开，
     *                  而 Recall@3 把两者算成同样的分数
     */
    public record RouteScore(String label, String scope, int cases,
                             double[] recallAtK, double mrr) {

        public double recallAt(int k) {
            for (int i = 0; i < KS.length; i++) {
                if (KS[i] == k) {
                    return recallAtK[i];
                }
            }
            throw new IllegalArgumentException("未统计的 k: " + k);
        }
    }

    /** 按类别筛选用例；{@code all} 表示不筛。 */
    public static List<RetrievalEvalCase> scope(List<RetrievalEvalCase> cases, String kind) {
        if ("all".equals(kind)) {
            return cases;
        }
        List<RetrievalEvalCase> out = new ArrayList<>();
        for (RetrievalEvalCase c : cases) {
            if (c.kind().equals(kind)) {
                out.add(c);
            }
        }
        return out;
    }

    /** 统计单路。 */
    public static RouteScore scoreRoute(String label, String kind,
                                        List<RetrievalEvalCase> cases, Route route, int topN) {
        return score(label, kind, cases, (c, n) -> route.search(c.tenantId(), c.query(), n), topN);
    }

    /**
     * 统计双路 RRF 融合。
     *
     * <p>融合发生在<b>名次</b>层面：两路各取 {@code topN} 条，转成名次列表后交给
     * {@link RrfFusion}。这也是线上 {@code HybridRetriever} 的顺序，
     * 差别仅在于线上后面还接了精排 —— 那一步会<b>丢掉</b>证据不足的候选，
     * 属于取舍而不是召回，故不计入本指标。
     */
    public static RouteScore scoreHybrid(String label, String kind,
                                         List<RetrievalEvalCase> cases,
                                         Route vector, Route keyword, int topN, int rrfK) {
        return score(label, kind, cases, (c, n) -> {
            List<String> idsV = ids(vector.search(c.tenantId(), c.query(), n));
            List<String> idsK = ids(keyword.search(c.tenantId(), c.query(), n));
            List<RrfFusion.RankedList> lists = new ArrayList<>(2);
            lists.add(RrfFusion.RankedList.of("vector", idsV));
            lists.add(RrfFusion.RankedList.of("keyword", idsK));
            List<String> fused = new ArrayList<>();
            for (RrfFusion.FusedDoc d : RrfFusion.fuse(lists, rrfK, 0)) {
                fused.add(d.docId());
            }
            return fused.stream()
                    .map(id -> new HybridRetriever.ScoredDoc(id, 0d))
                    .toList();
        }, topN);
    }

    // ------------------------------------------------------------------
    // 逐条明细
    // ------------------------------------------------------------------

    /** 逐条跑一遍并保留每条的名次信息，明细表与汇总表都从它派生。 */
    public static List<CaseHit> hits(List<RetrievalEvalCase> cases, Route route, int topN) {
        List<CaseHit> out = new ArrayList<>(cases.size());
        for (RetrievalEvalCase c : cases) {
            List<String> returned = ids(route.search(c.tenantId(), c.query(), topN));
            int firstHit = 0;
            for (int i = 0; i < returned.size(); i++) {
                if (c.relevant().contains(returned.get(i))) {
                    firstHit = i + 1;
                    break;
                }
            }
            out.add(new CaseHit(c.id(), c.kind(), c.relevant(), returned, firstHit));
        }
        return out;
    }

    private static RouteScore score(String label, String kind,
                                    List<RetrievalEvalCase> cases,
                                    java.util.function.BiFunction<RetrievalEvalCase, Integer,
                                            List<HybridRetriever.ScoredDoc>> searcher,
                                    int topN) {
        List<RetrievalEvalCase> scoped = scope(cases, kind);
        double[] recall = new double[KS.length];
        double mrr = 0d;
        for (RetrievalEvalCase c : scoped) {
            List<String> returned = ids(searcher.apply(c, topN));
            for (int i = 0; i < KS.length; i++) {
                if (recallAt(c, returned, KS[i]) > 0d) {
                    // 逐用例按召回比例累加，而不是"整条命中/不命中"——
                    // 一条用例标了两篇文档、只召回到一篇时，记 0.5 才反映真实情况。
                    recall[i] += recallAt(c, returned, KS[i]);
                }
            }
            for (int i = 0; i < returned.size(); i++) {
                if (c.relevant().contains(returned.get(i))) {
                    mrr += 1d / (i + 1);
                    break;
                }
            }
        }
        int n = scoped.size();
        if (n == 0) {
            throw new IllegalStateException("统计范围内没有用例: scope=" + kind);
        }
        for (int i = 0; i < KS.length; i++) {
            recall[i] /= n;
        }
        mrr /= n;
        return new RouteScore(label, kind, n, recall, mrr);
    }

    private static double recallAt(RetrievalEvalCase c, List<String> returned, int k) {
        int found = 0;
        int limit = Math.min(k, returned.size());
        for (int i = 0; i < limit; i++) {
            if (c.relevant().contains(returned.get(i))) {
                found++;
            }
        }
        return (double) found / c.relevant().size();
    }

    private static List<String> ids(List<HybridRetriever.ScoredDoc> docs) {
        List<String> out = new ArrayList<>(docs.size());
        for (HybridRetriever.ScoredDoc d : docs) {
            out.add(d.docId());
        }
        return out;
    }

    // ------------------------------------------------------------------
    // 报告
    // ------------------------------------------------------------------

    /**
     * 渲染 markdown 报告。
     *
     * <p>明细表是刻意保留的：汇总数字只能说明"差了多少"，
     * 而"哪一类查询上差的"才是能写进设计说明、也能在面试里被追问的东西。
     * 没有明细的召回率表格，读者无法判断这个数字是可信的还是被某一条极端用例拉出来的。
     */
    public static String renderMarkdown(List<RouteScore> scores,
                                        Map<String, List<CaseHit>> details,
                                        List<String> notes) {
        StringBuilder sb = new StringBuilder();
        sb.append("# AgentHub 检索级召回率报告\n\n");
        sb.append("- 指标定义：Recall@k = 单条用例里被召回的标注文档数 / 标注文档总数，再对用例取平均\n");
        sb.append("- 统计口径：**召回层**（不含精排取舍）。线上精排会进一步丢掉证据不足的候选，\n");
        sb.append("  那属于精度决策，混进来会让\"召回率\"这个名字失去意义\n");
        sb.append("- 融合方式：RRF（只用名次，对两路分数量纲差异免疫）\n\n");

        sb.append("## 汇总\n\n");
        sb.append("| 路 | 范围 | 用例数 | Recall@1 | Recall@3 | Recall@5 | MRR |\n");
        sb.append("| --- | --- | ---: | ---: | ---: | ---: | ---: |\n");
        for (RouteScore s : scores) {
            sb.append("| ").append(s.label()).append(" | ").append(scopeLabel(s.scope()))
                    .append(" | ").append(s.cases());
            for (int i = 0; i < KS.length; i++) {
                sb.append(" | ").append(pct(s.recallAtK()[i]));
            }
            sb.append(" | ").append(String.format(java.util.Locale.ROOT, "%.4f", s.mrr()));
            sb.append(" |\n");
        }
        sb.append('\n');

        for (Map.Entry<String, List<CaseHit>> e : details.entrySet()) {
            sb.append("## 逐条明细：").append(e.getKey()).append("\n\n");
            sb.append("| 用例 | 类别 | 标注 | Top-5 返回（★=正确） | 首个命中名次 |\n");
            sb.append("| --- | --- | --- | --- | ---: |\n");
            for (CaseHit h : e.getValue()) {
                sb.append("| ").append(h.caseId())
                        .append(" | ").append(h.kind())
                        .append(" | ").append(String.join(", ", h.relevant()))
                        .append(" | ").append(mark(h))
                        .append(" | ").append(h.firstHitRank() == 0 ? "未命中" : String.valueOf(h.firstHitRank()))
                        .append(" |\n");
            }
            sb.append('\n');
        }

        if (notes != null && !notes.isEmpty()) {
            sb.append("## 口径与已知边界\n\n");
            for (String n : notes) {
                sb.append("- ").append(n).append('\n');
            }
        }
        return sb.toString();
    }

    private static String mark(CaseHit h) {
        List<String> out = new ArrayList<>();
        for (String id : h.returned().subList(0, Math.min(5, h.returned().size()))) {
            out.add(h.relevant().contains(id) ? id + "★" : id);
        }
        return out.isEmpty() ? "（空）" : String.join(", ", out);
    }

    private static String scopeLabel(String scope) {
        return switch (scope) {
            case "semantic" -> "语义型（词面弱）";
            case "exact" -> "精确词型（编号/金额/标识符）";
            default -> "全部";
        };
    }

    private static String pct(double v) {
        return String.format(java.util.Locale.ROOT, "%.1f%%", v * 100d);
    }

    /** 便于把多组分数按键取用。 */
    public static Map<String, RouteScore> index(List<RouteScore> scores) {
        Map<String, RouteScore> m = new LinkedHashMap<>();
        for (RouteScore s : scores) {
            m.put(s.label() + "@" + s.scope(), s);
        }
        return m;
    }
}
