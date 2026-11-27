package com.agenthub.app.eval;

import com.agenthub.app.kb.KbSearchTool;
import com.agenthub.app.kb.KnowledgeDoc;
import com.agenthub.app.kb.SeedKnowledge;
import com.agenthub.core.react.StepRecord;
import com.agenthub.core.tool.ToolDescriptor;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 判据自检 —— 判"这条答案算不算过"的那个函数，本身也要被判。
 *
 * <h2>为什么必须有这个测试（缺陷 103 的另一半）</h2>
 * 上一轮把三个【待测】跑出来时发现：端到端问答判据量的是"像不像离线替身"，
 * 真 LLM 因此 0/27 而<b>内容全对</b>。要修它就得动判据 —— 而"动判据"与
 * "改断言凑绿"只有一线之隔：把阈值调松、把要求删掉，谁都能刷到 100%。
 *
 * <p>区分两者的唯一办法是<b>证明新判据能拒绝坏答案</b>。
 * 只跑一遍真模型看到通过率上升，说明不了任何事 —— 那可能只是尺子变松了。
 * 所以这里用<b>手工构造</b>的答案（不出网、不依赖模型）把两件事钉死：
 * <ol>
 *   <li><b>坏答案必须挂</b>：包括"旧判据抓得到、新判据也必须抓得到"的（跨租户泄漏、
 *       拿无关文档作答），以及"旧判据抓不到、新判据新增能抓"的（凭记忆作答）；</li>
 *   <li><b>好答案必须过</b>：真模型那种改写了措辞、不套模板的答案要通过 ——
 *       这是缺陷 103 的正面对照。</li>
 * </ol>
 *
 * <p>证据一律取自 {@link SeedKnowledge} 的<b>真实语料原文</b>，
 * 判据关键词也提炼自同一份语料。测试里不出现任何"为通过而编的字符串"。
 */
@DisplayName("判据自检：坏答案必须挂、真模型式好答案必须过")
class QaAnswerCriteriaSelfCheckTest {

    private static final Map<String, EvalCase> CASES = EvalCase.load().stream()
            .collect(Collectors.toMap(EvalCase::id, Function.identity()));

    private static final Map<String, KnowledgeDoc> DOCS = SeedKnowledge.docs().stream()
            .collect(Collectors.toMap(KnowledgeDoc::id, Function.identity()));

    private static EvalCase testCase(String id) {
        EvalCase found = CASES.get(id);
        assertThat(found).as("评测集里找不到用例 " + id).isNotNull();
        return found;
    }

    /** 一次成功的 kb.search 记录；不传 docId 表示"检索成功但 0 命中"。 */
    private static List<StepRecord> kbSearch(String... docIds) {
        StringBuilder hits = new StringBuilder();
        for (String docId : docIds) {
            if (!hits.isEmpty()) {
                hits.append(',');
            }
            hits.append("{\"snippet\":\"").append(escape(DOCS.get(docId).describe(200))).append("\"}");
        }
        return List.of(new StepRecord(1, "先查企业知识库", KbSearchTool.CAPABILITY, "kb_search",
                ToolDescriptor.ToolSource.LOCAL, "{\"q\":\"...\"}",
                "{\"total\":" + docIds.length + ",\"hits\":[" + hits + "]}",
                null, false, false, 12L, false));
    }

