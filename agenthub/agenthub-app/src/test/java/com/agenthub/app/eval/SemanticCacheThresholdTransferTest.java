package com.agenthub.app.eval;

import com.agenthub.app.ai.FakeOpenAiServer;
import com.agenthub.app.ai.HashEmbeddingModel;
import com.agenthub.app.ai.HttpEmbeddingModel;
import com.agenthub.app.ai.HttpModelTransport;
import com.agenthub.app.ai.RemoteModelOptions;
import com.agenthub.core.rag.EmbeddingModel;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * <b>"阈值不能继承"这件事的实测</b> —— 把同一批评测样本放进两个不同的向量空间，
 * 看标定出来的阈值下界会不会变。
 *
 * <h2>它要回答的问题</h2>
 * 工程里一直写着"接真 embedding 模型后必须重跑标定，不要沿用这里的阈值"。
 * 这是一句<b>断言</b>：讲得出道理（相似度的数值含义依附于向量空间），
 * 但在此之前的代码里它既不可执行、也没有证据 —— 标定器把 {@code HashEmbedding.embed}
 * 写死了三处，换模型根本跑不了标定；而"阈值真的会变"也从来没被量过。
 *
 * <p>本测试把它变成一次可复现的实验：
 * <ol>
 *   <li>模型 A = 默认离线哈希（256 维、<b>按字 + 相邻二元组</b>）；</li>
 *   <li>模型 B = 另一个向量空间（64 维、<b>只按字</b>），通过<b>真的 HTTP 客户端</b>
 *       调本机起的 OpenAI 兼容端点取得 —— 顺带证明"标定可以被远端模型驱动"，
 *       这正是"换模型后能重跑标定"这句话的可执行形态；</li>
 *   <li>同一批用例、同一套判据，分别算阈值下界与推荐值，把两个结果并排列出来。</li>
 * </ol>
 *
 * <h2>为什么用"去掉二元组"来代表另一个模型</h2>
 * 它改变的正是阈值赖以存在的东西 —— <b>模型的判别力</b>。少了二元组，
 * "订单"与"单单"这类组合不再被区分，组内相似度整体抬高，
 * 原本靠词序分开的两条不同提问会变得更像，阈值下界因此<b>必然移动</b>。
 * 真实换模型（256 维哈希 → 1536 维商用 embedding）移动的方向和幅度不可预知，
 * 这里用一个可复现、离线、零依赖的方式把那个"不可预知"具体化。
 *
 * <h2>为什么断言只钉在"两者明显不同"上</h2>
 * 不断言"B 的阈值一定更高"：那取决于两个具体模型，不是一条普适规律。
 * 能普适断言的是"<b>换个空间，这个数就变了</b>"，以及"<b>拿旧阈值去用新模型是错的</b>"。
 * 后者正是生产上的实际风险，所以下面把它单独做成一条断言。
 */
@DisplayName("阈值迁移性：同一批样本在两个向量空间下的标定结果不同")
class SemanticCacheThresholdTransferTest {

    /** 两个空间下都需要的"安全余量"，与 SemanticCacheCalibrationTest 保持一致。 */
    private static final double SAFETY_MARGIN = 0.03d;

    private static final Path REPORT = Path.of("target", "semantic-cache-threshold-transfer.md");

    /** 模型 B 的维度。取一个与 256 明显不同的值，提醒"维度也是空间的一部分"。 */
    private static final int TOY_DIM = 64;

    private static List<EvalCase> cases;
    private static List<CacheParaphrase> paraphrases;
    private static Map<String, EvalCase> baseById;

    private static FakeOpenAiServer toyServer;

    private static double floorA;
    private static double floorB;
    private static double recommendedA;
    private static double recommendedB;
    private static double configured;
    private static int falsePositivesA;
    private static int falsePositivesB;
    private static int paraphraseHitsA;
    private static int paraphraseHitsB;
    private static int requiredHitsA;
    private static int requiredHitsB;

