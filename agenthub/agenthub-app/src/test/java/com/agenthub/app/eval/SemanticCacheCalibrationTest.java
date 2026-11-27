package com.agenthub.app.eval;

import com.agenthub.app.ai.HashEmbeddingModel;
import com.agenthub.app.cache.CacheProperties;
import com.agenthub.app.cache.ChatAnswerCache;
import com.agenthub.app.cache.InMemorySemanticCache;
import com.agenthub.app.cache.SemanticCache;
import com.agenthub.app.chat.ChatFacade;
import com.agenthub.app.chat.ChatService;
import com.agenthub.app.tenant.TenantContext;
import com.agenthub.core.rag.EmbeddingModel;
import com.agenthub.core.react.AgentRequest;
import com.agenthub.core.react.ProgressListener;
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
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 语义缓存的标定与门禁 —— 用真实装配、真实管线，把阈值定下来并守住它。
 *
 * <h2>为什么这个测试必须跑真管线</h2>
 * 与 {@link QaEvalGateTest} 同一条理由：另写一套"评测专用逻辑"测的是复制品。
 * 这里的缓存结论（命中率、误命中）必须来自与 HTTP 入口同一个 {@link ChatFacade}、
 * 同一个 {@link ChatService}、同一份检索装配。所以装配方式与
 * {@link QaEvalRunner#chatService()} 完全一致，只是把 ChatService 包进了带缓存的门面。
 *
 * <h2>三个数字，各自回答一个不同的问题</h2>
 * <ol>
 *   <li><b>假阳性 = 0</b>：在生效阈值下，同租户的任意两条不同提问都不会互相命中。
 *       这是安全属性，卡死零容忍。</li>
 *   <li><b>标点/前缀类命中率 = 100%</b>：形式差异必须被归一化吃掉，
 *       否则说明归一化写漏了或者阈值定高了。</li>
 *   <li><b>跨租户同问不命中</b>：{@code iso-001}/{@code iso-002} 相似度 1.0，
 *       只能靠 scope 拦。这条用真实缓存对象端到端验证 —— 它防的是"把租户维度从缓存键里删掉"
 *       这种改动：那位改动者会看到所有单测全绿，因为单测里的 scope 是他自己传的。</li>
 * </ol>
 *
 * <h2>还要守住"度量本身不是空的"</h2>
 * 一个恒为 0 的假阳性统计，和一个"真的没有假阳性"的统计，在报告上长得一模一样。
 * 所以这里额外断言三件事：跨租户那组的最高余弦必须接近 1（否则说明它被自己的过滤器清空了）、
 * 同租户那组必须存在被硬否决拦下的组合（否则硬否决是摆设）、
 * 扫描区间必须跨过"有假阳性 → 无假阳性"这条线。
 */
@DisplayName("语义缓存：阈值标定 / 假阳性门禁 / 跨租户隔离")
class SemanticCacheCalibrationTest {

    /** 安全余量。见 {@code SemanticCacheCalibration.recommendedThreshold} 的说明：负样本只有几百对。 */
    private static final double SAFETY_MARGIN = 0.03d;

    /**
     * 本测试标定的是<b>默认（离线）向量模型</b>。
     *
     * <p>刻意写死成"默认实现"而不是"从 Spring 里取当前生效的那个"：
     * 这个测试的价值在于它是一条<b>稳定</b>的门禁 —— 阈值 0.85 是拿这个模型标出来的，
     * 门禁就必须盯住同一个模型。如果它改成动态取模型，那么某天把开关切到远端之后，
     * 这条断言会拿新模型的余弦去比 0.85（一个属于旧模型的数），
     * 变成一条<b>必然误报</b>或<b>碰巧通过</b>的断言 —— 两种都没有信息量。
     *
     * <p>"换了模型之后阈值必须重新标定"这件事由另一条测试负责：
     * {@code SemanticCacheThresholdTransferTest}。
     */
    private static final EmbeddingModel MODEL = HashEmbeddingModel.INSTANCE;

    private static final Path REPORT = Path.of("target", "semantic-cache-report.md");

    private static List<EvalCase> cases;
    private static List<CacheParaphrase> paraphrases;
    private static Map<String, EvalCase> baseById;
    private static List<SemanticCacheCalibration.PairProbe> sameTenantPairs;
    private static List<SemanticCacheCalibration.PairProbe> crossTenantPairs;
    private static List<SemanticCacheCalibration.SweepRow> sweep;
    private static List<SemanticCacheCalibration.ParaphraseRow> paraphraseRows;
    private static double recommended;
    private static double configured;

    /** 真实管线跑出来的三段命中情况。 */
    private static SemanticCacheCalibration.WorkloadHitRate workload;
    private static ChatFacade facade;
    private static ChatAnswerCache answerCache;

    @BeforeAll
    static void calibrate() throws IOException {
        cases = EvalCase.load();
        paraphrases = CacheParaphrase.load();
        baseById = cases.stream().collect(Collectors.toUnmodifiableMap(EvalCase::id, Function.identity()));

        sameTenantPairs = SemanticCacheCalibration.sameTenantPairs(cases, MODEL);
        crossTenantPairs = SemanticCacheCalibration.crossTenantSameTextPairs(cases, MODEL);
        recommended = SemanticCacheCalibration.recommendedThreshold(sameTenantPairs, SAFETY_MARGIN);
        configured = configuredThresholdFromYaml();
        sweep = SemanticCacheCalibration.sweep(sameTenantPairs, paraphrases, baseById, MODEL);
        paraphraseRows = SemanticCacheCalibration.paraphraseRows(paraphrases, baseById, configured, MODEL);

        // ---- 用真实管线跑一个混合工作负载 ----
        CacheProperties properties = new CacheProperties(true, configured, 128, Duration.ofHours(24), "v1");
        SemanticCache cache = new InMemorySemanticCache(properties);
        answerCache = new ChatAnswerCache(cache, properties);
        facade = new ChatFacade(QaEvalRunner.chatService(), answerCache);

        for (EvalCase c : cases) {
            if (ask(c.tenantId(), c.question()).cacheHit()) {
                // 首轮不该命中。若命中说明同租户里存在归一化后相同的两条用例，
                // 那是评测集的问题（同一个问题两个答案），必须暴露出来。
                throw new IllegalStateException("首轮就命中了缓存，评测集里存在同租户重复提问: " + c.id());
            }
        }
        int repeatHits = 0;
        for (EvalCase c : cases) {
            if (ask(c.tenantId(), c.question()).cacheHit()) {
                repeatHits++;
            }
        }
        int paraphraseHits = 0;
        for (CacheParaphrase p : paraphrases) {
            if (ask(p.tenantId(), p.question()).cacheHit()) {
                paraphraseHits++;
            }
        }
        workload = new SemanticCacheCalibration.WorkloadHitRate(
                cases.size(), cases.size(), repeatHits, paraphrases.size(), paraphraseHits);

        String markdown = SemanticCacheCalibration.renderMarkdown(
                LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")),
                configured, cases, sameTenantPairs, crossTenantPairs, sweep, paraphraseRows,
                recommended, workload, MODEL);
        Files.createDirectories(REPORT.getParent());
        Files.writeString(REPORT, markdown, StandardCharsets.UTF_8);

        System.out.println("=== 语义缓存标定摘要（报告: " + REPORT.toAbsolutePath() + "）===");
        System.out.printf("生效阈值=%.2f  推荐阈值=%.2f（阈值下界 %.4f + 余量 %.2f）%n",
                configured, recommended,
                SemanticCacheCalibration.maxThresholdPreventableCosine(sameTenantPairs), SAFETY_MARGIN);
        System.out.printf("负样本：同租户异问 %d 组（其中 %d 组被硬否决拦下），跨租户同问 %d 组（最高余弦 %.4f）%n",
                sameTenantPairs.size(),
                SemanticCacheCalibration.guardRejectedCount(sameTenantPairs),
                crossTenantPairs.size(),
                SemanticCacheCalibration.maxCosine(crossTenantPairs));
        SemanticCacheCalibration.PairProbe tightest =
                SemanticCacheCalibration.tightestThresholdPreventable(sameTenantPairs);
        if (tightest != null) {
            System.out.printf("  最紧的一对：%s ↔ %s 余弦=%.4f%n",
                    tightest.leftId(), tightest.rightId(), tightest.cosine());
        }
        System.out.println("  改写样本逐条：");
        for (SemanticCacheCalibration.ParaphraseRow row : paraphraseRows) {
            System.out.printf("    %s [%-7s] 余弦=%.4f 硬否决=%s %s | %s%n",
                    row.id(), row.kind(), row.cosine(), row.guardPass() ? "通过" : "拦下",
                    row.hit() ? "命中" : "未命中", row.question());
        }
        System.out.printf("命中率：首轮 0/%d，原样重复 %d/%d，改写 %d/%d，合计 %.1f%%%n",
                workload.firstRoundLookups(), workload.repeatHits(), workload.repeatLookups(),
                workload.paraphraseHits(), workload.paraphraseLookups(), workload.overall() * 100);
        System.out.println("缓存计数：" + answerCache.stats());
    }

    // ------------------------------------------------------------------

    @Test
    @DisplayName("生效阈值不低于实测安全下界 —— 改小它就是引入假阳性")
    void thresholdIsNotBelowMeasuredFloor() {
        assertThat(configured)
                .as("application.yml 里的 agenthub.cache.similarity-threshold=%.2f 低于实测安全下界 %.2f"
                                + "（同租户异问最高余弦 %.4f + 余量 %.2f）。"
                                + "调小阈值会让语义缓存返回错误答案，且不会报错 —— 必须先重跑标定。",
                        configured, recommended,
                        SemanticCacheCalibration.maxThresholdPreventableCosine(sameTenantPairs), SAFETY_MARGIN)
                .isGreaterThanOrEqualTo(recommended);
    }

    @Test
    @DisplayName("假阳性为零：同租户任意两条不同提问都不互相命中")
    void noFalsePositivesAmongDistinctQuestions() {
        List<String> offenders = new ArrayList<>();
        for (SemanticCacheCalibration.PairProbe p : sameTenantPairs) {
            if (p.falsePositiveAt(configured)) {
                offenders.add(p.leftId() + " ↔ " + p.rightId()
                        + "（作用域 " + p.scopeLabel() + "，余弦 " + String.format("%.4f", p.cosine()) + "）");
            }
        }
        assertThat(offenders)
                .as("在阈值 %.2f 下出现假阳性：这些组合会把一方的答案发给另一方", configured)
                .isEmpty();
        assertThat(sameTenantPairs).as("负样本组合数过少，这个门禁没有统计意义")
                .hasSizeGreaterThanOrEqualTo(50);
    }

    @Test
    @DisplayName("跨租户同问必须靠 scope 拦下，不能靠阈值")
    void crossTenantIdenticalQuestionsAreIsolatedByScope() {
        assertThat(crossTenantPairs)
                .as("评测集里应当存在「同问不同租户」的用例（iso-001/iso-002），它是隔离能力的前提")
                .isNotEmpty();
        assertThat(SemanticCacheCalibration.maxCosine(crossTenantPairs))
                .as("这一组的最高余弦必须接近 1 —— 如果它是 0，说明这组样本被"
                        + "「排除逐字相同」的过滤条件清空了，这一行等于什么都没测")
                .isGreaterThan(0.99d);

        // 端到端再验一次：用真实缓存对象，A 租户的问题不能让 B 租户命中。
        CacheProperties properties = new CacheProperties(true, configured, 128, Duration.ofHours(24), "v1");
        InMemorySemanticCache cache = new InMemorySemanticCache(properties);
        ChatAnswerCache isolated = new ChatAnswerCache(cache, properties);

        EvalCase a = cases.stream().filter(c -> "iso-001".equals(c.id())).findFirst().orElseThrow();
        EvalCase b = cases.stream().filter(c -> "iso-002".equals(c.id())).findFirst().orElseThrow();
        ChatFacade isolatedFacade = new ChatFacade(QaEvalRunner.chatService(), isolated);

        ChatFacade.Outcome first = run(isolatedFacade, a.tenantId(), a.question());
        assertThat(first.cacheHit()).as("首问不该命中").isFalse();
        assertThat(first.run().answer()).contains("600");

        ChatFacade.Outcome second = run(isolatedFacade, b.tenantId(), b.question());
        assertThat(second.cacheHit())
                .as("B 租户问了与 A 租户逐字相同的问题却命中了缓存 —— 这是跨租户数据泄漏")
                .isFalse();
        assertThat(second.run().answer())
                .as("B 租户的答案必须是自己的")
                .contains("350")
                .doesNotContain("600");
    }

    @Test
    @DisplayName("形式差异类改写必须全部命中；同义改写类只作观测")
    void formLevelParaphrasesAllHit() {
        List<String> misses = new ArrayList<>();
        for (SemanticCacheCalibration.ParaphraseRow row : paraphraseRows) {
            if (!row.hit() && CacheParaphrase.REQUIRED_KINDS.contains(row.kind())) {
                misses.add(row.id() + "【" + row.kind() + "】" + row.question()
                        + "（原始: " + row.baseQuestion() + "，余弦 " + String.format("%.4f", row.cosine()) + "）");
            }
        }
        assertThat(misses)
                .as("阈值 %.2f 下这些「只改了标点或加了语气词」的问法没命中 —— "
                                + "说明归一化漏了东西或者阈值定高了。同类统计: %s",
                        configured, describe(SemanticCacheCalibration.byKind(paraphraseRows)))
                .isEmpty();
        assertThat(SemanticCacheCalibration.byKind(paraphraseRows).keySet())
                .as("三类改写样本都应当存在，否则报告里的分级统计是空的")
                .containsExactlyInAnyOrder("punct", "prefix", "synonym");
    }

    @Test
    @DisplayName("原样重复问法必须 100% 命中 —— 否则缓存等于没接上")
    void repeatedQuestionsAlwaysHit() {
        assertThat(workload.repeatHits())
                .as("同一租户、同一问法问第二遍没有命中，缓存链路没接上")
                .isEqualTo(workload.repeatLookups());
    }

    @Test
    @DisplayName("缓存命中不消耗模型：步数为空、轮数为零、原答案逐字返回")
    void cacheHitSkipsTheModelEntirely() {
        CacheProperties properties = new CacheProperties(true, configured, 128, Duration.ofHours(24), "v1");
        InMemorySemanticCache cache = new InMemorySemanticCache(properties);
        ChatAnswerCache cached = new ChatAnswerCache(cache, properties);
        ChatFacade local = new ChatFacade(QaEvalRunner.chatService(), cached);

        EvalCase c = cases.get(0);
        ChatFacade.Outcome miss = run(local, c.tenantId(), c.question());
        ChatFacade.Outcome hit = run(local, c.tenantId(), c.question());

        assertThat(miss.cacheHit()).isFalse();
        assertThat(hit.cacheHit()).isTrue();
        assertThat(hit.run().answer()).as("缓存必须逐字返回原答案").isEqualTo(miss.run().answer());
        assertThat(hit.run().steps()).as("命中缓存时不该有任何工具调用").isEmpty();
        assertThat(hit.run().rounds()).as("命中缓存时没有模型推理轮次").isZero();
        assertThat(hit.similarity()).isGreaterThanOrEqualTo(configured);
    }

    @Test
    @DisplayName("度量本身不能是空的：硬否决真的拦下了东西、扫描真的跨过了临界点")
    void metricsAreNotEmpty() {
        assertThat(SemanticCacheCalibration.maxThresholdPreventableCosine(sameTenantPairs))
                .as("同租户异问的最高余弦为 0 意味着这组负样本全是「逐字相同」而被排除掉了 —— "
                        + "那样假阳性统计恒为 0，看着安全，其实没测")
                .isGreaterThan(0.5d);
        assertThat(SemanticCacheCalibration.guardRejectedCount(sameTenantPairs))
                .as("没有任何一组被硬否决拦下，说明硬否决在这批样本上是摆设，"
                        + "它的必要性也就没有被验证")
                .isPositive();

        assertThat(sweep).as("扫描表不能为空").isNotEmpty();
        assertThat(sweep.stream().anyMatch(r -> r.falsePositives() > 0))
                .as("扫描区间下界太低，没有覆盖到会出假阳性的区域")
                .isTrue();
        assertThat(sweep.stream().anyMatch(r -> r.falsePositives() == 0))
                .as("扫描区间上界太低，没有出现无假阳性的档位")
                .isTrue();
    }

    @Test
    @DisplayName("标定报告落盘，且包含可自检的逐条明细")
    void reportIsWritten() throws IOException {
        assertThat(Files.exists(REPORT)).as("标定报告没有落盘: %s", REPORT.toAbsolutePath()).isTrue();
        String markdown = Files.readString(REPORT, StandardCharsets.UTF_8);
        assertThat(markdown).contains("语义缓存标定报告");
        for (CacheParaphrase p : paraphrases) {
            assertThat(markdown)
                    .as("报告里缺少改写样本 %s 的明细 —— 那样「命中 N/M」这个数字没法核对", p.id())
                    .contains(p.id());
        }
    }

    // ------------------------------------------------------------------

    private static ChatFacade.Outcome ask(String tenantId, String question) {
        return run(facade, tenantId, question);
    }

    private static ChatFacade.Outcome run(ChatFacade target, String tenantId, String question) {
        AgentRequest request = new AgentRequest(
                "cache-" + tenantId + "-" + Integer.toHexString(question.hashCode()),
                tenantId, "cache-user", question);
        try {
            TenantContext.set(tenantId);
            return target.run(request, ProgressListener.NOOP);
        } finally {
            TenantContext.clear();
        }
    }

    private static String describe(Map<String, int[]> byKind) {
        Map<String, int[]> ordered = new LinkedHashMap<>(byKind);
        StringBuilder sb = new StringBuilder();
        ordered.forEach((kind, cell) -> sb.append(kind).append('=')
                .append(cell[0]).append('/').append(cell[1]).append(' '));
        return sb.toString().trim();
    }

    /**
     * 从生产配置里读生效阈值。
     *
     * <p>用 Spring 自己的 {@link YamlPropertySourceLoader} 解析 {@code application.yml}，
     * 而不是正则抠文本：这样 {@code ${AGENTHUB_CACHE_THRESHOLD:0.85}} 这种占位符
     * 也会按 Spring 的规则解析（环境变量优先、缺省值兜底），
     * 读到的数就是应用真正会用的那个。
     */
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