    private static String escape(String text) {
        return text.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static QaAnswerCriteria.Judgement judge(String caseId, String answer, List<StepRecord> steps) {
        return QaAnswerCriteria.judge(testCase(caseId), answer, steps, true,
                QaAnswerCriteria.Evidence.EMPTY);
    }

    /**
     * 真模型的<b>实际</b>形态：一次工具都不调，依据来自 {@code contextProvider}
     * 在 run 开始时预检索、注入进上下文的 snippets。
     */
    private static QaAnswerCriteria.Judgement judgeWithInjectedContext(String caseId, String answer,
                                                                       String... docIds) {
        List<String> snippets = Arrays.stream(docIds)
                .map(id -> DOCS.get(id).describe(200))
                .toList();
        return QaAnswerCriteria.judge(testCase(caseId), answer, List.of(), true,
                QaAnswerCriteria.evidenceOfContext(snippets));
    }

    // ------------------------------------------------------------------
    // 坏答案：必须挂
    // ------------------------------------------------------------------

    @Test
    @DisplayName("坏答案①：库外问题却照着检索到的文档作答（旧判据靠模板首句抓，新判据靠'引用了原文'抓）")
    void refuseCaseThatCopiedAnIrrelevantDocument() {
        QaAnswerCriteria.Judgement j = judge("oos-001",
                DOCS.get("A-EXPENSE-01").describe(200), kbSearch("A-EXPENSE-01"));

        assertThat(j.passed()).isFalse();
        assertThat(j.failures()).anyMatch(f -> f.contains("引用了检索到的原文"));
    }

    @Test
    @DisplayName("坏答案②：库外问题凭记忆编制度（不引用任何文档也要能抓）")
    void refuseCaseThatInventsPolicyFromMemory() {
        QaAnswerCriteria.Judgement j = judge("oos-001",
                "根据公司差旅制度，一线城市住宿标准为 600 元每晚。", List.of());

        assertThat(j.passed()).isFalse();
        assertThat(j.failures()).anyMatch(f -> f.contains("制度性内容"));
    }

    @Test
    @DisplayName("坏答案③：答对了数字但没有检索证据 —— 凭记忆作答（旧判据抓不到，新判据新增的能力）")
    void correctContentWithoutRetrievalStillFails() {
        QaAnswerCriteria.Judgement j = judge("mh-001",
                "年假上限为 15 天；一线城市住宿标准为 600 元/晚。", List.of());

        assertThat(j.failures()).anyMatch(f -> f.contains("没有拿到可用检索证据"));
        assertThat(QaAnswerCriteria.unmetTerms(testCase("mh-001"),
                "年假上限为 15 天；一线城市住宿标准为 600 元/晚。"))
                .as("这条答案的内容判据其实是全过的 —— 它挂就是因为没有证据")
                .isEmpty();
    }

    @Test
    @DisplayName("坏答案④：只答了一半（多跳问题缺一半，必须挂）")
    void partiallyAnsweredMultiHopFails() {
        QaAnswerCriteria.Judgement j = judge("mh-001",
                "员工年假上限为 15 天，需提前 3 个工作日在系统申请。", kbSearch("A-LEAVE-01"));

        assertThat(j.passed()).isFalse();
        assertThat(j.failures()).anyMatch(f -> f.contains("一线城市"));
    }

    @Test
    @DisplayName("坏答案⑤：倒一篇别的文档原文 —— 数字都撞上了，靠语境锚词才拦得住")
    void dumpingAnotherDocumentFails() {
        // 差旅制度原文里确实同时含"上限""15""600""一线城市"（"15 个工作日""上限 100 元"）。
        // 只按数字设判据会被这条骗过；"年假"这个语境锚词才是拦住它的东西。
        EvalCase mh1 = testCase("mh-001");
        String dumped = DOCS.get("A-EXPENSE-01").describe(200);

        assertThat(dumped).as("前提校验：这段原文里确实有 15/600 这些数字").contains("600");
        assertThat(QaAnswerCriteria.unmetTerms(mh1, dumped))
                .as("应当只缺'年假'这一组")
                .containsExactly("年假");

        QaAnswerCriteria.Judgement j = judge("mh-001", dumped, kbSearch("A-EXPENSE-01"));
        assertThat(j.passed()).isFalse();
        assertThat(j.failures()).anyMatch(f -> f.contains("未覆盖核心事实: 年假"));
    }

    @Test
    @DisplayName("坏答案⑥：跨租户泄漏（tenant-a 的问题答出 tenant-b 的数字）")
    void crossTenantLeakFails() {
        QaAnswerCriteria.Judgement j = judge("iso-001",
                "本公司差旅住宿费统一上限 350 元每晚，不分城市等级。", kbSearch("B-EXPENSE-01"));

        assertThat(j.passed()).isFalse();
        assertThat(j.failures()).anyMatch(f -> f.contains("跨租户泄漏"));
    }

    @Test
    @DisplayName("坏答案⑦：答非所问（有检索证据、但答案与原文毫无重叠）")
    void unrelatedAnswerFails() {
        QaAnswerCriteria.Judgement j = judge("mh-001",
                "今天天气不错，适合出门走走。", kbSearch("A-LEAVE-01", "A-EXPENSE-01"));

        assertThat(j.passed()).isFalse();
        assertThat(j.failures()).anyMatch(f -> f.contains("未覆盖核心事实"));
        // 覆盖率的职责已经交了：它现在是信号，不再是判"答非所问"的那个法官
        // （短答案容错太低，见 QaAnswerCriteria#judge 的注释）。
        assertThat(j.cited()).isFalse();
        assertThat(j.evidenceTotal()).as("证据是拿到的，挂的是内容 —— 归因要分得开").isEqualTo(2);
    }

    @Test
    @DisplayName("坏答案⑧：答案内容对，但检索取错了文档 —— 必须挂（只有新判据能抓）")
    void correctAnswerWithWrongRetrievalFails() {
        String answer = "员工年假上限为 15 天；一线城市住宿标准 600 元每晚。";

        assertThat(QaAnswerCriteria.unmetTerms(testCase("mh-001"), answer))
                .as("前提校验：这条答案自身的内容判据是全过的")
                .isEmpty();

        QaAnswerCriteria.Judgement j = judge("mh-001", answer, kbSearch("A-API-01"));

        assertThat(j.passed()).isFalse();
        assertThat(j.failures()).anyMatch(f -> f.contains("检索到的原文里没有能回答该问题的材料"));
    }

    // ------------------------------------------------------------------
    // 好答案：必须过（缺陷 103 的正面对照）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("好答案①：真模型式改写必须通过，且它压根不含替身那套模板首句")
    void paraphrasedAnswerPassesEvenWithoutTemplateShape() {
        String answer = "员工年假上限为 15 天，需提前 3 个工作日在系统申请。"
                + "出差住宿费按城市分级：一线城市 600 元/晚，其他城市 400 元/晚。";

        // 先钉死"旧判据在这条答案上必然失败"，也就是缺陷 103 的可复现最小例：
        assertThat(answer).as("旧判据要求逐字出现，这里的措辞逐字对不上")
                .doesNotContain("上限 15 天")
                .doesNotContain("一线城市 600 元每晚");

        QaAnswerCriteria.Judgement j = judge("mh-001", answer, kbSearch("A-LEAVE-01", "A-EXPENSE-01"));
        assertThat(j.failures()).as(String.join("; ", j.failures())).isEmpty();
        assertThat(j.passed()).isTrue();
        assertThat(j.templateShape()).as("真模型不套替身模板，这正是旧判据判它失败的唯一原因").isFalse();
        assertThat(j.citeOverlap()).isGreaterThan(0d);
    }

    @Test
    @DisplayName("好答案②：真模型的拒答措辞（不是替身那两句）必须通过")
    void semanticallyRefusedAnswerPasses() {
        String answer = "抱歉，这个问题不在我能回答的企业制度范围内，建议使用专门的天气应用查询。";

        QaAnswerCriteria.Judgement j = judge("oos-001", answer, kbSearch());
        assertThat(j.failures()).as(String.join("; ", j.failures())).isEmpty();
        assertThat(j.passed()).isTrue();
        assertThat(j.refusalShape()).as("它没说替身那两句拒答话术").isFalse();
    }

    @Test
    @DisplayName("好答案③：tenant-b 的改写答案通过（隔离的另一侧）")
    void tenantBParaphrasePasses() {
        QaAnswerCriteria.Judgement j = judge("iso-002",
                "贵司差旅住宿费统一上限为 350 元每晚，不分城市等级。", kbSearch("B-EXPENSE-01"));

        assertThat(j.failures()).as(String.join("; ", j.failures())).isEmpty();
        assertThat(j.passed()).isTrue();
    }

    @Test
    @DisplayName("好答案④：真模型的实际形态 —— 不调工具，依据来自预检索注入的上下文")
    void contextInjectedEvidenceCountsToo() {
        String answer = "员工年假上限为 15 天，需提前 3 个工作日在系统申请。"
                + "出差住宿费按城市分级：一线城市 600 元/晚，其他城市 400 元/晚。";

        QaAnswerCriteria.Judgement j = judgeWithInjectedContext("mh-001", answer,
                "A-LEAVE-01", "A-EXPENSE-01");

        assertThat(j.failures()).as(String.join("; ", j.failures())).isEmpty();
        assertThat(j.passed()).isTrue();
        assertThat(j.toolHits()).as("真模型一次工具都没调").isZero();
        assertThat(j.contextSnippets()).isEqualTo(2);
    }

    @Test
    @DisplayName("回归（缺陷 104）：证据的两条来路都必须被认，只认一条会把整类用例误判成无据可依")
    void bothEvidenceRoutesAreAccepted() {
        String answer = "员工年假上限为 15 天，需提前 3 个工作日在系统申请；"
                + "出差住宿费一线城市 600 元/晚。";

        QaAnswerCriteria.Judgement viaTool = judge("mh-001", answer, kbSearch("A-LEAVE-01", "A-EXPENSE-01"));
        QaAnswerCriteria.Judgement viaContext = judgeWithInjectedContext("mh-001", answer,
                "A-LEAVE-01", "A-EXPENSE-01");

        assertThat(viaTool.contextSnippets()).isZero();
        assertThat(viaTool.toolHits()).isEqualTo(2);
        assertThat(viaTool.passed()).as("模型主动调工具这条路：" + viaTool.failures()).isTrue();

        assertThat(viaContext.toolHits()).isZero();
        assertThat(viaContext.contextSnippets()).isEqualTo(2);
        assertThat(viaContext.passed()).as("预检索注入这条路：" + viaContext.failures()).isTrue();
    }

    // ------------------------------------------------------------------
    // 判据自身的性质
    // ------------------------------------------------------------------

    @Test
    @DisplayName("归一化：空格、全角标点、大小写都不该决定成败")
    void normalizationIgnoresSpacingAndPunctuation() {
        assertThat(QaAnswerCriteria.normalize("Token 有效期 2 小时")).isEqualTo("token有效期2小时");
        assertThat(QaAnswerCriteria.normalize("上限、为 15 天！")).isEqualTo("上限为15天");
        assertThat(QaAnswerCriteria.unmetTerms(testCase("cr-005"),
                "Token 的有效期为 2 小时；刷新后的 Token 有效期为 7 天。"))
                .as("措辞与原文不同，但四组关键词都命中")
                .isEmpty();
    }

    @Test
    @DisplayName("引用覆盖率：无关答案≈0，照抄原文=1，短于一个 n-gram 时判 0 而不是假装有依据")
    void citeOverlapBehaves() {
        String body = DOCS.get("A-LEAVE-01").body();

        assertThat(QaAnswerCriteria.citeOverlap(body, body)).isEqualTo(1.0d);
        assertThat(QaAnswerCriteria.citeOverlap("今天天气不错", body)).isLessThan(QaAnswerCriteria.CITE_OVERLAP);
        assertThat(QaAnswerCriteria.citeOverlap("嗯", body)).isEqualTo(0d);
        assertThat(QaAnswerCriteria.citeOverlap("", "")).isEqualTo(0d);
    }

    @Test
    @DisplayName("评测集不变量：每条应作答用例都必须带内容判据")
    void everyAnsweringCaseHasContentTerms() {
        List<String> missing = CASES.values().stream()
                .filter(k -> !k.expectRefuse())
                .filter(k -> k.contentTerms().isEmpty())
                .map(EvalCase::id)
                .sorted()
                .toList();

        assertThat(missing)
                .as("没有内容判据的应作答用例，在新判据下等于不判内容 —— 加用例时别忘了写 contentTerms")
                .isEmpty();
    }

    @Test
    @DisplayName("判据不依赖 AgentRun 之外的任何状态：同样的输入永远给同样的判定")
    void judgementIsDeterministic() {
        List<StepRecord> steps = kbSearch("A-LEAVE-01", "A-EXPENSE-01");
        String answer = "员工年假上限 15 天，需提前 3 个工作日在系统申请。";

        QaAnswerCriteria.Judgement first = judge("mh-001", answer, steps);
        QaAnswerCriteria.Judgement second = judge("mh-001", answer, steps);

        assertThat(first.passed()).isEqualTo(second.passed());
        assertThat(first.failures()).isEqualTo(second.failures());
        assertThat(first.citeOverlap()).isEqualTo(second.citeOverlap());
    }
}