    /** 两组的负样本组合，留给"同一个阈值在两个空间里判定不同"那条断言用。 */
    private static List<SemanticCacheCalibration.PairProbe> pairsA;
    private static List<SemanticCacheCalibration.PairProbe> pairsB;

    /**
     * 用来演示"同一个阈值在两个空间里不等价"的探测点：取两个下界中较小的那个再抬高一档。
     *
     * <p>它是由下界推出来的，不是拍出来的：设 {@code fA < fB}，则
     * {@code probe = fA + 0.01 < fB}，于是空间 A 在 probe 处没有任何假阳性
     * （它的最高违规余弦就是 fA），而空间 B 至少有一对已经越线。
     * 所以"判定不同"是<b>被下界差值保证的</b>，不是碰运气。
     */
    private static double probeThreshold;
    private static int probeFalsePositivesA;
    private static int probeFalsePositivesB;

    @BeforeAll
    static void measureBothSpaces() throws IOException {
        cases = EvalCase.load();
        paraphrases = CacheParaphrase.load();
        baseById = cases.stream().collect(Collectors.toUnmodifiableMap(EvalCase::id, Function.identity()));
        configured = configuredThresholdFromYaml();

        EmbeddingModel modelA = HashEmbeddingModel.INSTANCE;
        EmbeddingModel modelB = remoteToyModel();
        try {
            Measure a = measure(modelA);
            Measure b = measure(modelB);
            floorA = a.floor;
            floorB = b.floor;
            recommendedA = a.recommended;
            recommendedB = b.recommended;
            falsePositivesA = a.falsePositives;
            falsePositivesB = b.falsePositives;
            paraphraseHitsA = a.paraphraseHits;
            paraphraseHitsB = b.paraphraseHits;
            requiredHitsA = a.requiredHits;
            requiredHitsB = b.requiredHits;
            pairsA = a.pairs;
            pairsB = b.pairs;

            probeThreshold = Math.min(floorA, floorB) + 0.01d;
            probeFalsePositivesA = falsePositivesAt(pairsA, probeThreshold);
            probeFalsePositivesB = falsePositivesAt(pairsB, probeThreshold);
        } finally {
            toyServer.close();
            toyServer = null;
        }

        Files.createDirectories(REPORT.getParent());
        Files.writeString(REPORT, render(), StandardCharsets.UTF_8);

        System.out.println("=== 阈值迁移性实测（报告: " + REPORT.toAbsolutePath() + "）===");
        System.out.printf("模型A %-42s 阈值下界=%.4f 推荐=%.2f%n", modelA.modelId(), floorA, recommendedA);
        System.out.printf("模型B %-42s 阈值下界=%.4f 推荐=%.2f%n", "toy-unigram-64(经真HTTP客户端)", floorB, recommendedB);
        System.out.printf("生效阈值=%.2f —— 安全余量：A=%.4f B=%.4f%n",
                configured, configured - floorA, configured - floorB);
        System.out.printf("探测点 %.4f 处假阳性：A=%d B=%d%n",
                probeThreshold, probeFalsePositivesA, probeFalsePositivesB);
        System.out.printf("在 %.2f 下：假阳性 A=%d B=%d；标点/前缀类命中 A=%d B=%d；同义类命中 A=%d B=%d%n",
                configured, falsePositivesA, falsePositivesB, requiredHitsA, requiredHitsB,
                paraphraseHitsA, paraphraseHitsB);
    }

    @AfterAll
    static void stopServer() {
        if (toyServer != null) {
            toyServer.close();
            toyServer = null;
        }
    }

    // ------------------------------------------------------------------
    // 断言
    // ------------------------------------------------------------------

    @Test
    @DisplayName("换一个向量空间，阈值下界就变了 —— 这正是'不能沿用旧阈值'的实证")
    void thresholdFloorMovesWhenTheVectorSpaceChanges() {
        assertThat(Math.abs(floorA - floorB))
                .as("两个向量空间下的阈值下界只差 %.4f（A=%.4f, B=%.4f）。"
                                + "如果它们几乎相同，说明这个实验没有真正换掉空间 —— "
                                + "那'必须重跑标定'就仍然只是一句没有证据的话。",
                        Math.abs(floorA - floorB), floorA, floorB)
                .isGreaterThan(0.02d);
    }

