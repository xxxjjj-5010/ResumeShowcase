package com.agenthub.app.eval;

import com.agenthub.app.cache.QuestionSignature;
import com.agenthub.core.rag.EmbeddingModel;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 语义缓存的标定：把"阈值该取多少"从一个抄来的数字变成一次实测。
 *
 * <h2>为什么必须有这一步</h2>
 * 相似度阈值不是一个可以继承的参数。它的数值含义<b>完全依附于向量模型</b>：
 * 同一个 0.92，在 1536 维的商用 embedding 上可能表示"基本同义"，
 * 在 256 维的哈希替身上则表示"几乎逐字相同"。照搬的结果不会报错，
 * 只会让缓存要么从来不命中（等于白做），要么偶尔答错（等于做了坏事）。
 *
 * <h2>两类误判，代价不对称</h2>
 * <table border="1">
 *   <tr><th>误判</th><th>表现</th><th>代价</th></tr>
 *   <tr><td>漏命中（假阴性）</td><td>本该命中的没命中，多跑一次完整链路</td>
 *       <td>性能损失，可接受</td></tr>
 *   <tr><td>误命中（假阳性）</td><td>把 B 的答案当 A 的答案返回</td>
 *       <td><b>答案错误且语气笃定</b>，用户无从分辨</td></tr>
 * </table>
 * 所以标定的目标是：<b>在假阳性为零的前提下，把阈值压到最低</b>。
 *
 * <h2>假阳性从哪来：用现成的评测集穷举</h2>
 * 不需要另造负样本 —— 评测集本身就提供了两批，而它们的性质完全不同：
 * <ol>
 *   <li><b>同租户异问</b>（301 组）：同一租户内任意两条提问，答案不同，
 *       且它们的缓存 scope 相同 —— 所以只要阈值不够高，就会真的互相命中。
 *       这是阈值能防、也必须防的那一类。</li>
 *   <li><b>跨租户同问</b>（2 组）：{@code iso-001}/{@code iso-002} 是<b>逐字相同</b>的提问、
 *       不同租户、答案相反（600 元 vs 350 元），余弦 1.0000。
 *       它们<b>不是</b>阈值问题：任何只比"像不像"的判据都会放行，
 *       唯一的手段是 scope 隔离。这一组单独列出来，是为了让
 *       "隔离靠缓存键、不靠阈值"这件事在报告里留下证据。</li>
 * </ol>
 *
 * <h2>一个必须避免的度量陷阱：把要测的东西排除在统计之外</h2>
 * 这两批样本的判据是反的：同租户里"逐字相同"的两条不算假阳性（它们本就是同一个问题），
 * 而跨租户里"逐字相同"恰恰是唯一要看的形态。如果用一个字段（"是否逐字相同"）
 * 同时参与两边的判定，跨租户那一组就会被自己的过滤器清空 ——
 * 报告上显示"最高余弦 0.0000"，看着像"很安全"，实际是<b>这一行什么都没测</b>。
 *
 * <p>所以 {@link PairProbe} 显式带一个 {@code sameScope} 字段，把
 * "是否是同一个缓存作用域"与"提问文本是否相同"分成两件事：
 * 前者决定这一对<b>会不会真的撞在一起</b>，后者只影响文本层面的判断。
 * {@code SemanticCacheCalibrationTest} 里有一条断言专门检查
 * "跨租户那组的最高余弦必须 > 0.99" —— 它就是防上面这个陷阱的哨兵。
 */
public final class SemanticCacheCalibration {

    /** 扫描区间。上界贴着 1.0，下界给到 0.70 —— 再低的话任何两句中文都"相似"了。 */
    public static final double SWEEP_START = 0.70d;
    public static final double SWEEP_END = 0.99d;
    public static final double SWEEP_STEP = 0.01d;

    private static final double EPSILON = 1e-9;

    private SemanticCacheCalibration() {
    }

