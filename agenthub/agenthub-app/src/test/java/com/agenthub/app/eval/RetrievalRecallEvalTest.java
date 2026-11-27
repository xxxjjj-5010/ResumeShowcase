package com.agenthub.app.eval;

import com.agenthub.app.kb.HashEmbedding;
import com.agenthub.app.kb.InMemoryKnowledgeCorpus;
import com.agenthub.app.kb.KnowledgeDoc;
import com.agenthub.app.kb.SeedKnowledge;
import com.agenthub.app.kb.pg.PgVectorOptions;
import com.agenthub.app.kb.pg.PgVectorStore;
import com.agenthub.core.rag.RrfFusion;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 检索召回率对照：进程内替身 vs 真 PGvector，三路（向量 / 全文 / RRF 融合）。
 *
 * <h2>这个测试存在的唯一理由</h2>
 * "混合检索比纯向量召回准"是本项目写在设计说明里的一句话。在接入真库之前，
 * 它只是一个<b>看起来合理的说法</b>：进程内那两个实现是自己写的，用它们互相对照，
 * 结论只能证明"我写的两路确实不一样"，不能证明"向量 + 全文混合真的比单路强"。
 * 这个类把那个说法变成一组可复跑的数字。
 *
 * <h2>为什么必须真连数据库，而不是拿进程内实现冒充</h2>
 * 与 Redis 那四个组件同理（见 {@code RedisBackedComponentsTest}）：
 * 进程内实现是"看着等价"的替身，它的排序口径是我自己定的。
 * 真库这一侧的排序由 HNSW 与 {@code ts_rank_cd} 决定，那才是线上会发生的事。
 * 数据库不可达时本类<b>只跳过对比用例</b>，而不是失败 —— 门禁的承诺是
 * "一个没装中间件的环境 checkout 下来仍能跑绿"。
 *
 * <h2>为什么"跳过"不能写在 {@code @BeforeAll} 里（实测纠正）</h2>
 * 最初写成 {@code @BeforeAll} + {@link Assumptions#abort}。实测
 * （{@code E:\Projects\_tmp\skip31.log}）surefire 会报 <b>{@code Tests run: 0, Skipped: 0}</b>：
 * 容器被 abort 时子用例一个都没登记，于是"因为没数据库而跳过"与"这个类根本不存在"
 * 在报告上无法区分 —— 而本工程最忌讳的就是这种"静默消失"。
 * 改成把原因记进 {@link #unavailableReason}，由需要真库的那个用例自己
 * {@code assumeTrue}，报告才会如实写出 {@code Tests run: 2, Skipped: 1}。
 *
 * <p>顺带一个语义上的修正：评测集自检（{@link #evalSetIsSound()}）本来就不碰数据库，
 * 它在任何环境下都该跑。原来整类 abort 把它一起吞掉了，等于"没 Docker 的机器上
 * 连尺子都不校验了"。
 *
 * <h2>为什么用独立的表名</h2>
 * 测试写自己的 {@code hub_doc_chunk_it}，不碰应用实例用的 {@code hub_doc_chunk}。
 * 两边内容其实一样（都来自 {@code SeedKnowledge}），但"测试是否会改到另一个进程正在用的数据"
 * 不应该依赖"内容恰好一样"这种巧合 —— 哪天有人往种子语料里加一条，
 * 测试的 upsert 就会悄悄改掉运行中实例的知识库。
 */
@DisplayName("检索召回率对照（进程内替身 vs 真 PGvector）")
class RetrievalRecallEvalTest {

    /** 测试专用表名。与应用的 hub_doc_chunk 分开，互不干扰。 */
    private static final String TEST_TABLE = "hub_doc_chunk_it";

    /** 单路取多少条候选。与 {@code HybridRetriever.Options.defaults()} 的 perRouteTopN 一致。 */
    private static final int TOP_N = 50;

    private static final int RRF_K = RrfFusion.DEFAULT_K;

    private static final Path REPORT = Path.of("target", "retrieval-eval-report.md");

    private static PgVectorStore store;

    /** 真库不可用的原因；{@code null} 表示已连上。见类注释里"为什么跳过不能写在 @BeforeAll 里"。 */
    private static String unavailableReason;

    @BeforeAll
    static void openStoreOrSkip() {
        PgVectorOptions options = new PgVectorOptions(
                env("AGENTHUB_PG_URL", "jdbc:postgresql://127.0.0.1:5432/agenthub"),
                env("AGENTHUB_PG_USER", "hub"),
                env("AGENTHUB_PG_PASSWORD", "hub123456"),
                HashEmbedding.DIM,
                TEST_TABLE,
                16, 64, 100, 4, true);

        PgVectorStore candidate = new PgVectorStore(options);
        List<KnowledgeDoc> docs = SeedKnowledge.docs();
        try {
            // 这一步同时完成"连通性探测"与"建表灌数据"
            candidate.initialize(docs);
            int rows = candidate.rowCount();
            if (rows != docs.size()) {
                candidate.close();
                unavailableReason = "PGvector 表内行数 " + rows + " 与语料 " + docs.size() + " 不一致";
                return;
            }
        } catch (RuntimeException e) {
            candidate.close();
            unavailableReason = "PostgreSQL 不可达（只跳过对比用例，不算失败）：" + e.getMessage();
            return;
        }
        store = candidate;
    }

    @AfterAll
    static void closeStore() {
        if (store != null) {
            store.close();
        }
    }

    private static String env(String key, String fallback) {
        String v = System.getenv(key);
        return v == null || v.isBlank() ? fallback : v;
    }

    // ------------------------------------------------------------------
    // 尺子自检
    // ------------------------------------------------------------------

    /**
     * 先验评测集本身，再看数字。
     *
     * <p>理由与 {@code QaEvalGateTest} 一样：门禁最容易的腐化方式不是实现退化，
     * 而是<b>有人把用例删短</b>——14 条精确词用例删到 2 条，"召回率提升"照样成立。
     * 所以这里把"用例数、两类各自的条数、id 唯一性"也当成断言。
     */
    @Test
    @DisplayName("评测集自检：条数、类别分布、标注合法性")
    void evalSetIsSound() {
        List<KnowledgeDoc> docs = SeedKnowledge.docs();
        List<RetrievalEvalCase> cases = RetrievalEvalCase.load(docs);

        assertTrue(cases.size() >= 20, "用例数不应少于 20，当前 " + cases.size());
        Set<String> ids = new LinkedHashSet<>();
        for (RetrievalEvalCase c : cases) {
            assertTrue(ids.add(c.id()), "用例 id 重复: " + c.id());
        }
        long semantic = cases.stream().filter(c -> "semantic".equals(c.kind())).count();
        long exact = cases.stream().filter(c -> "exact".equals(c.kind())).count();
        assertTrue(semantic >= 8, "semantic 类不应少于 8 条，当前 " + semantic);
        assertTrue(exact >= 8, "exact 类不应少于 8 条，当前 " + exact);
    }

    // ------------------------------------------------------------------
    // 主对照
    // ------------------------------------------------------------------

    @Test
    @DisplayName("三路 × 两引擎：召回率对照 + 报告落盘")
    void recallComparisonAcrossEngines() throws IOException {
        Assumptions.assumeTrue(store != null, unavailableReason);

        List<KnowledgeDoc> docs = SeedKnowledge.docs();
        List<RetrievalEvalCase> cases = RetrievalEvalCase.load(docs);

        InMemoryKnowledgeCorpus mem = new InMemoryKnowledgeCorpus(docs);

        Map<String, RetrievalRecallEval.Route> routes = new LinkedHashMap<>();
        routes.put("mem-vector", mem::vectorSearch);
        routes.put("mem-keyword", mem::keywordSearch);
        routes.put("pg-vector", store::vectorSearch);
        routes.put("pg-keyword", store::keywordSearch);

        List<RetrievalRecallEval.RouteScore> scores = new ArrayList<>();
        for (Map.Entry<String, RetrievalRecallEval.Route> e : routes.entrySet()) {
            for (String kind : List.of("all", "semantic", "exact")) {
                scores.add(RetrievalRecallEval.scoreRoute(
                        e.getKey(), kind, cases, e.getValue(), TOP_N));
            }
        }
        for (String kind : List.of("all", "semantic", "exact")) {
            scores.add(RetrievalRecallEval.scoreHybrid(
                    "mem-hybrid", kind, cases, mem::vectorSearch, mem::keywordSearch, TOP_N, RRF_K));
            scores.add(RetrievalRecallEval.scoreHybrid(
                    "pg-hybrid", kind, cases, store::vectorSearch, store::keywordSearch, TOP_N, RRF_K));
        }

        Map<String, RetrievalRecallEval.RouteScore> idx = RetrievalRecallEval.index(scores);

        // ---- 逐条明细：pg-vector 与 pg-hybrid 的名次对比最直观 ----
        Map<String, List<RetrievalRecallEval.CaseHit>> details = new LinkedHashMap<>();
        details.put("真库 · 纯向量（HNSW）",
                RetrievalRecallEval.hits(cases, store::vectorSearch, TOP_N));
        details.put("真库 · 纯全文（ts_rank_cd）",
                RetrievalRecallEval.hits(cases, store::keywordSearch, TOP_N));
        details.put("真库 · 双路 RRF 融合",
                RetrievalRecallEval.hits(cases,
                        (t, q, n) -> fuse(store::vectorSearch, store::keywordSearch, t, q, n), TOP_N));
        details.put("进程内替身 · 纯向量（哈希余弦）",
                RetrievalRecallEval.hits(cases, mem::vectorSearch, TOP_N));
        details.put("进程内替身 · 双路 RRF 融合",
                RetrievalRecallEval.hits(cases,
                        (t, q, n) -> fuse(mem::vectorSearch, mem::keywordSearch, t, q, n), TOP_N));

        List<String> notes = new ArrayList<>();
        notes.add("**召回层 vs 精排层**：本表统计到 RRF 融合为止。线上后面还有 "
                + "`LexicalRerank` 的取舍（证据不足的候选会被丢掉），那一步只减少结果、不增加召回，"
                + "所以它不会让召回率变好，不在本指标内。");
        notes.add("**k 的取法**：语料仅 13 篇（tenant-a 11 / tenant-b 2），Recall@5 已接近上限，"
                + "在该档位上任何两路都会打平；有区分度的是 Recall@1（精排有没有机会看到正确答案）"
                + "与 Recall@3（候选窗口里有没有正确答案）。");
        notes.add("**两路的口径差异**（不是缺陷，是替身的固有代价）：进程内向量路是哈希余弦"
                + "（词面重叠的平滑版），真库是 HNSW + 真余弦；进程内全文路用「单字 + 二元组」的 "
                + "IDF 加权精确命中，真库用「二元组 + latin、丢单字」的 tsvector + `ts_rank_cd`"
                + "（后者不带 IDF，这是 PostgreSQL 全文检索的固有特性）。分数尺度两边不可比，"
                + "但 RRF 只用名次，所以融合结果不受影响。");
        String markdown = RetrievalRecallEval.renderMarkdown(scores, details, notes);
        Path path = REPORT.toAbsolutePath();
        Files.createDirectories(path.getParent());
        Files.writeString(path, markdown + "\n## 表名与连接\n\n- 测试表：`" + TEST_TABLE
                + "`（与应用实例的 `hub_doc_chunk` 分离）\n- 单路 topN=" + TOP_N
                + "，RRF k=" + RRF_K + "\n", StandardCharsets.UTF_8);
        assertTrue(Files.exists(path), "报告未落盘: " + path);

        // ---- 断言 ----
        // 1) 双路融合不弱于纯向量：这是"混合检索"这个设计的底线，
        //    它一旦不成立，整个双路 + RRF 的复杂度就白付了。
        //    用 @3 作为判据档位，理由见 RetrievalRecallEval 的类注释（@5 在本语料上已到上限、无量纲）。
        double pgVec3 = idx.get("pg-vector@all").recallAt(3);
        double pgHyb3 = idx.get("pg-hybrid@all").recallAt(3);
        assertTrue(pgHyb3 >= pgVec3 - 1e-9,
                "真库上双路融合的 Recall@3 不应低于纯向量: hybrid=" + pgHyb3 + " vector=" + pgVec3);

        double pgVec1 = idx.get("pg-vector@all").recallAt(1);
        double pgHyb1 = idx.get("pg-hybrid@all").recallAt(1);
        assertTrue(pgHyb1 >= pgVec1 - 1e-9,
                "真库上双路融合的 Recall@1 不应低于纯向量: hybrid=" + pgHyb1 + " vector=" + pgVec1);

        // 2) 精确词型查询上全文路必须强于向量路 —— 这是"为什么不能只做向量"的直接证据。
        //    如果这一条不成立，要么是分词把编号/金额切没了，要么是 tsquery 拼错了（例如误用 AND）。
        double exaVec1 = idx.get("pg-vector@exact").recallAt(1);
        double exaKw1 = idx.get("pg-keyword@exact").recallAt(1);
        assertTrue(exaKw1 > exaVec1,
                "精确词型查询上全文路 Recall@1 应严格高于向量路: keyword=" + exaKw1 + " vector=" + exaVec1);

        // 3) MRR 也要同向。它比 Recall@k 更细：Recall@3 把"排第 1"和"排第 3"算成同一分，
        //    而排序质量恰恰体现在这里。两者同向才能说明结论不是被某一个 k 档凑出来的。
        double pgVecMrr = idx.get("pg-vector@all").mrr();
        double pgHybMrr = idx.get("pg-hybrid@all").mrr();
        assertTrue(pgHybMrr >= pgVecMrr - 1e-9,
                "真库上双路融合的 MRR 不应低于纯向量: hybrid=" + pgHybMrr + " vector=" + pgVecMrr);

        // 4) 两路都得真的召回到东西，否则"融合"是在跟空气融合（空列表进 RRF 不报错）
        for (String route : List.of("pg-vector", "pg-keyword")) {
            assertTrue(idx.get(route + "@all").recallAt(5) > 0d,
                    route + " 在 Recall@5 上一条都没召回，说明这条路根本没工作");
        }

        // 5) 真库确实在工作：纯向量路若返回 0，HNSW 查询必然有错（例如索引算符与 <=> 不匹配）
        double pgVec5 = idx.get("pg-vector@all").recallAt(5);
        double memVec5 = idx.get("mem-vector@all").recallAt(5);
        assertFalse(Double.isNaN(pgVec5) || Double.isNaN(memVec5), "召回率计算出现 NaN");

        System.out.println("=== 检索召回率（scope=all）===");
        for (RetrievalRecallEval.RouteScore s : scores) {
            if ("all".equals(s.scope())) {
                System.out.printf("%-12s R@1=%.3f R@3=%.3f R@5=%.3f MRR=%.4f%n",
                        s.label(), s.recallAt(1), s.recallAt(3), s.recallAt(5), s.mrr());
            }
        }
        System.out.println("报告: " + path);
    }

    /** 复刻 HybridRetriever 的融合顺序（两路各取 topN → RRF）。 */
    private static List<com.agenthub.core.rag.HybridRetriever.ScoredDoc> fuse(
            RetrievalRecallEval.Route vector,
            RetrievalRecallEval.Route keyword,
            String tenantId,
            String query,
            int topN) {
        List<String> idsV = ids(vector.search(tenantId, query, topN));
        List<String> idsK = ids(keyword.search(tenantId, query, topN));
        List<RrfFusion.RankedList> lists = List.of(
                RrfFusion.RankedList.of("vector", idsV),
                RrfFusion.RankedList.of("keyword", idsK));
        List<com.agenthub.core.rag.HybridRetriever.ScoredDoc> out = new ArrayList<>();
        for (RrfFusion.FusedDoc d : RrfFusion.fuse(lists, RRF_K, 0)) {
            out.add(new com.agenthub.core.rag.HybridRetriever.ScoredDoc(d.docId(), d.score()));
        }
        return out;
    }

    private static List<String> ids(List<com.agenthub.core.rag.HybridRetriever.ScoredDoc> docs) {
        List<String> out = new ArrayList<>(docs.size());
        for (com.agenthub.core.rag.HybridRetriever.ScoredDoc d : docs) {
            out.add(d.docId());
        }
        return out;
    }
}