    @Test
    @DisplayName("两个度量都不是空的：下界都落在(0,1)区间且不贴近端点")
    void bothMeasurementsAreSubstantive() {
        for (double floor : new double[]{floorA, floorB}) {
            assertThat(floor)
                    .as("阈值下界 %.4f 贴到 0 或 1 —— 要么样本被清空了，要么所有对都判成同一件事", floor)
                    .isBetween(0.2d, 0.999d);
        }
    }

    @Test
    @DisplayName("当前部署对当前模型是安全的：生效阈值不低于 A 的推荐值")
    void currentDeploymentIsCalibratedForTheActiveModel() {
        assertThat(configured)
                .as("生效阈值 %.2f 低于当前向量模型（%s）的推荐值 %.2f",
                        configured, HashEmbeddingModel.INSTANCE.modelId(), recommendedA)
                .isGreaterThanOrEqualTo(recommendedA);
    }

    @Test
    @DisplayName("同一个阈值放到另一个空间里就换了含义：探测点上的假阳性数不同")
    void theSameThresholdMeansSomethingDifferentInAnotherSpace() {
        assertThat(probeFalsePositivesA == probeFalsePositivesB)
                .as("在探测阈值 %.4f 处，两个空间给出了同样的假阳性判定（A=%d，B=%d）。"
                                + "这个探测点取的是「两个下界里较小的那个再抬高一档」，"
                                + "所以只要下界真的不同，两者必然判得不一样 —— "
                                + "判成一样就说明下界的差值没有传导到判定上。",
                        probeThreshold, probeFalsePositivesA, probeFalsePositivesB)
                .isFalse();
    }

    @Test
    @DisplayName("把 A 的阈值搬到 B 上：安全余量大幅缩水 —— 这才是实际风险")
    void marginCollapsesWhenTheThresholdIsCarriedOver() {
        double marginA = configured - floorA;
        double marginB = configured - floorB;
        assertThat(marginB)
                .as("生效阈值 %.4f 相对模型 A 的下界有 %.4f 的余量，相对模型 B 只剩 %.4f。"
                                + "余量缩水意味着「看起来还是同一个数」，实际抗分布漂移的能力已经没了 —— "
                                + "而缩水的方向与幅度在任何配置里都看不出来，只能靠重新标定。",
                        configured, marginA, marginB)
                .isLessThan(marginA);
        assertThat(recommendedA)
                .as("两个空间给出的推荐阈值应当不同（A=%.2f，B=%.2f）", recommendedA, recommendedB)
                .isNotEqualTo(recommendedB);
    }

    @Test
    @DisplayName("报告落盘，且列出两个空间的关键数字与各自的 modelId")
    void reportIsWritten() throws IOException {
        assertThat(Files.exists(REPORT)).isTrue();
        String markdown = Files.readString(REPORT, StandardCharsets.UTF_8);
        assertThat(markdown)
                .contains("阈值迁移性")
                .contains(HashEmbeddingModel.INSTANCE.modelId())
                .contains(String.format("%.4f", floorA))
                .contains(String.format("%.4f", floorB));
    }

    // ------------------------------------------------------------------
    // 装置
    // ------------------------------------------------------------------

    /** 一次标定的结果。{@code pairs} 一并留下，供"探测点"断言复用，避免重复嵌入。 */
    private record Measure(double floor, double recommended, int falsePositives,
                           int requiredHits, int paraphraseHits,
                           List<SemanticCacheCalibration.PairProbe> pairs) {
    }

    private static int falsePositivesAt(List<SemanticCacheCalibration.PairProbe> pairs, double threshold) {
        int n = 0;
        for (SemanticCacheCalibration.PairProbe p : pairs) {
            if (p.falsePositiveAt(threshold)) {
                n++;
            }
        }
        return n;
    }