    /**
     * 一对提问的相似度探针。
     *
     * @param sameScope 两条提问是否落在同一个缓存作用域（同租户）。只有同一作用域内
     *                  才可能真的互相命中 —— 这是"会不会出事"的前提
     * @param guardPass 是否通过了数字/实体硬否决
     * @param cosine    归一化向量的余弦
     * @param sameText  归一化后是否逐字相同。在<b>同一作用域</b>内，它意味着这本来就是同一个问题
     */
    public record PairProbe(String leftId, String rightId, String scopeLabel,
                            boolean sameScope, boolean guardPass, double cosine, boolean sameText) {

        /**
         * 在阈值 t 下这一对会不会被误判成同一件事。
         *
         * <p>三个必要条件：同一个作用域（否则根本撞不上）、通过了硬否决、
         * 不是同一句话。缺任何一条都不构成"阈值该负责的假阳性"。
         */
        public boolean falsePositiveAt(double threshold) {
            return sameScope && guardPass && !sameText && cosine >= threshold - EPSILON;
        }
    }

    /** 一档阈值的成绩。 */
    public record SweepRow(double threshold,
                           int falsePositives,
                           int requiredHits,
                           int requiredTotal,
                           int synonymHits,
                           int synonymTotal) {

        public double requiredHitRate() {
            return requiredTotal == 0 ? 0d : (double) requiredHits / requiredTotal;
        }

        public double synonymHitRate() {
            return synonymTotal == 0 ? 0d : (double) synonymHits / synonymTotal;
        }
    }

    /** 一条改写样本在本阈值下的表现。写进报告，让"命中 11/14"这个数字可自检。 */
    public record ParaphraseRow(String id, String kind, String tenantId, String baseId,
                                String question, String baseQuestion,
                                boolean guardPass, double cosine, boolean hit) {
    }

    // ------------------------------------------------------------------
    // 构造探针
    // ------------------------------------------------------------------

    /**
     * 本标定的向量化来源 —— <b>它必须是"当前生效的那个模型"</b>。
     *
     * <p>这是本文件最重要的一处改动。此前三处向量计算直接写死 {@code HashEmbedding.embed}，
     * 于是"换模型后必须重跑标定"这句话在<b>代码上做不到</b> —— 除非有人来改这个文件。
     * 把它参数化之后，换模型只需换这一项，标定就真的能重跑，
     * 而"阈值依附于向量空间"这件事也从一句断言变成了可执行的实验（见
     * {@code SemanticCacheThresholdTransferTest}）。
     *
     * @param model 当前生效的向量模型
     */
    public static List<PairProbe> sameTenantPairs(List<EvalCase> cases, EmbeddingModel model) {
        List<PairProbe> out = new ArrayList<>();
        for (int i = 0; i < cases.size(); i++) {
            for (int j = i + 1; j < cases.size(); j++) {
                EvalCase a = cases.get(i);
                EvalCase b = cases.get(j);
                if (!a.tenantId().equals(b.tenantId())) {
                    continue;
                }
                out.add(probe(a, b, a.tenantId(), true, model));
            }
        }
        return List.copyOf(out);
    }

    /**
     * 跨租户、归一化后逐字相同的组合。阈值拦不住，只能靠 scope。
     *
     * <p>只保留"逐字相同"的那些：跨租户的不同提问本来就不会撞（scope 不同），
     * 把它们混进来只会稀释这一组的针对性。
     */
    public static List<PairProbe> crossTenantSameTextPairs(List<EvalCase> cases, EmbeddingModel model) {
        List<PairProbe> out = new ArrayList<>();
        for (int i = 0; i < cases.size(); i++) {
            for (int j = i + 1; j < cases.size(); j++) {
                EvalCase a = cases.get(i);
                EvalCase b = cases.get(j);
                if (a.tenantId().equals(b.tenantId())) {
                    continue;
                }
                PairProbe probe = probe(a, b, a.tenantId() + " → " + b.tenantId(), false, model);
                if (probe.sameText()) {
                    out.add(probe);
                }
            }
        }
        return List.copyOf(out);
    }

