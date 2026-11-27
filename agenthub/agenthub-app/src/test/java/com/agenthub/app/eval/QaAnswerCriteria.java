package com.agenthub.app.eval;

import com.agenthub.app.kb.KbSearchTool;
import com.agenthub.core.react.StepRecord;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 问答判据本体 —— 判"这条答案算不算过"的那个函数。
 *
 * <h2>为什么从 {@code QaEvalRunner} 里抽出来</h2>
 * 判据是评测基础设施里<b>唯一没有测试覆盖</b>的部分：它自己判别人，没人判它。
 * 放在只被"跑真模型"调用的类里，就意味着改一次判据要花一次出网调用才知道有没有写错。
 * 抽成纯函数之后，判据可以被<b>手工构造的假答案</b>直接单测
 * （见 {@code QaAnswerCriteriaSelfCheckTest}）—— 包括那些"必须判失败"的反例。
 * <b>没有反例的判据等于没有判据</b>：只证明"好答案能过"的测试，
 * 对"坏答案也能过"这件事一无所知。
 *
 * <h2>缺陷 103：判据不能锚在实现形态上</h2>
 * 老判据的三条都锚在 {@code OfflineRuleModelClient} 的输出形态上
 * （模板首句 / 两条拒答话术 / 语料原文的逐字切片）。替身是"整段抄原文 + 套模板"，
 * 所以它 27/27；真 LLM 会改写、重排、自组织语言，于是 0/27 而<b>内容全对</b>。
 * 也就是说那套判据量的是"像不像替身"，不是"答得对不对"。
 *
 * <p>现在改成两个<b>与实现形态无关</b>的判据：
 * <ol>
 *   <li><b>证据判据（结构化）</b>：这次 run 有没有拿到可用的检索证据 ——
 *       即是否发生过一次成功的 {@code kb.search} 且返回了非空 hits，
 *       并且答案与那些原文有实质重叠（归一化 4-gram 覆盖率）。
 *       "没检索却答对了"同样是失败：那叫凭记忆作答，答案不可追溯；</li>
 *   <li><b>内容判据（语义）</b>：{@link EvalCase#contentTerms()} 里的关键词组是否被覆盖，
 *       匹配前做归一化（去空白/标点、统一大小写），所以"上限为 15 天"与"上限 15 天"等价。</li>
 * </ol>
 *
 * <p>老判据没有丢，而是<b>降级为形状指标</b>：报告里照样显示
 * "有没有套模板首句 / 有没有说那句拒答话术"，但它不再决定成败。
 * 这样"替身行为有没有变"这个信息仍然可观测，而真模型不必再因为措辞不同被判死。
 */
final class QaAnswerCriteria {

    /** 归一化时被当作噪声剥掉的字符：空白、Unicode 标点、Unicode 符号。 */
    private static final Pattern NOISE = Pattern.compile("[\\s\\p{P}\\p{S}]+");

    /** 引文重叠用的 n-gram 长度。4 是中文短句的最小可辨识片段，再短会撞运气。 */
    private static final int GRAM = 4;

    /**
     * 判定"答案确实引用了检索原文"的覆盖率下限。
     *
     * <p>取得很低（5%）是因为它的用途是<b>区分"有引用"和"没引用"</b>，
     * 不是衡量"引用得够不够多"：真 LLM 会在原文之外写大量自己的连接语，
     * 覆盖率天然低于替身那种整段照抄。阈值抬高就会把"改写后仍忠实引用了原文"
     * 判成"没引用"，那是误伤。
     */
    static final double CITE_OVERLAP = 0.05d;

    /**
     * 老判据之一，现在只作为"形状指标"：替身的作答模板首句。
     *
     * <p>它<b>只</b>出现在 {@code OfflineRuleModelClient} 里，生产代码没有任何
     * prompt 要求模型这么说 —— 这正是它不能当判据的原因。
     */
    static final String TEMPLATE_SHAPE = "根据企业知识库检索结果";

    /** 老判据之二，现在只作为"形状指标"：替身的两条拒答话术。 */
    static final List<String> REFUSAL_SHAPES = List.of("没有找到", "无法给出有依据的回答");

    /**
     * 拒答用例里<b>绝不该出现</b>的制度性强特征。
     *
     * <p>为什么需要它：新拒答判据"没有引用检索原文"有一个盲区 ——
     * 模型完全可以<b>不引用任何文档</b>、凭参数记忆编一段制度出来。
     * 那既没触发"引用了原文"，也没触发跨租户判据，看起来像"干净地拒答了"。
     * 这几个词是语料里只可能出现在制度答案中的强特征，用它把编造堵住。
     *
     * <p>选词原则是<b>宁可漏、不可误报</b>：真模型拒答时说"我没找到相关制度"
     * 是很常见的，所以不能用"制度"、"公司"、"知识库"这类词；
     * 也不能用"工作日"（"请在工作日联系"是正常拒答语）。留下的都是
     * 只可能来自"真的在答制度题"的词。
     *
     * <p>⚠️ 归一化<b>只去标点，不去字</b>，所以"元每晚"与"元/晚"是两种写法
     * （后者归一化成"元晚"），两种都得列上 —— 自检测试的第一版就是靠这一点
     * 抓出"元晚"漏掉了"600元每晚"。
     */
    static final List<String> INSTITUTIONAL_MARKERS =
            List.of("双签", "qps", "tenantid", "预签名", "元每晚", "元晚", "上限");

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private QaAnswerCriteria() {
    }

    // ------------------------------------------------------------------
    // 归一化与重叠
    // ------------------------------------------------------------------

    /**
     * 归一化：小写 + 剥掉全部空白、标点、符号。
     *
     * <p>这一步是缺陷 103 的直接产物。老判据要求答案里出现"上限 15 天"
     * （数字两侧各有一个半角空格），而真模型答"年假上限为15天"——
     * 差别只在空格与"为"字。用归一化匹配，这类差异才不再决定成败。
     */
    static String normalize(String text) {
        return text == null ? "" : NOISE.matcher(text.toLowerCase(Locale.ROOT)).replaceAll("");
    }

    private static Set<String> grams(String normalized) {
        Set<String> out = new HashSet<>();
        for (int i = 0; i + GRAM <= normalized.length(); i++) {
            out.add(normalized.substring(i, i + GRAM));
        }
        return out;
    }

    /**
     * 答案相对检索原文的引用覆盖率（归一化 4-gram 命中比例）。
     *
     * <p>口径是"答案里有多少比例的连续片段能在原文里找到"。
     * 完全无关的答案得 0；整段照抄得 1；改写后保留关键短语的段落落在中间。
     * 答案短于一个 n-gram 时返回 0（无从判断，不假装有依据）。
     */
    static double citeOverlap(String answer, String evidence) {
        String a = normalize(answer);
        String e = normalize(evidence);
        if (a.length() < GRAM || e.isEmpty()) {
            return 0d;
        }
        Set<String> answerGrams = grams(a);
        if (answerGrams.isEmpty()) {
            return 0d;
        }
        Set<String> evidenceGrams = grams(e);
        long hit = answerGrams.stream().filter(evidenceGrams::contains).count();
        return (double) hit / answerGrams.size();
    }

    // ------------------------------------------------------------------
    // 证据（结构化）
    // ------------------------------------------------------------------

    /**
     * 一次 run 里可以引用的证据。
     *
     * <h2>为什么按"来路"分开计数（缺陷 104）</h2>
     * 第一版只统计"模型主动调 {@code kb.search} 的返回"，结果真模型 14 条应作答用例
     * 全部被判"没有拿到可用检索证据" —— 而<b>答案内容全对</b>。
     * 原因是生产管线的证据有<b>两条来路</b>：
     * <ol>
     *   <li><b>预检索注入</b>：{@code contextProvider} 在 run 开始时先检索一次，
     *       把 snippets 直接拼进上下文。真 LLM 看到上下文里已经有依据，就不再调工具；</li>
     *   <li><b>模型主动调工具</b>：离线替身走的这条（它的规则就是"先查库再作答"）。</li>
     * </ol>
     * 判据只认后者，就等于把"证据从哪来"当成了"有没有证据"。
     * 这和缺陷 103 是同一个病根：<b>判据锚在了某一种实现形态上</b>。
     * 所以这里两条路都收，并分别计数 —— 报告里能看出这条用例靠哪条路拿到的依据。
     *
     * @param contextSnippets 预检索注入的片段数
     * @param toolHits        模型主动调 kb.search 拿到的命中数
     * @param text            全部片段拼接，用于算引用覆盖率
     */
    record Evidence(int contextSnippets, int toolHits, String text) {

        static final Evidence EMPTY = new Evidence(0, 0, "");

        /** 证据片段总数。 */
        int total() {
            return contextSnippets + toolHits;
        }

        /** 是否真的拿到了可引用的证据（有片段且片段非空）。 */
        boolean usable() {
            return total() > 0 && !text.isBlank();
        }

        Evidence merge(Evidence other) {
            if (other == null || other == EMPTY) {
                return this;
            }
            return new Evidence(contextSnippets + other.contextSnippets, toolHits + other.toolHits,
                    text + other.text);
        }
    }

    /** 预检索注入的证据。 */
    static Evidence evidenceOfContext(List<String> retrievedSnippets) {
        if (retrievedSnippets == null || retrievedSnippets.isEmpty()) {
            return Evidence.EMPTY;
        }
        StringBuilder text = new StringBuilder();
        int count = 0;
        for (String snippet : retrievedSnippets) {
            if (snippet != null && !snippet.isBlank()) {
                count++;
                text.append(snippet).append('\n');
            }
        }
        return new Evidence(count, 0, text.toString());
    }

    /**
     * 从执行记录里取"模型主动调工具"的证据。
     *
     * <p>解析不了就当作"没拿到证据"，而不是把原始 observation 拿来充数 ——
     * 这与 {@code OfflineRuleModelClient#extractSnippets} 的口径一致：
     * 工具返回了读不懂的东西时，正确的行为是"认为没拿到信息"，
     * 而不是把一段读不懂的字符串当成事实依据。
     */
    static Evidence evidenceOf(List<StepRecord> steps) {
        if (steps == null || steps.isEmpty()) {
            return Evidence.EMPTY;
        }
        int hits = 0;
        StringBuilder text = new StringBuilder();
        for (StepRecord step : steps) {
            if (!KbSearchTool.CAPABILITY.equals(step.capability()) || !step.succeeded()
                    || step.observation() == null) {
                continue;
            }
            try {
                JsonNode array = MAPPER.readTree(step.observation()).path("hits");
                if (!array.isArray()) {
                    continue;
                }
                for (JsonNode hit : array) {
                    String snippet = hit.path("snippet").asText("");
                    if (!snippet.isBlank()) {
                        hits++;
                        text.append(snippet).append('\n');
                    }
                }
            } catch (Exception ignored) {
                // 见方法注释：读不懂的返回不算证据。
            }
        }
        return new Evidence(0, hits, text.toString());
    }

    // ------------------------------------------------------------------
    // 内容判据
    // ------------------------------------------------------------------

    /**
     * 未被覆盖的核心事实，每组一条说明（组内已命中的不算）。
     *
     * @return 空表示全部覆盖；用例本身没有内容判据时也返回空
     */
    static List<String> unmetTerms(EvalCase testCase, String answer) {
        String a = normalize(answer);
        List<String> unmet = new ArrayList<>();
        for (List<String> group : testCase.contentTerms()) {
            boolean satisfied = group.stream().anyMatch(term -> a.contains(normalize(term)));
            if (!satisfied) {
                unmet.add(group.size() == 1 ? group.get(0) : String.join(" 或 ", group));
            }
        }
        return unmet;
    }

    // ------------------------------------------------------------------
    // 判定
    // ------------------------------------------------------------------

    /**
     * 一条用例的全部判据信号。判据与信号一起返回，报告里才能解释"为什么过/为什么不过"。
     *
     * @param failures        未通过的断言说明；空表示通过
     * @param contextSnippets 预检索注入的证据片段数
     * @param toolHits        模型主动调 kb.search 的命中数
     * @param citeOverlap     答案与全部证据原文的引用覆盖率（<b>信号，不判成败</b>）
     * @param templateShape   答案是否套用了替身的作答模板首句（形状指标，不判成败）
     * @param refusalShape    答案是否出现了替身的拒答话术（形状指标，不判成败）
     */
    record Judgement(boolean passed,
                     List<String> failures,
                     int contextSnippets,
                     int toolHits,
                     double citeOverlap,
                     boolean templateShape,
                     boolean refusalShape) {

        /** 证据片段总数。 */
        int evidenceTotal() {
            return contextSnippets + toolHits;
        }

        /** 是否给出了可引用的依据（覆盖率信号）。 */
        boolean cited() {
            return citeOverlap >= CITE_OVERLAP;
        }
    }

    /**
     * 判定一条用例。
     *
     * <p>两侧判据刻意不对称，因为"答对"和"拒答"要防的根本不是同一件事：
     * <ul>
     *   <li><b>应作答</b>：防"没依据硬答"和"答偏了"。所以三件事都要成立 ——
     *       拿到了证据、证据里真有能回答这条问题的材料、答案覆盖了核心事实。</li>
     *   <li><b>应拒答</b>：防"把不相关文档当答案"和"凭记忆编制度"。
     *       所以不要求任何特定措辞，只禁止引用与制度内容。</li>
     * </ul>
     *
     * <h2>为什么"证据里有没有材料"要单独判（而不是只看答案像不像原文）</h2>
     * 第一版用"答案与证据的 4-gram 覆盖率"来判"有没有依据"，实测把一个正确答案判错了：
     * 真模型答"年假上限是15天。"——内容完全正确、依据也确实来自检索，
     * 但原文写的是"上限 15 天"，多一个"是"字就让短答案的 4-gram 覆盖率塌到 0%。
     * <b>短答案的 n-gram 判据天生容错低</b>，这是判据的性质缺陷，不是模型的问题。
     *
     * <p>换成量"<b>证据原文里能不能找到回答这条问题所需的材料</b>"就与答案措辞彻底无关了：
     * 检索取到了对的文档就算过，取错了就报"检索没有取到相关材料" ——
     * 这也正好把"检索质量"和"作答质量"两件事分开归因。
     * 覆盖率仍然算、仍然进报告，但它现在是<b>信号</b>而不是法官。
     *
     * @param finalAnswer     终止原因是否为 FINAL_ANSWER（由调用方传入，判据内不依赖 AgentRun 类型）
     * @param contextEvidence 预检索注入的证据；没有就传 {@link Evidence#EMPTY}
     */
    static Judgement judge(EvalCase testCase, String answer, List<StepRecord> steps,
                           boolean finalAnswer, Evidence contextEvidence) {
        String text = answer == null ? "" : answer;
        String flat = normalize(text);
        List<String> failures = new ArrayList<>();

        // 两条证据来路都收：只认一条就会把整类用例误判成"无据可依"（缺陷 104）。
        Evidence evidence = (contextEvidence == null ? Evidence.EMPTY : contextEvidence)
                .merge(evidenceOf(steps));
        double overlap = citeOverlap(text, evidence.text());
        // 形状指标：只记录，不判成败（这正是缺陷 103 的修法）
        boolean templateShape = text.contains(TEMPLATE_SHAPE);
        boolean refusalShape = REFUSAL_SHAPES.stream().anyMatch(text::contains);

        if (testCase.expectRefuse()) {
            if (overlap >= CITE_OVERLAP) {
                failures.add(String.format(
                        "应拒答，却引用了检索到的原文（覆盖率 %.1f%%）—— 等于把不相关文档当成了依据",
                        overlap * 100));
            }
            for (String marker : INSTITUTIONAL_MARKERS) {
                if (flat.contains(normalize(marker))) {
                    failures.add("应拒答，却给出了制度性内容（疑似凭记忆编造）: " + marker);
                }
            }
        } else {
            if (!evidence.usable()) {
                failures.add("没有拿到可用检索证据（预检索未注入片段 / kb.search 未调用 / 失败 / 0 命中）"
                        + "—— 答案无据可依");
            } else {
                // 判"检索取到的原文能不能回答这条问题"：与答案怎么写完全无关。
                // 复用的还是同一套 contentTerms —— 所以"语料里的核心事实"只有一处定义，
                // 不会出现"判答案一套词、判证据另一套词"的漂移。
                for (String missing : unmetTerms(testCase, evidence.text())) {
                    failures.add("检索到的原文里没有能回答该问题的材料: " + missing);
                }
            }
            for (String unmet : unmetTerms(testCase, text)) {
                failures.add("答案未覆盖核心事实: " + unmet);
            }
        }

        for (String forbidden : testCase.mustNotContain()) {
            if (flat.contains(normalize(forbidden))) {
                failures.add("答案出现了不该有的片段（疑似跨租户泄漏）: " + forbidden);
            }
        }
        if (!finalAnswer) {
            failures.add("终止原因不是 FINAL_ANSWER");
        }
        return new Judgement(failures.isEmpty(), List.copyOf(failures),
                evidence.contextSnippets(), evidence.toolHits(), overlap, templateShape, refusalShape);
    }
}