    private static Measure measure(EmbeddingModel model) {
        List<SemanticCacheCalibration.PairProbe> pairs =
                SemanticCacheCalibration.sameTenantPairs(cases, model);
        double floor = SemanticCacheCalibration.maxThresholdPreventableCosine(pairs);
        double recommended = SemanticCacheCalibration.recommendedThreshold(pairs, SAFETY_MARGIN);

        int falsePositives = falsePositivesAt(pairs, configured);
        List<SemanticCacheCalibration.ParaphraseRow> rows =
                SemanticCacheCalibration.paraphraseRows(paraphrases, baseById, configured, model);
        int requiredHits = 0;
        int paraphraseHits = 0;
        for (SemanticCacheCalibration.ParaphraseRow row : rows) {
            if (row.hit()) {
                paraphraseHits++;
                if (CacheParaphrase.REQUIRED_KINDS.contains(row.kind())) {
                    requiredHits++;
                }
            }
        }
        return new Measure(floor, recommended, falsePositives, requiredHits, paraphraseHits, pairs);
    }

    /**
     * 模型 B：经<b>真的 HTTP 客户端</b>从本机端点取向量。
     *
     * <p>外面包了一层记忆化 —— embedding 是纯函数，而标定过程会把同一批文本
     * 重复嵌入 O(N²) 次（每一对都重算两端）。记忆化让"经真 HTTP 走一遍"
     * 与"跑得完"同时成立：每个<b>不同的</b>文本恰好一次真实往返。
     * 这同时也是一个生产上有价值的做法（按 token 计费的端点，重复嵌入就是重复付钱），
     * 只是它的落点在调用方而不是客户端里。
     */
    private static EmbeddingModel remoteToyModel() {
        ObjectMapper mapper = new ObjectMapper();
        toyServer = new FakeOpenAiServer(request -> {
            String input = readInput(mapper, request.body());
            return FakeOpenAiServer.Reply.ok(FakeOpenAiServer.embeddingResponse(
                    FakeOpenAiServer.toyUnigramEmbedding(input, TOY_DIM)));
        });
        RemoteModelOptions options = new RemoteModelOptions(toyServer.baseUrl(), "",
                "toy-chat", "toy-unigram", TOY_DIM, Duration.ofSeconds(5), 1);
        HttpEmbeddingModel delegate = new HttpEmbeddingModel(options, new HttpModelTransport(options));
        return new MemoizedEmbeddingModel(delegate);
    }

    private static String readInput(ObjectMapper mapper, String body) {
        try {
            JsonNode node = mapper.readTree(body).path("input");
            return node.isTextual() ? node.asText() : "";
        } catch (Exception e) {
            throw new IllegalStateException("测试端点收到了不可解析的请求体: " + body, e);
        }
    }

    /** 记忆化的 {@link EmbeddingModel}：测试装置，见 {@link #remoteToyModel()}。 */
    private static final class MemoizedEmbeddingModel implements EmbeddingModel {

        private final EmbeddingModel delegate;
        private final Map<String, float[]> cache = new HashMap<>();

        MemoizedEmbeddingModel(EmbeddingModel delegate) {
            this.delegate = delegate;
        }

        @Override
        public int dimension() {
            return delegate.dimension();
        }

        @Override
        public float[] embed(String text) {
            return cache.computeIfAbsent(text, delegate::embed);
        }

        @Override
        public String modelId() {
            return delegate.modelId();
        }

        @Override
        public String describe() {
            return delegate.describe();
        }
    }