    private static PairProbe probe(EvalCase a, EvalCase b, String scopeLabel, boolean sameScope,
                                   EmbeddingModel model) {
        QuestionSignature sa = QuestionSignature.of(a.question());
        QuestionSignature sb = QuestionSignature.of(b.question());
        double cosine = EmbeddingModel.cosine(
                model.embed(sa.normalized()), model.embed(sb.normalized()));
        return new PairProbe(a.id(), b.id(), scopeLabel, sameScope,
                sa.compatibleWith(sb), cosine, sa.sameTextAs(sb));
    }

    // ------------------------------------------------------------------
    // 扫描
    // ------------------------------------------------------------------

    /**
     * 扫描阈值区间。
     *
     * @param pairs       负样本组合（必须不命中）
     * @param paraphrases 改写样本
     * @param baseById    改写样本指向的原始用例
     */
    public static List<SweepRow> sweep(List<PairProbe> pairs,
                                       List<CacheParaphrase> paraphrases,
                                       Map<String, EvalCase> baseById,
                                       EmbeddingModel model) {
        List<SweepRow> rows = new ArrayList<>();
        for (double t = SWEEP_START; t <= SWEEP_END + EPSILON; t += SWEEP_STEP) {
            double threshold = round2(t);

            int falsePositives = 0;
            for (PairProbe p : pairs) {
                if (p.falsePositiveAt(threshold)) {
                    falsePositives++;
                }
            }

            int requiredHits = 0;
            int requiredTotal = 0;
            int synonymHits = 0;
            int synonymTotal = 0;
            for (CacheParaphrase p : paraphrases) {
                boolean hit = wouldHit(baseQuestion(p, baseById), p.question(), threshold, model);
                if (CacheParaphrase.REQUIRED_KINDS.contains(p.kind())) {
                    requiredTotal++;
                    if (hit) {
                        requiredHits++;
                    }
                } else {
                    synonymTotal++;
                    if (hit) {
                        synonymHits++;
                    }
                }
            }
            rows.add(new SweepRow(threshold, falsePositives, requiredHits, requiredTotal,
                    synonymHits, synonymTotal));
        }
        return List.copyOf(rows);
    }

    /** 某个阈值下，question 会不会命中 alreadyCached 那条。 */
    public static boolean wouldHit(String alreadyCached, String question, double threshold,
                                   EmbeddingModel model) {
        QuestionSignature cached = QuestionSignature.of(alreadyCached);
        QuestionSignature query = QuestionSignature.of(question);
        if (!cached.compatibleWith(query)) {
            return false;
        }
        double cosine = EmbeddingModel.cosine(
                model.embed(cached.normalized()), model.embed(query.normalized()));
        return cosine >= threshold - EPSILON;
    }

    /** 逐条改写样本的表现。报告里必须列出它，否则"命中 11/14"无从核对。 */
    public static List<ParaphraseRow> paraphraseRows(List<CacheParaphrase> paraphrases,
                                                     Map<String, EvalCase> baseById,
                                                     double threshold,
                                                     EmbeddingModel model) {
        List<ParaphraseRow> rows = new ArrayList<>();
        for (CacheParaphrase p : paraphrases) {
            EvalCase base = baseById.get(p.base());
            String baseQuestion = baseQuestion(p, baseById);
            QuestionSignature sa = QuestionSignature.of(baseQuestion);
            QuestionSignature sb = QuestionSignature.of(p.question());
            double cosine = EmbeddingModel.cosine(
                    model.embed(sa.normalized()), model.embed(sb.normalized()));
            rows.add(new ParaphraseRow(p.id(), p.kind(), p.tenantId(), p.base(),
                    p.question(), baseQuestion, sa.compatibleWith(sb), cosine,
                    wouldHit(baseQuestion, p.question(), threshold, model)));
        }
        return List.copyOf(rows);
    }

