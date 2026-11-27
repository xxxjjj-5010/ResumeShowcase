package com.agenthub.app.eval;

import com.agenthub.app.ai.HashEmbeddingModel;
import com.agenthub.app.chat.ChatService;
import com.agenthub.app.kb.InMemoryKnowledgeCorpus;
import com.agenthub.app.kb.KnowledgeDoc;
import com.agenthub.app.kb.SeedKnowledge;
import com.agenthub.core.rag.EmbeddingModel;
import com.agenthub.core.rag.HybridRetriever;
import com.agenthub.core.rag.RrfFusion;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 真模型评测：把 §1.19 里那三个「机制已就位、数值仍是【待测】」的空填上。
 *
 * <h2>它测的三个数回答的是什么问题</h2>
 * <ol>
 *   <li><b>向量语义质量</b>：真 embedding 在 20 条标注检索集上的 Recall@1/@3/@5 与 MRR。
 *       离线替身（哈希余弦）只是一个"词面重叠的平滑版"，它的召回率<b>不能</b>代表
 *       真模型 —— 报告里那句 62.5%→82.5% 是<b>哈希空间</b>的数字，拿它当"语义能力"是把
 *       度量与实现混为一谈。</li>
 *   <li><b>绝对阈值</b>：语义缓存的相似度阈值 0.85 是拿哈希空间标定出来的。
 *       换到真模型的 1024 维空间里，同一个 0.85 意味着完全不同的安全余量。</li>
 *   <li><b>端到端问答质量</b>：27 条四类场景评测集在真 LLM 下的通过率。</li>
 * </ol>
 *
 * <h2>为什么这个类是独立的，而不是把这几个开关塞进既有测试</h2>
 * 既有三个评测类各自带一条<b>属于离线世界</b>的门禁：{@code QaEvalGateTest} 卡首字
 * P95 ≤ 200ms、完整答案 ≤ 2000ms，还探测上万路并发；{@code SemanticCacheCalibrationTest}
 * 刻意把模型写死成 {@link HashEmbeddingModel#INSTANCE}（它守的是"0.85 这个数属于
 * 哪个模型"）。真 LLM 一次调用就要几百毫秒到几秒、一次评测几十次出网、发一次请求就要花钱，
 * 把开关塞进去的结果只有一个：这些门禁必然变红，然后被人加 {@code @Disabled} —— 那才是真失败。
 * 所以真模型评测另起一个类：<b>只测量、报数，不把"模型的智力"写进断言</b>。
 *
 * <h2>它为什么默认不跑，以及"不跑"为什么看得见</h2>
 * 需要出网 + 需要密钥，因此由环境变量 {@code AGENTHUB_EVAL_REAL_MODEL=1} 显式开启，
 * 且必须同时提供 {@code AGENTHUB_MODEL_API_KEY}。未开启时<b>不是静默全绿</b>：
 * 原因记进 {@link #unavailableReason}，由每个用例自己 {@code assumeTrue}
 * （写成 {@code @BeforeAll} + {@code Assumptions.abort} 的话 surefire 会报
 * {@code Tests run: 0, Skipped: 0}，"没开"与"这个类不存在"就分不出来了 ——
 * 这个坑在 {@code RetrievalRecallEvalTest} 的类注释里记过一次）。
 *
 * <h2>密钥去哪了</h2>
 * 只经环境变量读进 Spring 的 {@code Environment}，<b>不写任何文件</b>。
 * 报告里只出现端点、模型名与维度 —— {@code HttpModelTransport} 自己也会在日志里
 * 把密钥脱敏成 {@code ***}（见其 {@code REDACTED}）。
 */
@DisplayName("真模型评测（出网）：向量语义质量 / 绝对阈值 / 端到端问答")
class RealModelEvalTest {

    /** 打开后才跑。与"有 Key"是两个独立条件：有 Key 不该导致 CI 突然开始发真实请求。 */
    private static final String GATE = "AGENTHUB_EVAL_REAL_MODEL";

    /** 与 {@code SemanticCacheCalibrationTest} 同一个余量，否则两个空间的"推荐阈值"不可比。 */
    private static final double SAFETY_MARGIN = 0.03d;

    /** 与 {@code HybridRetriever.Options.defaults()} 一致。 */
    private static final int TOP_N = 50;

    private static final int RRF_K = RrfFusion.DEFAULT_K;

    private static final Path SUMMARY = Path.of("target", "real-model-eval-report.md");
    private static final Path RETRIEVAL_REPORT = Path.of("target", "real-model-retrieval-report.md");
    private static final Path QA_REPORT = Path.of("target", "real-model-qa-report.md");

    /** 未跑的原因；{@code null} 表示真的跑了。 */
    private static String unavailableReason;

    private static AnnotationConfigApplicationContext context;
    private static EmbeddingModel real;
    private static ChatService chat;
    private static String baseUrl;
    private static String chatModel;
    private static String embeddingModelName;
    private static int dimension;
    private static double configuredThreshold;

    private static List<KnowledgeDoc> docs;
    private static List<RetrievalEvalCase> retrievalCases;
    private static List<EvalCase> qaCases;

    @BeforeAll
    static void openOrSkip() throws IOException {
        if (!"1".equals(env(GATE))) {
            unavailableReason = "未开启真模型评测：需要 " + GATE + "=1（它同时要求 AGENTHUB_MODEL_API_KEY 等）";
            return;
        }
        if (env("AGENTHUB_MODEL_API_KEY") == null) {
            unavailableReason = "AGENTHUB_MODEL_API_KEY 为空 —— 真模型评测需要密钥";
            return;
        }

        AnnotationConfigApplicationContext ctx;
        try {
            // 额外注册 ModelConfiguration：远端实现才能被 @ConditionalOnProperty 装进来。
            ctx = QaEvalRunner.remoteModelContext();
        } catch (RuntimeException e) {
            unavailableReason = "真模型装配失败（开关/端点/维度写错时走这里）：" + e;
            return;
        }
        context = ctx;
        baseUrl = envOrDefault("AGENTHUB_MODEL_BASE_URL", "(application.yml 默认)");
        chatModel = envOrDefault("AGENTHUB_MODEL_CHAT", "(application.yml 默认)");
        embeddingModelName = envOrDefault("AGENTHUB_MODEL_EMBEDDING", "(application.yml 默认)");

        EmbeddingModel raw = ctx.getBean(EmbeddingModel.class);
        real = new MemoEmbedding(raw);
        dimension = raw.dimension();
        chat = QaEvalRunner.chatService(ctx);

        // 阈值从 application.yml 读 —— 与门禁盯的是同一个来源，见 QaEvalRunner 的类注释。
        Double t = ctx.getEnvironment().getProperty("agenthub.cache.similarity-threshold", Double.class);
        if (t == null) {
            unavailableReason = "application.yml 里缺少 agenthub.cache.similarity-threshold";
            return;
        }
        configuredThreshold = t;

        docs = SeedKnowledge.docs();
        retrievalCases = RetrievalEvalCase.load(docs);
        qaCases = EvalCase.load();
    }

    @AfterAll
    static void closeContext() {
        if (context != null) {
            context.close();
        }
    }

    // ------------------------------------------------------------------
    // 一、向量语义质量
    // ------------------------------------------------------------------

    @Test
    @DisplayName("真 embedding 的向量语义质量（20 条标注检索集，与离线替身 A/B）")
    void realEmbeddingRetrievalQuality() throws IOException {
        Assumptions.assumeTrue(real != null, unavailableReason);

        assertThat(retrievalCases.size()).as("检索评测集规模过小").isGreaterThanOrEqualTo(20);

        // 同一个类、同一套口径，只换注入的向量模型 —— 这是"窄端口"在验证阶段的回报：
        // 真向量路不需要另写一份排序代码，也就不会出现"两边统计口径不一样"。
        InMemoryKnowledgeCorpus realCorpus = new InMemoryKnowledgeCorpus(docs, real);
        InMemoryKnowledgeCorpus offlineCorpus = new InMemoryKnowledgeCorpus(docs);
        RetrievalRecallEval.Route realVec = realCorpus::vectorSearch;
        RetrievalRecallEval.Route offlineVec = offlineCorpus::vectorSearch;
        // 词面路与向量模型无关（它吃的是 HashEmbedding.tokens），两臂共用同一条，才叫 A/B。
        RetrievalRecallEval.Route keyword = offlineCorpus::keywordSearch;

        List<RetrievalRecallEval.RouteScore> scores = new ArrayList<>();
        for (String kind : List.of("all", "semantic", "exact")) {
            scores.add(RetrievalRecallEval.scoreRoute("real-vector", kind, retrievalCases, realVec, TOP_N));
            scores.add(RetrievalRecallEval.scoreRoute("offline-vector", kind, retrievalCases, offlineVec, TOP_N));
            scores.add(RetrievalRecallEval.scoreRoute("keyword", kind, retrievalCases, keyword, TOP_N));
            scores.add(RetrievalRecallEval.scoreHybrid(
                    "real-hybrid", kind, retrievalCases, realVec, keyword, TOP_N, RRF_K));
            scores.add(RetrievalRecallEval.scoreHybrid(
                    "offline-hybrid", kind, retrievalCases, offlineVec, keyword, TOP_N, RRF_K));
        }
        Map<String, RetrievalRecallEval.RouteScore> idx = RetrievalRecallEval.index(scores);

        Map<String, List<RetrievalRecallEval.CaseHit>> details = new LinkedHashMap<>();
        details.put("真模型 · 纯向量", RetrievalRecallEval.hits(retrievalCases, realVec, TOP_N));
        details.put("离线替身 · 纯向量（哈希余弦）", RetrievalRecallEval.hits(retrievalCases, offlineVec, TOP_N));
        details.put("真模型 · 双路 RRF 融合", RetrievalRecallEval.hits(retrievalCases,
                (tenant, query, n) -> fuse(realVec, keyword, tenant, query, n), TOP_N));
        details.put("离线替身 · 双路 RRF 融合", RetrievalRecallEval.hits(retrievalCases,
                (tenant, query, n) -> fuse(offlineVec, keyword, tenant, query, n), TOP_N));

        List<String> notes = new ArrayList<>();
        notes.add("**这一节把两种向量空间的召回率并排放在一起**，因为「62.5% → 82.5%」"
                + "那组数字属于**哈希空间**（离线替身的词面重叠平滑版），它衡量的是"
                + "「双路融合比单路强多少」，**不能**读作「语义理解能力」。");
        notes.add("**两臂唯一的差别是注入的 `EmbeddingModel`**：同一个 `InMemoryKnowledgeCorpus`、"
                + "同一条词面路、同一套 topN 与 RRF k。模型身份见报告头。");
        notes.add("**k 的取法**：语料 13 篇，Recall@5 已近上限，有区分度的是 @1 与 @3。");

        String markdown = RetrievalRecallEval.renderMarkdown(scores, details, notes);
        Files.createDirectories(RETRIEVAL_REPORT.getParent());
        Files.writeString(RETRIEVAL_REPORT, markdown + "\n## 运行信息\n\n"
                + "- 端点：`" + baseUrl + "`\n- 对话模型：`" + chatModel + "`\n- 向量模型：`"
                + real.modelId() + "`（维度 " + dimension + "，向量调用 "
                + ((MemoEmbedding) real).outboundCalls() + " 次出网，其余命中记忆化）\n"
                + "- 单路 topN=" + TOP_N + "，RRF k=" + RRF_K + "\n", StandardCharsets.UTF_8);

        // ---- 断言：只断言"度量本身不是空的"，不断言"真模型更好" ----
        // 后者是我在跑之前不知道的事，写死在断言里就是"改断言凑绿"的镜像。
        assertThat(idx.get("real-vector@all").recallAt(5))
                .as("真向量路一条都没召回 —— 说明向量没写进去或租户过滤把语料清空了")
                .isGreaterThan(0d);

        boolean anyDifference = false;
        for (int i = 0; i < retrievalCases.size(); i++) {
            if (!details.get("真模型 · 纯向量").get(i).returned()
                    .equals(details.get("离线替身 · 纯向量（哈希余弦）").get(i).returned())) {
                anyDifference = true;
                break;
            }
        }
        assertThat(anyDifference)
                .as("真模型与离线替身在 20 条用例上给出了**逐条完全相同**的名次 —— "
                        + "这说明注入的模型根本没被用上（两臂其实是同一个函数），所有数字都不可信")
                .isTrue();

        System.out.println("=== 真模型检索召回率（scope=all）===");
        for (RetrievalRecallEval.RouteScore s : scores) {
            if ("all".equals(s.scope())) {
                System.out.printf("%-16s R@1=%.3f R@3=%.3f R@5=%.3f MRR=%.4f%n",
                        s.label(), s.recallAt(1), s.recallAt(3), s.recallAt(5), s.mrr());
            }
        }

        appendSection("一、真模型的向量语义质量（20 条标注检索集）",
                "纯向量两臂对照（真模型 vs 离线替身），另附融合路：\n\n"
                        + plainTable(scores)
                        + "\n完整明细（含逐条名次）见 `target/real-model-retrieval-report.md`。\n");
    }

    // ------------------------------------------------------------------
    // 二、真向量空间下的绝对阈值
    // ------------------------------------------------------------------

    @Test
    @DisplayName("真向量空间下的绝对阈值（语义缓存标定，与离线空间并排）")
    void realSpaceAbsoluteThreshold() throws IOException {
        Assumptions.assumeTrue(real != null, unavailableReason);

        List<SemanticCacheCalibration.PairProbe> realPairs =
                SemanticCacheCalibration.sameTenantPairs(qaCases, real);
        List<SemanticCacheCalibration.PairProbe> hashPairs =
                SemanticCacheCalibration.sameTenantPairs(qaCases, HashEmbeddingModel.INSTANCE);
        List<SemanticCacheCalibration.PairProbe> realCross =
                SemanticCacheCalibration.crossTenantSameTextPairs(qaCases, real);

        double realFloor = SemanticCacheCalibration.maxThresholdPreventableCosine(realPairs);
        double realRecommended = SemanticCacheCalibration.recommendedThreshold(realPairs, SAFETY_MARGIN);
        double hashFloor = SemanticCacheCalibration.maxThresholdPreventableCosine(hashPairs);
        double hashRecommended = SemanticCacheCalibration.recommendedThreshold(hashPairs, SAFETY_MARGIN);
        double realCrossMax = SemanticCacheCalibration.maxCosine(realCross);

        // 度量不能是空的：跨租户的"同文不同租户"在真空间里必须几乎完全同向，
        // 否则要么是同义改写导致的（那就不是"同一段文本"，隔离判据的前提就不成立），
        // 要么是过滤器把它清空了 —— 一个恒为空的统计看起来和"真的没有泄漏"一模一样。
        assertThat(realCrossMax)
                .as("跨租户同文对的最高余弦只有 %.4f —— 度量被清空了，这组数据没有说服力", realCrossMax)
                .isGreaterThan(0.99d);

        StringBuilder sb = new StringBuilder();
        sb.append("阈值 0.85 是拿**哈希空间**标定的。同一个数换到真模型的 ")
                .append(dimension).append(" 维空间里意味着什么：\n\n");
        sb.append("| 空间 | 阈值下界（最紧的假阳性的余弦） | 推荐阈值（下界 + 余量 ")
                .append(SAFETY_MARGIN).append("） | 配置阈值 ").append(configuredThreshold)
                .append(" 下的安全余量 | 同租户异问组数 | 其中被硬否决拦下 |\n");
        sb.append("| --- | --- | --- | --- | --- | --- |\n");
        sb.append(String.format("| **真模型** `%s` | %.4f | %.2f | %+.4f | %d | %d |%n",
                real.modelId(), realFloor, realRecommended,
                configuredThreshold - realFloor, realPairs.size(),
                SemanticCacheCalibration.guardRejectedCount(realPairs)));
        sb.append(String.format("| 离线替身 `%s` | %.4f | %.2f | %+.4f | %d | %d |%n",
                HashEmbeddingModel.INSTANCE.modelId(), hashFloor, hashRecommended,
                configuredThreshold - hashFloor, hashPairs.size(),
                SemanticCacheCalibration.guardRejectedCount(hashPairs)));
        sb.append("\n跨租户同文对（同一条问题、两个租户）：真空间最高余弦 **")
                .append(String.format("%.4f", realCrossMax)).append("**，共 ").append(realCross.size())
                .append(" 组 —— 隔离靠的是硬否决（租户不匹配直接不命中），不是靠阈值。\n");

        SemanticCacheCalibration.PairProbe tightest =
                SemanticCacheCalibration.tightestThresholdPreventable(realPairs);
        if (tightest != null) {
            sb.append("\n真空间里最紧的一对：`").append(tightest.leftId()).append("` ↔ `")
                    .append(tightest.rightId()).append("`，余弦 **")
                    .append(String.format("%.4f", tightest.cosine()))
                    .append("** —— 阈值必须在它之上，否则这两条不同的问题会被判成同一个。\n");
        }

        appendSection("二、真向量空间下的绝对阈值（语义缓存标定）", sb.toString());

        System.out.println("=== 语义缓存绝对阈值（真模型空间 vs 离线空间）===");
        System.out.printf("真模型  下界=%.4f 推荐=%.2f 配置阈值余量=%+.4f%n",
                realFloor, realRecommended, configuredThreshold - realFloor);
        System.out.printf("离线替身 下界=%.4f 推荐=%.2f 配置阈值余量=%+.4f%n",
                hashFloor, hashRecommended, configuredThreshold - hashFloor);
        System.out.printf("跨租户同文最高余弦=%.4f（%d 组）%n", realCrossMax, realCross.size());
    }

    // ------------------------------------------------------------------
    // 三、端到端问答质量
    // ------------------------------------------------------------------

    @Test
    @DisplayName("真 LLM 的端到端问答质量（27 条评测集，含四类场景分解）")
    void realModelEndToEndQa() throws IOException {
        Assumptions.assumeTrue(chat != null, unavailableReason);

        List<QaEvalRunner.CaseResult> results = QaEvalRunner.runAll(chat, qaCases);

        // 用例一个都不能被静默吞掉：跑分器把异常收进 CaseResult，
        // 但"少登记了"与"跑过了没通过"必须分得开。
        assertThat(results).as("有用例没有被登记").hasSize(qaCases.size());
        assertThat(qaCases.size()).as("评测集规模过小，通过率没有统计意义").isGreaterThanOrEqualTo(20);

        double passRate = QaEvalRunner.passRate(results);
        Map<String, QaEvalRunner.CategoryStat> byCategory = QaEvalRunner.byCategory(results);
        long errored = results.stream().filter(r -> r.error() != null).count();

        String markdown = QaEvalRunner.renderMarkdown(results, List.of(),
                // 必须从**已经建好的上下文**里读，不能调 QaEvalRunner.currentMinEvidence()：
                // 后者会另建一个只注册 AgentCoreConfiguration + MemoryConfiguration 的上下文，
                // 而此刻 agenthub.model.remote.enabled=true，那个上下文永远造不出
                // EmbeddingModel（默认实现被反向条件挡住了）→ 整个用例在跑完 27 条之后才炸。
                context.getEnvironment().getProperty("agenthub.rag.min-evidence", Double.class, 1.4d),
                LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
        Files.createDirectories(QA_REPORT.getParent());
        Files.writeString(QA_REPORT, markdown
                + "\n\n## 运行信息\n\n- 端点：`" + baseUrl + "`\n- 对话模型：`" + chatModel
                + "`\n- 向量模型：`" + real.modelId() + "`\n"
                + "- 本节的**并发探测被刻意跳过**（真模型下每个档位都要发几百次真实请求）；"
                + "因此报告里并发那一节是空的。\n", StandardCharsets.UTF_8);

        StringBuilder sb = new StringBuilder();
        sb.append(String.format("**通过率 %.1f%%（%d/%d）**；其中抛异常的用例 %d 条。%n%n",
                passRate * 100, results.stream().filter(QaEvalRunner.CaseResult::passed).count(),
                results.size(), errored));
        sb.append("| 分类 | 通过 | 总数 | 通过率 |\n| --- | --- | --- | --- |\n");
        byCategory.forEach((category, stat) -> sb.append(String.format("| %s | %d | %d | %.1f%% |%n",
                category, stat.passed(), stat.total(), stat.rate() * 100)));
        sb.append(String.format("%n延迟（进程内口径，**不含 HTTP/SSE**）：首字 P50=%dms P95=%dms，"
                        + "完整答案 P50=%dms P95=%dms。真 LLM 下这两个数比离线替身高一个量级是"
                        + "**预期**的 —— 这也正是它不能被塞进 `QaEvalGateTest` 那条 200ms 门禁的原因。%n",
                QaEvalRunner.percentile(results.stream().map(QaEvalRunner.CaseResult::firstEventMillis).toList(), 0.50),
                QaEvalRunner.percentile(results.stream().map(QaEvalRunner.CaseResult::firstEventMillis).toList(), 0.95),
                QaEvalRunner.percentile(results.stream().map(QaEvalRunner.CaseResult::totalMillis).toList(), 0.50),
                QaEvalRunner.percentile(results.stream().map(QaEvalRunner.CaseResult::totalMillis).toList(), 0.95)));

        List<QaEvalRunner.CaseResult> failed = results.stream().filter(r -> !r.passed()).toList();
        if (failed.isEmpty()) {
            sb.append("\n全部用例通过，无失败明细。\n");
        } else {
            sb.append("\n### 失败明细（**必须逐条看原因**，通过率是别人的，失败是你的）\n\n");
            sb.append("| 用例 | 分类 | 失败原因 | 答案开头 | 命中文档 |\n| --- | --- | --- | --- | --- |\n");
            for (QaEvalRunner.CaseResult r : failed) {
                String answer = r.answer() == null ? "(无)" : r.answer().replace('\n', ' ');
                if (answer.length() > 60) {
                    answer = answer.substring(0, 60) + "…";
                }
                String why = r.failures().isEmpty() ? (r.error() == null ? "(无)" : r.error())
                        : String.join("；", r.failures());
                if (why.length() > 120) {
                    why = why.substring(0, 120) + "…";
                }
                sb.append("| `").append(r.id()).append("` | ").append(r.category()).append(" | ")
                        .append(why.replace('|', '/')).append(" | ").append(answer.replace('|', '/'))
                        .append(" | ").append(String.join(", ", r.titles())).append(" |\n");
            }
        }

        appendSection("三、真 LLM 的端到端问答质量（27 条评测集）", sb.toString());

        System.out.println("=== 真模型端到端问答 ===");
        System.out.printf("通过率 %.1f%%（%d/%d），抛异常 %d 条%n", passRate * 100,
                results.stream().filter(QaEvalRunner.CaseResult::passed).count(), results.size(), errored);
        byCategory.forEach((category, stat) ->
                System.out.printf("  %-12s %2d/%2d  %.1f%%%n", category, stat.passed(), stat.total(),
                        stat.rate() * 100));
        for (QaEvalRunner.CaseResult r : failed) {
            System.out.printf("  [失败] %s: %s%n", r.id(),
                    r.failures().isEmpty() ? String.valueOf(r.error()) : String.join("；", r.failures()));
        }
    }

    // ------------------------------------------------------------------
    // 汇总报告
    // ------------------------------------------------------------------

    private static final StringBuilder SECTIONS = new StringBuilder();

    private static synchronized void appendSection(String title, String body) {
        SECTIONS.append("\n## ").append(title).append("\n\n").append(body).append('\n');
    }

    /**
     * 三个用例跑完后写汇总。
     *
     * <p>用 {@code @AfterAll} 而不是每个用例各写各的：汇总报告的"运行信息"
     * （端点 / 模型 / 维度 / 出网次数）是三个用例共享的，各写各的必然出现三份
     * 互相不一致的副本。
     */
    @AfterAll
    static void writeSummary() throws IOException {
        if (real == null || SECTIONS.isEmpty()) {
            return;
        }
        String head = "# 真模型评测报告（真实远端端点）\n\n"
                + "- 生成时间：" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")) + "\n"
                + "- 端点：`" + baseUrl + "`\n"
                + "- 对话模型：`" + chatModel + "`\n"
                + "- 向量模型：`" + real.modelId() + "`（接口维度 " + dimension + "）\n"
                + "- 向量调用出网次数：" + ((MemoEmbedding) real).outboundCalls()
                + "（其余命中进程内记忆化 —— 嵌入是纯函数，缓存不改变任何数值）\n"
                + "- **本报告不含密钥**：密钥只经环境变量进 Spring，不落盘。\n\n"
                + "> 三个数原先都是 §1.19.7 里的【待测】：机制的**线级行为**早在第二十轮就用"
                + "真监听端口的 40 例测试验过了，缺的是**真模型上的绝对数值**。\n";
        Files.createDirectories(SUMMARY.getParent());
        Files.writeString(SUMMARY, head + SECTIONS, StandardCharsets.UTF_8);
        System.out.println("汇总报告: " + SUMMARY.toAbsolutePath());
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------

    /** 按名次融合两路（与 {@code HybridRetriever} 的融合顺序一致）。 */
    private static List<HybridRetriever.ScoredDoc> fuse(
            RetrievalRecallEval.Route vector,
            RetrievalRecallEval.Route keyword,
            String tenantId,
            String query,
            int topN) {
        List<RrfFusion.RankedList> lists = List.of(
                RrfFusion.RankedList.of("vector", ids(vector.search(tenantId, query, topN))),
                RrfFusion.RankedList.of("keyword", ids(keyword.search(tenantId, query, topN))));
        List<HybridRetriever.ScoredDoc> out = new ArrayList<>();
        for (RrfFusion.FusedDoc d : RrfFusion.fuse(lists, RRF_K, 0)) {
            out.add(new HybridRetriever.ScoredDoc(d.docId(), d.score()));
        }
        return out;
    }

    private static List<String> ids(List<HybridRetriever.ScoredDoc> docs) {
        List<String> out = new ArrayList<>(docs.size());
        for (HybridRetriever.ScoredDoc d : docs) {
            out.add(d.docId());
        }
        return out;
    }

    private static String plainTable(List<RetrievalRecallEval.RouteScore> scores) {
        StringBuilder sb = new StringBuilder("| 路 | 范围 | R@1 | R@3 | R@5 | MRR |\n| --- | --- | --- | --- | --- | --- |\n");
        for (RetrievalRecallEval.RouteScore s : scores) {
            sb.append(String.format("| %s | %s | %.3f | %.3f | %.3f | %.4f |%n",
                    s.label(), s.scope(), s.recallAt(1), s.recallAt(3), s.recallAt(5), s.mrr()));
        }
        return sb.toString();
    }

    private static String env(String key) {
        String v = System.getenv(key);
        return v == null || v.isBlank() ? null : v;
    }

    private static String envOrDefault(String key, String fallback) {
        String v = env(key);
        return v == null ? fallback : v;
    }

    /**
     * 记忆化的向量模型装饰器。
     *
     * <p>标定器会对同一批问题反复求向量（同租户异问是两两组合，几百对就是几百次调用）。
     * 嵌入是纯函数，同一个文本的向量在同一个 JVM 里不会变，所以这里缓存的是
     * <b>结果而不是行为</b> —— 数值口径不受任何影响，省下的是几百次出网与计费。
     *
     * <p>{@link #modelId()} 直接委托：这个包装器<b>不构成一个新的向量空间</b>，
     * 若在这里加后缀，会让"换模型必须重标定"的判据凭空多出一个假的模型身份。
     */
    private static final class MemoEmbedding implements EmbeddingModel {

        private final EmbeddingModel delegate;
        private final Map<String, float[]> cache = new ConcurrentHashMap<>();
        private final AtomicInteger outbound = new AtomicInteger();

        MemoEmbedding(EmbeddingModel delegate) {
            this.delegate = delegate;
        }

        @Override
        public int dimension() {
            return delegate.dimension();
        }

        @Override
        public float[] embed(String text) {
            return cache.computeIfAbsent(text, t -> {
                outbound.incrementAndGet();
                return delegate.embed(t);
            });
        }

        @Override
        public String modelId() {
            return delegate.modelId();
        }

        @Override
        public String describe() {
            return delegate.describe() + "+memo";
        }

        int outboundCalls() {
            return outbound.get();
        }
    }
}