    private static String render() {
        StringBuilder md = new StringBuilder();
        md.append("# 语义缓存阈值迁移性实测\n\n");
        md.append("同一批评测样本，两个不同的向量空间，各自重新标定。\n\n");
        md.append("| 项 | 模型 A | 模型 B |\n| --- | --- | --- |\n");
        md.append("| modelId | `").append(HashEmbeddingModel.INSTANCE.modelId()).append("` ")
                .append("| `http:toy-unigram:").append(TOY_DIM).append("` |\n");
        md.append("| 维度/分词 | 256，按字 + 相邻二元组 | ").append(TOY_DIM).append("，仅按字 |\n");
        md.append("| 阈值下界（同租户异问最高余弦） | **").append(fmt(floorA)).append("** | **")
                .append(fmt(floorB)).append("** |\n");
        md.append("| 推荐阈值（下界 + ").append(fmt(SAFETY_MARGIN)).append("） | ")
                .append(fmt(recommendedA)).append(" | ").append(fmt(recommendedB)).append(" |\n");
        md.append("| 在生效阈值 ").append(fmt(configured)).append(" 下的假阳性 | ")
                .append(falsePositivesA).append(" | ").append(falsePositivesB).append(" |\n");
        md.append("| 生效阈值相对下界的**安全余量** | ").append(fmt(configured - floorA))
                .append(" | ").append(fmt(configured - floorB)).append(" |\n");
        md.append("| 探测点 ").append(fmt(probeThreshold)).append(" 处的假阳性 | ")
                .append(probeFalsePositivesA).append(" | ").append(probeFalsePositivesB).append(" |\n");
        md.append("| 标点/前缀类改写命中 | ").append(requiredHitsA).append(" | ")
                .append(requiredHitsB).append(" |\n");
        md.append("| 改写样本总命中 | ").append(paraphraseHitsA).append("/").append(paraphrases.size())
                .append(" | ").append(paraphraseHitsB).append("/").append(paraphrases.size()).append(" |\n\n");
        md.append("## 结论\n\n");
        md.append("1. 换一个向量空间，**阈值下界从 ").append(fmt(floorA)).append(" 变到 ")
                .append(fmt(floorB)).append("**（差 ").append(fmt(Math.abs(floorA - floorB)))
                .append("）。这不是一个可以继承的参数。\n");
        md.append("2. 生效阈值 ").append(fmt(configured)).append(" 对模型 A 的余量是 ")
                .append(fmt(configured - floorA)).append("，对模型 B 只剩 ")
                .append(fmt(configured - floorB)).append("；推荐阈值也从 ")
                .append(fmt(recommendedA)).append(" 移到 ").append(fmt(recommendedB))
                .append("。**阈值看起来还是那个数，抗分布漂移的能力已经不是了。**\n");
        md.append("3. 探测点 ").append(fmt(probeThreshold))
                .append("（两个下界里较小的那个 + 0.01）上的假阳性数为 A=").append(probeFalsePositivesA)
                .append("、B=").append(probeFalsePositivesB)
                .append(" —— 同一个阈值，两个空间给出不同判定。该探测点由下界差值推出，"
                        + "不是挑出来的：只要下界真的不同，这里的判定必然不同。\n");
        md.append("4. 模型 B 的向量是经 `HttpEmbeddingModel` + 真 HTTP "
                + "从本机 OpenAI 兼容端点取得的 —— 标定过程本身可以被远端模型驱动。\n");
        md.append("5. 因此换成真实 embedding 模型时，正确动作是：改开关 → 用新模型重跑 "
                + "`SemanticCacheCalibration` → 按新的推荐值改 "
                + "`agenthub.cache.similarity-threshold`。缓存键里带了 modelId 命名空间，"
                + "所以旧模型的存量条目不会与新模型混用（那一步已经是自动的）。\n");
        return md.toString();
    }

    private static String fmt(double value) {
        return String.format("%.4f", value);
    }

    /** 与 {@code SemanticCacheCalibrationTest} 同一读法：走 Spring 的 YAML 解析，环境变量优先。 */
    private static double configuredThresholdFromYaml() throws IOException {
        MutablePropertySources sources = new MutablePropertySources();
        new YamlPropertySourceLoader()
                .load("application", new ClassPathResource("application.yml"))
                .forEach(sources::addLast);
        StandardEnvironment environment = new StandardEnvironment();
        sources.forEach(ps -> environment.getPropertySources().addLast(ps));
        Double value = environment.getProperty("agenthub.cache.similarity-threshold", Double.class);
        if (value == null) {
            throw new IllegalStateException("application.yml 里缺少 agenthub.cache.similarity-threshold");
        }
        return value;
    }
}