    private static String baseQuestion(CacheParaphrase p, Map<String, EvalCase> baseById) {
        EvalCase base = baseById.get(p.base());
        if (base == null) {
            throw new IllegalStateException("改写样本 " + p.id() + " 指向了不存在的用例: " + p.base());
        }
        return base.question();
    }

    // ------------------------------------------------------------------
    // 结论
    // ------------------------------------------------------------------

    /**
     * 同一作用域内、不同提问的最高余弦 —— 它就是"阈值下界"。
     *
     * <p>这说明的是：任何低于它的阈值都必然产生假阳性。
     * 报告里必须写出这个数，因为只写"推荐 0.85"是没法复核的。
     */
    public static double maxThresholdPreventableCosine(List<PairProbe> pairs) {
        double max = 0d;
        for (PairProbe p : pairs) {
            if (p.sameScope() && p.guardPass() && !p.sameText() && p.cosine() > max) {
                max = p.cosine();
            }
        }
        return max;
    }

    /**
     * 全部组合的最高余弦，<b>不</b>排除逐字相同的那些。
     *
     * <p>专门给跨租户那一组用：它们的形态就是"逐字相同"，
     * 用 {@link #maxThresholdPreventableCosine} 去统计会得到 0.0000 ——
     * 一个看着安全、实际什么都没测的数字。
     */
    public static double maxCosine(List<PairProbe> pairs) {
        double max = 0d;
        for (PairProbe p : pairs) {
            if (p.guardPass() && p.cosine() > max) {
                max = p.cosine();
            }
        }
        return max;
    }

    /** 阈值下界对应的那一对。排障时最先要看的就是它。 */
    public static PairProbe tightestThresholdPreventable(List<PairProbe> pairs) {
        PairProbe best = null;
        for (PairProbe p : pairs) {
            if (!p.sameScope() || !p.guardPass() || p.sameText()) {
                continue;
            }
            if (best == null || p.cosine() > best.cosine()) {
                best = p;
            }
        }
        return best;
    }

    /** 被硬否决拦下的组合数。为 0 说明硬否决在这批样本上没起作用，值得警觉。 */
    public static int guardRejectedCount(List<PairProbe> pairs) {
        int n = 0;
        for (PairProbe p : pairs) {
            if (!p.guardPass()) {
                n++;
            }
        }
        return n;
    }

    /**
     * 推荐阈值 = 阈值下界 + 安全余量，向上取整到百分位。
     *
     * <p>为什么要有安全余量而不是"刚好比它高一点点"：这里的负样本只有几百对，
     * 而真实流量里的提问分布比评测集宽得多。余量买的是"没见过的组合也不至于立刻踩线"。
     *
     * @param margin 安全余量，建议 0.02 ~ 0.05
     */
    public static double recommendedThreshold(List<PairProbe> pairs, double margin) {
        return round2(Math.min(0.99d, maxThresholdPreventableCosine(pairs) + margin));
    }

    private static double round2(double v) {
        return Math.round(v * 100d) / 100d;
    }

    // ------------------------------------------------------------------
    // 报告
    // ------------------------------------------------------------------

    /**
     * 工作负载命中率：把"一轮首问 + 一轮原样重复 + 一轮改写"合起来算。
     *
     * <h2>为什么要分开报三段，而不是只报一个总命中率</h2>
     * "原样重复"的命中率必然是 100%（归一化后逐字相同），把它和"改写"混在一起算平均，
     * 得到的数字几乎完全由"重复占比"决定 —— 只要在脚本里多问几遍原句，
     * 命中率就能刷到 90% 以上。那个数字没有信息量。三段分开报，
     * 读的人一眼就知道系统在哪种流量下有效。
     */
    public record WorkloadHitRate(int firstRoundLookups,
                                  int repeatLookups,
                                  int repeatHits,
                                  int paraphraseLookups,
                                  int paraphraseHits) {

        public int totalLookups() {
            return firstRoundLookups + repeatLookups + paraphraseLookups;
        }

        public int totalHits() {
            return repeatHits + paraphraseHits;
        }

        public double overall() {
            return totalLookups() == 0 ? 0d : (double) totalHits() / totalLookups();
        }
    }

    public static String renderMarkdown(String generatedAt,
                                        double configuredThreshold,
                                        List<EvalCase> cases,
                                        List<PairProbe> sameTenant,
                                        List<PairProbe> crossTenant,
                                        List<SweepRow> sweep,
                                        List<ParaphraseRow> paraphraseRows,
                                        double recommended,
                                        WorkloadHitRate workload,
                                        EmbeddingModel model) {
        StringBuilder md = new StringBuilder();
        md.append("# AgentHub 语义缓存标定报告\n\n");
        md.append("- 生成时间：").append(generatedAt).append('\n');
        md.append("- 向量化：").append(model.describe())
                .append("　modelId=`").append(model.modelId()).append("`").append('\n');
        md.append("- 评测集用例数：").append(cases.size()).append('\n');
        md.append("- 改写样本数：").append(paraphraseRows.size()).append('\n');
        md.append("- 当前生效阈值：").append(configuredThreshold).append('\n');
        md.append("- 本次标定推荐阈值：").append(recommended).append("\n\n");
        md.append("> **本报告的所有数字只对上面这个 modelId 成立。** "
                + "阈值依附于向量空间，换模型必须重跑本标定，不能沿用。\n\n");

        md.append("## 一、负样本（必须不命中）\n\n");
        md.append("| 组别 | 组合数 | 最高余弦 | 判据 | 该组中的最紧一对 |\n| --- | --- | --- | --- | --- |\n");
        PairProbe tightest = tightestThresholdPreventable(sameTenant);
        md.append("| 同租户异问 | ").append(sameTenant.size())
                .append(" | ").append(fmt(maxThresholdPreventableCosine(sameTenant)))
                .append(" | 阈值必须拦住 | ")
                .append(tightest == null ? "-"
                        : tightest.leftId() + " ↔ " + tightest.rightId() + "（" + fmt(tightest.cosine()) + "）")
                .append(" |\n");
        md.append("| 跨租户同问 | ").append(crossTenant.size())
                .append(" | ").append(fmt(maxCosine(crossTenant)))
                .append(" | 阈值<b>拦不住</b>，只能靠 scope | ")
                .append(crossTenant.isEmpty() ? "-" : crossTenant.get(0).leftId() + " ↔ " + crossTenant.get(0).rightId())
                .append(" |\n\n");
        md.append("> 同租户异问中有 ").append(guardRejectedCount(sameTenant))
                .append(" 组被「硬否决」（数字或拉丁实体不一致）直接拦下，不参与最高余弦统计。\n");
        md.append("> 这是硬否决存在的意义：把一部分组合从「边算边赌」变成「直接否决」。\n\n");

        md.append("## 二、阈值扫描\n\n");
        md.append("| 阈值 | 假阳性 | 标点/前缀类命中 | 同义改写类命中 |\n| --- | --- | --- | --- |\n");
        for (SweepRow row : sweep) {
            md.append("| ").append(fmt(row.threshold()))
                    .append(" | ").append(row.falsePositives() == 0 ? "0 ✅" : String.valueOf(row.falsePositives()))
                    .append(" | ").append(row.requiredHits()).append("/").append(row.requiredTotal())
                    .append(" | ").append(row.synonymHits()).append("/").append(row.synonymTotal())
                    .append(" |\n");
        }
        md.append('\n');

        md.append("## 三、改写样本逐条明细（阈值 ").append(configuredThreshold).append("）\n\n");
        md.append("| 样本 | 类型 | 租户 | 原始提问 | 改写问法 | 硬否决 | 余弦 | 是否命中 |\n");
        md.append("| --- | --- | --- | --- | --- | --- | --- | --- |\n");
        for (ParaphraseRow row : paraphraseRows) {
            md.append("| ").append(row.id())
                    .append(" | ").append(row.kind())
                    .append(" | ").append(row.tenantId())
                    .append(" | ").append(row.baseQuestion())
                    .append(" | ").append(row.question())
                    .append(" | ").append(row.guardPass() ? "通过" : "**拦下**")
                    .append(" | ").append(fmt(row.cosine()))
                    .append(" | ").append(row.hit() ? "命中" : "未命中")
                    .append(" |\n");
        }
        md.append('\n');

        md.append("## 四、命中率（混合工作负载）\n\n");
        md.append("| 段 | 查询数 | 命中数 | 命中率 |\n| --- | --- | --- | --- |\n");
        md.append(rateRow("首轮首问（缓存为空）", workload.firstRoundLookups(), 0));
        md.append(rateRow("第二轮原样重复", workload.repeatLookups(), workload.repeatHits()));
        md.append(rateRow("改写问法", workload.paraphraseLookups(), workload.paraphraseHits()));
        md.append("| **合计** | ").append(workload.totalLookups())
                .append(" | ").append(workload.totalHits())
                .append(" | ").append(pct(workload.overall()))
                .append(" |\n\n");
        md.append("> 「首轮首问」命中率必然为 0：缓存是空的，这一轮的作用是把它填满。\n");
        md.append("> 真实稳态下这个占比远低于 1/3 —— 上面的合计值因此是一个<b>偏保守</b>的下界。\n\n");

        md.append("## 五、结论\n\n");
        md.append("1. 阈值下界由同租户异问的最高余弦决定：**")
                .append(fmt(maxThresholdPreventableCosine(sameTenant)))
                .append("**。任何低于它的阈值都必然产生假阳性。\n");
        md.append("2. 引入安全余量后推荐 **").append(recommended)
                .append("**（本次生效值 ").append(configuredThreshold).append("）。\n");
        md.append("3. 跨租户同问的相似度是 ").append(fmt(maxCosine(crossTenant)))
                .append("，**只能靠 scope 隔离**；缓存键里漏掉租户维度就是数据泄漏，与阈值无关。\n");
        md.append("4. 同义改写类的命中率取决于向量模型本身 —— 本报告的比较全部发生在 ")
                .append("`").append(model.modelId()).append("` 这一个向量空间内。")
                .append("换成真 embedding 模型（或任何另一个模型）后，"
                        + "表格里的余弦与推荐阈值<b>都不可沿用</b>，必须用新模型重跑本标定：")
                .append("那正是 `SemanticCacheThresholdTransferTest` 实测演示的事。\n");
        return md.toString();
    }

    private static String rateRow(String name, int lookups, int hits) {
        return "| " + name + " | " + lookups + " | " + hits
                + " | " + pct(lookups == 0 ? 0d : (double) hits / lookups) + " |\n";
    }

    private static String pct(double v) {
        return String.format("%.1f%%", v * 100d);
    }

    private static String fmt(double v) {
        return String.format("%.4f", v);
    }

    /** 按改动类型分组统计，报告与断言共用。 */
    public static Map<String, int[]> byKind(List<ParaphraseRow> rows) {
        Map<String, int[]> out = new LinkedHashMap<>();
        for (String kind : List.of("punct", "prefix", "synonym")) {
            out.put(kind, new int[]{0, 0});
        }
        for (ParaphraseRow row : rows) {
            int[] cell = out.get(row.kind());
            if (cell == null) {
                continue;
            }
            cell[1]++;
            if (row.hit()) {
                cell[0]++;
            }
        }
        return out;
    }
}
