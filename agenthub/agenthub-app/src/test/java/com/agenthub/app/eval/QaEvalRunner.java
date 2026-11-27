package com.agenthub.app.eval;

import com.agenthub.app.chat.ChatService;
import com.agenthub.app.config.AgentCoreConfiguration;
import com.agenthub.app.config.MemoryConfiguration;
import com.agenthub.app.config.ModelConfiguration;
import com.agenthub.app.tenant.TenantContext;
import com.agenthub.core.react.AgentModelClient;
import com.agenthub.core.react.AgentRequest;
import com.agenthub.core.react.AgentRun;
import com.agenthub.core.react.ProgressListener;
import com.agenthub.core.react.ReActOrchestrator;
import com.agenthub.core.react.StepRecord;
import com.agenthub.core.tool.ToolInvoker;
import com.agenthub.core.tool.ToolRegistry;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.io.ClassPathResource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 评测跑分器 —— 用<b>真实装配、真实管线</b>跑评测集。
 *
 * <h2>为什么必须跑真管线</h2>
 * 另写一套"评测专用逻辑"是评测基础设施里最容易犯的错：它测的是那份复制品，
 * 不是线上跑的东西。改完检索参数、忘了同步复制品，跑分照样全绿 ——
 * 于是评测集从"防回退"变成了"防不住回退，还给人安全感"。
 * 所以这里不复制任何逻辑：直接从 {@link AgentCoreConfiguration} 取出
 * 与 HTTP 入口同一份 Bean（同一个 ToolRegistry、同一个 HybridRetriever、同一个模型客户端），
 * 调用的也是 HTTP 入口调用的那个 {@link ChatService#run}。
 *
 * <h2>为什么手工建 Spring 上下文而不是 @SpringBootTest</h2>
 * 评测只关心核心装配，不需要 Web 容器，也不需要 MCP 客户端 ——
 * 后者会拉起一个子进程，让一个本该 2 秒跑完的评测变成"依赖进程管理的集成测试"。
 * 用 {@link AnnotationConfigApplicationContext} 只注册配置类，得到的是同一套 Bean，
 * 但没有这两样负担。{@code application.yml} 会显式灌进 Environment（见 {@code newContext}），
 * 因此评测跑的是<b>生产真正在用的那一份参数</b>，而不是一份只有 {@code @Value}
 * 默认值凑合出来的近似配置。
 *
 * <h2>延迟的口径</h2>
 * 这里测的是<b>进程内</b>延迟，不含 HTTP/SSE 传输与序列化：
 * <ul>
 *   <li><b>首字延迟</b> = 从发起 run 到监听器收到第一个进度事件。
 *       这对应前端第一次看到反馈（"思考中"），是用户感知的起点；</li>
 *   <li><b>首个观察</b> = 第一次拿到工具结果，即第一次有实质内容；</li>
 *   <li><b>完整答案</b> = run 返回。</li>
 * </ul>
 * 三个都报，是因为它们回答的是不同的问题，只报一个数字容易显得比实际好。
 */
public final class QaEvalRunner {

    private static final Pattern TITLE = Pattern.compile("【([^】]+)】");

    /**
     * 本轮 run 的预检索证据，由 {@link #recordingContextProvider} 填。
     *
     * <p>用 ThreadLocal 而不是实例字段：并发探针会把同一批用例丢进虚拟线程池，
     * 共享字段会让各档位互相覆盖；虚拟线程各持有自己的 ThreadLocal 副本，天然隔离。
     * 每次 {@code runOne} 前显式 {@code remove()}：上一轮的证据若残留下来，
     * "这一轮压根没检索"会被读成"有证据"，判据就整体失效了。
     */
    private static final ThreadLocal<QaAnswerCriteria.Evidence> CONTEXT_EVIDENCE =
            ThreadLocal.withInitial(() -> QaAnswerCriteria.Evidence.EMPTY);

    private QaEvalRunner() {
    }

    // ------------------------------------------------------------------
    // 装配
    // ------------------------------------------------------------------

    /** 用生产配置类建出真实的对话入口（默认实现：离线替身）。 */
    public static ChatService chatService() {
        return chatService(newContext(List.of()));
    }

    /**
     * 真模型评测用的上下文：在核心装配之外<b>额外注册</b> {@link ModelConfiguration}。
     *
     * <h2>为什么必须单独开一个入口，而不是让 newContext() 永远注册它</h2>
     * {@code ModelConfiguration} 里的三个 Bean 都带
     * {@code @ConditionalOnProperty(name="agenthub.model.remote.enabled", havingValue="true")}，
     * 而 {@code AgentCoreConfiguration} 里的默认实现是它的<b>反向条件</b>。
     * 开关默认 false 时，多注册这个类不会产生任何 Bean —— 但会让"默认路径下
     * EmbeddingModel 从哪来"这件事多出一个需要读两个文件才能确定的环节。
     *
     * <p>更要紧的是：本工程的门禁承诺是"一个没装中间件、没有 Key 的环境 checkout
     * 下来仍能跑绿"。把远端配置无条件注册进去，等于让每个跑评测的人都得先理解
     * 一遍条件装配，收益却是零。所以只有 {@code RealModelEvalTest} 走这个入口。
     */
    public static AnnotationConfigApplicationContext remoteModelContext() {
        return newContext(List.of(ModelConfiguration.class));
    }

    /** 从给定上下文里取出与 HTTP 入口同一份 Bean，组成对话入口。 */
    public static ChatService chatService(AnnotationConfigApplicationContext context) {
        return new ChatService(
                context.getBean(ToolRegistry.class),
                context.getBean(ToolInvoker.class),
                recordingContextProvider(context.getBean(ReActOrchestrator.ContextProvider.class)),
                context.getBean(ReActOrchestrator.ToolFilter.class),
                context.getBean(AgentModelClient.class),
                context.getBean(com.agenthub.app.memory.SessionMemoryManager.class));
    }

    /**
     * 采样本轮 run"预检索注入了什么"的证据。
     *
     * <h2>为什么必须采集这条路（缺陷 104）</h2>
     * 生产管线的证据有两条来路：{@code contextProvider} 在 run 开始时先检索一次、
     * 把 snippets 拼进上下文（真 LLM 走这条，看到依据就不再调工具），
     * 以及模型自己调 {@code kb.search}（离线替身走这条）。
     * 第一版判据只统计后者，于是真模型 14 条应作答用例被整类误判成"没有检索证据"——
     * 而答案内容全对。这是缺陷 103 的同一个病根：判据锚在了一种实现形态上。
     *
     * <p>用<b>装饰器而不是另调一次检索</b>：另调一次会多花一次向量请求，
     * 而且要自己复刻 contextProvider 的取片段逻辑 —— 一旦生产那份改了，
     * 判据看到的证据就和管线真正喂给模型的不是同一份，成了"另一套逻辑"。
     * 装饰器拿到的就是管线自己那一次的结果，口径天然一致。
     */
    private static ReActOrchestrator.ContextProvider recordingContextProvider(
            ReActOrchestrator.ContextProvider delegate) {
        return request -> {
            ReActOrchestrator.ContextProvider.ContextBundle bundle = delegate.provide(request);
            CONTEXT_EVIDENCE.set(QaAnswerCriteria.evidenceOfContext(
                    bundle == null ? List.of() : bundle.retrievedSnippets()));
            return bundle;
        };
    }

    /**
     * 当前生效的证据阈值。报告里要写出来，否则数字脱离了参数没有意义。
     *
     * <p>⚠️ 它<b>另建一个上下文</b>，因此只适用于"模型开关为默认（离线替身）"的场景。
     * 若此刻 {@code agenthub.model.remote.enabled=true}，这个上下文里没有
     * {@code EmbeddingModel}（默认实现被反向条件挡住、远端实现又没注册 ModelConfiguration），
     * 会在 {@code refresh()} 时抛 {@code NoSuchBeanDefinitionException}。
     * 真模型评测请改为从自己那个上下文里读（见 {@code RealModelEvalTest}）。
     */
    public static double currentMinEvidence() {
        return newContext(List.of()).getEnvironment()
                .getProperty("agenthub.rag.min-evidence", Double.class, 1.4d);
    }

    /**
     * 评测用的 Spring 上下文。
     *
     * <p>必须连 {@link MemoryConfiguration} 一起注册：{@code contextProvider}
     * 现在依赖 {@code SessionMemoryManager}，只注册核心装配会在 {@code refresh()}
     * 时因为缺 Bean 直接失败 —— 而这恰好是个有用的信号：它逼着"评测装配"
     * 跟着"生产装配"一起演进，不会出现"评测跑的是旧的一组依赖"。
     *
     * <h2>为什么必须把 application.yml 也灌进 Environment</h2>
     * 这个上下文是手工建的，默认<b>没有</b>配置源。{@code @Value} 有默认值兜底
     * （{@code ${x:1.4}}），所以看起来一切正常；但 {@code @ConfigurationProperties}
     * 的记录类<b>没有</b>默认值 —— 拿不到就是 {@code null} / {@code 0}，
     * 然后在紧凑构造器里因"参数为 null"直接炸掉。
     *
     * <p>比起"给每个参数再补一份默认值"，加载 yml 是更稳的做法：
     * 评测读到的就是<b>生产真正在用的那一份值</b>。否则一旦有人把 yml 里的阈值改小、
     * 忘了改测试里的副本，评测就会在"另一套参数"上判绿 —— 这正是评测基础设施
     * 最该避免的那种失真（与 {@code SemanticCacheCalibrationTest} 从 yml 读阈值的理由相同）。
     *
     * <p>{@code AGENTHUB_REDIS_ENABLED} 在这里没有设置，所以两个组件都走进程内实现：
     * 评测不依赖任何中间件，这也是本工程的一贯约束。
     */
    private static AnnotationConfigApplicationContext newContext(List<Class<?>> extraConfig) {
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        // 手工上下文默认只有 Spring 的 DefaultConversionService（字符串 ↔ 数字/布尔）。
        // Spring Boot 启动时会额外装上 ApplicationConversionService，Duration("20s")、
        // DataSize("10MB") 这类值才解析得了。少了它，ModelConfiguration 里
        // @Value("${agenthub.model.remote.timeout:20s}") Duration 会在装配期直接抛
        // "no matching editors or conversion strategy found" —— 而这个错误看起来
        // 跟"少装了一个转换器"毫无关系（与"少注册一个配置类"是同一类坑，
        // 见本类类注释里"为什么必须把 application.yml 也灌进 Environment"）。
        // 装上它，这个手工上下文才真的等价于 Boot 那份配置环境。
        context.getBeanFactory().setConversionService(ApplicationConversionService.getSharedInstance());
        try {
            new YamlPropertySourceLoader()
                    .load("application", new ClassPathResource("application.yml"))
                    .forEach(context.getEnvironment().getPropertySources()::addLast);
        } catch (Exception e) {
            throw new IllegalStateException(
                    "加载 application.yml 失败 —— 评测必须跑在真实配置上，不能用一份没有配置的环境凑合", e);
        }
        context.register(AgentCoreConfiguration.class, MemoryConfiguration.class);
        extraConfig.forEach(context::register);
        context.refresh();
        return context;
    }

    // ------------------------------------------------------------------
    // 单条用例
    // ------------------------------------------------------------------

    /**
     * 一条用例的执行结果。
     *
     * <p>除了"过没过"，还<b>原样带上判据用到的原始信号</b>
     * （{@code contextSnippets} / {@code toolHits} / {@code citeOverlap} / 两个形状指标）。
     * 理由是缺陷 103 与 104 的教训：只报一个通过率，看不出"不过"到底是
     * 内容错了、没拿到证据、证据从哪条路来的、还是只是措辞不像替身 —— 报告必须能自己回答这个问题。
     *
     * @param failures      未通过的断言说明，空表示通过
     * @param titles        答案里出现的文档标题，用来肉眼核对"到底检到了哪几篇"
     * @param contextSnippets 预检索注入的片段数（真 LLM 路径的证据来路）
     * @param toolHits      模型主动调 kb.search 的命中数（离线替身路径的证据来路）
     * @param citeOverlap   答案与全部证据原文的引用覆盖率（归一化 4-gram）
     * @param templateShape 是否套用了替身的作答模板首句（形状指标，不判成败）
     * @param refusalShape  是否出现了替身的拒答话术（形状指标，不判成败）
     */
    public record CaseResult(EvalCase evalCase,
                             boolean passed,
                             List<String> failures,
                             String answer,
                             List<String> titles,
                             int contextSnippets,
                             int toolHits,
                             double citeOverlap,
                             boolean templateShape,
                             boolean refusalShape,
                             long firstEventMillis,
                             long firstStepMillis,
                             long totalMillis,
                             String error) {

        public String id() {
            return evalCase.id();
        }

        public String category() {
            return evalCase.category();
        }

        /** 证据片段总数。0 表示这次 run 没拿到任何可引用的东西。 */
        public int evidenceTotal() {
            return contextSnippets + toolHits;
        }
    }

    /** 跑一条用例。任何异常都收进结果，不让单条用例炸掉整轮评测。 */
    public static CaseResult runOne(ChatService chat, EvalCase testCase) {
        AgentRequest request = new AgentRequest(
                "eval-" + testCase.id(), testCase.tenantId(), "eval-user", testCase.question());
        TrackingListener listener = new TrackingListener();
        AgentRun run;
        QaAnswerCriteria.Evidence contextEvidence;
        long startedAt = System.nanoTime();
        try {
            CONTEXT_EVIDENCE.remove();
            TenantContext.set(testCase.tenantId());
            run = chat.run(request, listener);
            contextEvidence = CONTEXT_EVIDENCE.get();
        } catch (Exception e) {
            return new CaseResult(testCase, false, List.of("运行异常: " + e), null, List.of(),
                    0, 0, 0d, false, false,
                    millis(listener.firstEventNanos), millis(listener.firstStepNanos),
                    (System.nanoTime() - startedAt) / 1_000_000L, e.toString());
        } finally {
            TenantContext.clear();
            CONTEXT_EVIDENCE.remove();
        }

        long total = (System.nanoTime() - startedAt) / 1_000_000L;
        String answer = run.answer() == null ? "" : run.answer();
        QaAnswerCriteria.Judgement judgement = check(testCase, answer, run, contextEvidence);
        return new CaseResult(testCase, judgement.passed(), judgement.failures(), answer, titlesOf(answer),
                judgement.contextSnippets(), judgement.toolHits(), judgement.citeOverlap(),
                judgement.templateShape(), judgement.refusalShape(),
                millis(listener.firstEventNanos), millis(listener.firstStepNanos), total, null);
    }

    /**
     * 判定。具体判据在 {@link QaAnswerCriteria} —— 抽出去是为了让判据本身可被单测
     * （手工构造假答案验证"好答案能过、坏答案必须挂"），详见那个类的注释。
     *
     * <p>这里只负责把 {@link AgentRun} 里的信息翻译成判据要的东西，
     * 不自己写任何判据逻辑：一旦判据在跑分器和门禁里各写一份，
     * 就会出现"报告说过了、门禁说没过"这种没人能解释的分歧。
     */
    private static QaAnswerCriteria.Judgement check(EvalCase testCase, String answer, AgentRun run,
                                                    QaAnswerCriteria.Evidence contextEvidence) {
        return QaAnswerCriteria.judge(testCase, answer, run.steps(),
                run.reason() == AgentRun.TerminationReason.FINAL_ANSWER, contextEvidence);
    }

    private static List<String> titlesOf(String answer) {
        List<String> titles = new ArrayList<>();
        Matcher m = TITLE.matcher(answer);
        while (m.find()) {
            if (!titles.contains(m.group(1))) {
                titles.add(m.group(1));
            }
        }
        return titles;
    }

    // ------------------------------------------------------------------
    // 批量 + 并发
    // ------------------------------------------------------------------

    public static List<CaseResult> runAll(ChatService chat, List<EvalCase> cases) {
        List<CaseResult> results = new ArrayList<>();
        for (EvalCase testCase : cases) {
            results.add(runOne(chat, testCase));
        }
        return List.copyOf(results);
    }

    /**
     * 并发会话探针：用虚拟线程把同一批用例并发跑一遍，逐条比对答案是否与串行结果逐字节一致。
     *
     * <p><b>比对的为什么是"逐字节一致"而不是"准确率"</b>：
     * 本管线的检索与作答都是确定性的（哈希向量、规则模型，没有任何随机成分），
     * 所以同一问题同一租户的答案在正常情况下必须完全一样。
     * 一旦发生租户串号或进度回调整错会话，答案就会变得不一样 ——
     * 而这类缺陷在低并发下几乎不可能被发现（{@code ChatService} 的注释里专门写了这一点）。
     * 用"一致性"当判据，等于把它变成一个可以在 CI 里自动发现的问题。
     *
     * @param levels 要探测的并发档位，例如 32 / 64 / 128 / 256
     */
    public static List<ConcurrencyRow> probeConcurrency(ChatService chat,
                                                        List<EvalCase> cases,
                                                        int[] levels) {
        Map<String, String> baseline = new HashMap<>();
        for (EvalCase testCase : cases) {
            CaseResult r = runOne(chat, testCase);
            baseline.put(testCase.id(), r.answer() == null ? "" : r.answer());
        }

        List<ConcurrencyRow> rows = new ArrayList<>();
        for (int level : levels) {
            long startedAt = System.nanoTime();
            List<String> mismatches = new ArrayList<>();
            try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Callable<String>> tasks = new ArrayList<>(level);
                for (int i = 0; i < level; i++) {
                    EvalCase testCase = cases.get(i % cases.size());
                    tasks.add(() -> {
                        AgentRequest request = new AgentRequest(
                                "conc-" + level + "-" + testCase.id() + "-" + System.nanoTime(),
                                testCase.tenantId(), "conc-user", testCase.question());
                        try {
                            TenantContext.set(testCase.tenantId());
                            AgentRun run = chat.run(request, ProgressListener.NOOP);
                            String answer = run.answer() == null ? "" : run.answer();
                            return answer.equals(baseline.get(testCase.id()))
                                    ? null
                                    : testCase.id() + " 的答案与串行结果不一致";
                        } finally {
                            TenantContext.clear();
                        }
                    });
                }
                List<Future<String>> futures = pool.invokeAll(tasks);
                for (Future<String> f : futures) {
                    String problem = f.get();
                    if (problem != null) {
                        mismatches.add(problem);
                    }
                }
            } catch (Exception e) {
                mismatches.add("并发执行异常: " + e);
            }
            long elapsed = (System.nanoTime() - startedAt) / 1_000_000L;
            rows.add(new ConcurrencyRow(level, elapsed, List.copyOf(mismatches)));
        }
        return List.copyOf(rows);
    }

    /**
     * 一档并发的结果。
     *
     * @param elapsedMillis 该档全部会话跑完的墙钟时间
     * @param mismatches    与串行结果不一致的条目，空表示零串号
     */
    public record ConcurrencyRow(int sessions, long elapsedMillis, List<String> mismatches) {

        public boolean clean() {
            return mismatches.isEmpty();
        }
    }

    // ------------------------------------------------------------------
    // 统计与报告
    // ------------------------------------------------------------------

    public record CategoryStat(String category, int total, int passed) {

        public double rate() {
            return total == 0 ? 0d : (double) passed / total;
        }
    }

    /** 按分类汇总，顺序固定（LinkedHashMap），报告里的表才不会每次跑都换行序。 */
    public static Map<String, CategoryStat> byCategory(List<CaseResult> results) {
        Map<String, CategoryStat> stats = new LinkedHashMap<>();
        for (String category : List.of("multi_hop", "coref", "out_of_scope", "isolation")) {
            long total = results.stream().filter(r -> r.category().equals(category)).count();
            if (total == 0) {
                continue;
            }
            long passed = results.stream().filter(r -> r.category().equals(category) && r.passed()).count();
            stats.put(category, new CategoryStat(category, (int) total, (int) passed));
        }
        return stats;
    }

    public static double passRate(List<CaseResult> results) {
        if (results.isEmpty()) {
            return 0d;
        }
        long passed = results.stream().filter(CaseResult::passed).count();
        return (double) passed / results.size();
    }

    /** 百分位。样本量小（几十条）时用最接近的次序统计量，不做插值 —— 插值出来的"P95"是编的。 */
    public static long percentile(List<Long> values, double p) {
        if (values.isEmpty()) {
            return 0L;
        }
        List<Long> sorted = new ArrayList<>(values);
        sorted.sort(Long::compareTo);
        int index = (int) Math.ceil(p * sorted.size()) - 1;
        return sorted.get(Math.max(0, Math.min(sorted.size() - 1, index)));
    }

    /** 渲染 Markdown 报告。写文件由调用方负责，便于测试里指定落点。 */
    public static String renderMarkdown(List<CaseResult> results,
                                        List<ConcurrencyRow> concurrency,
                                        double minEvidence,
                                        String generatedAt) {
        StringBuilder md = new StringBuilder();
        md.append("# AgentHub 问答评测报告\n\n");
        md.append("- 生成时间：").append(generatedAt).append('\n');
        md.append("- 用例总数：").append(results.size()).append('\n');
        md.append("- 证据阈值 agenthub.rag.min-evidence = ").append(minEvidence).append('\n');
        md.append("- 运行方式：真实装配（AgentCoreConfiguration）+ ChatService，进程内同步调用\n\n");

        long passed = results.stream().filter(CaseResult::passed).count();
        md.append("## 总览\n\n");
        md.append("| 指标 | 值 |\n| --- | --- |\n");
        md.append("| 通过 / 总数 | ").append(passed).append(" / ").append(results.size()).append(" |\n");
        md.append("| 通过率 | ").append(String.format("%.1f%%", passRate(results) * 100)).append(" |\n\n");

        md.append("## 分类结果\n\n");
        md.append("| 分类 | 通过 / 总数 | 通过率 |\n| --- | --- | --- |\n");
        byCategory(results).values().forEach(s -> md.append("| ")
                .append(s.category()).append(" | ")
                .append(s.passed()).append(" / ").append(s.total()).append(" | ")
                .append(String.format("%.1f%%", s.rate() * 100)).append(" |\n"));
        md.append('\n');

        md.append("## 判据信号\n\n");
        md.append("判据是「有没有拿到可用检索证据 + 核心事实覆盖了没有」，两者都与措辞无关。\n");
        md.append("最后两行是<b>旧的形状指标</b>，只记录不判成败 —— 它们量的是「像不像离线替身」，\n");
        md.append("离线替身应当接近 100%，真模型天然很低，这个落差本身就是缺陷 103 的证据。\n\n");
        List<CaseResult> answerCases = results.stream().filter(r -> !r.evalCase().expectRefuse()).toList();
        long withEvidence = answerCases.stream().filter(r -> r.evidenceTotal() > 0).count();
        long viaContext = answerCases.stream().filter(r -> r.contextSnippets() > 0).count();
        long viaTool = answerCases.stream().filter(r -> r.toolHits() > 0).count();
        long cited = answerCases.stream().filter(r -> r.citeOverlap() >= QaAnswerCriteria.CITE_OVERLAP).count();
        long templateShaped = results.stream().filter(CaseResult::templateShape).count();
        long refusalShaped = results.stream().filter(CaseResult::refusalShape).count();
        md.append("| 指标 | 值 | 说明 |\n| --- | --- | --- |\n");
        md.append("| 应作答用例拿到可用证据 | ").append(withEvidence).append(" / ")
                .append(answerCases.size())
                .append(" | 两条证据来路任一有片段即算（缺陷 104：只认一条会整类误判） |\n");
        md.append("| └ 来自预检索注入 | ").append(viaContext).append(" / ").append(answerCases.size())
                .append(" | contextProvider 在 run 开始时检索并拼进上下文 |\n");
        md.append("| └ 来自模型主动调工具 | ").append(viaTool).append(" / ").append(answerCases.size())
                .append(" | 模型自己调 kb.search |\n");
        md.append("| 应作答用例引用了原文（信号） | ").append(cited).append(" / ").append(answerCases.size())
                .append(" | 与检索原文的归一化 4-gram 覆盖率 ≥ ")
                .append(String.format("%.0f%%", QaAnswerCriteria.CITE_OVERLAP * 100))
                .append("；<b>不判成败</b>：短答案天然容错低（\"年假上限是15天\"只有 0%） |\n");
        md.append("| 套用替身模板首句（形状） | ").append(templateShaped).append(" / ")
                .append(results.size()).append(" | 不判成败 |\n");
        md.append("| 出现替身拒答话术（形状） | ").append(refusalShaped).append(" / ")
                .append(results.size()).append(" | 不判成败 |\n\n");

        List<CaseResult> failures = results.stream().filter(r -> !r.passed()).toList();
        md.append("## 未通过用例（").append(failures.size()).append(" 条）\n\n");
        if (failures.isEmpty()) {
            md.append("无。\n\n");
        } else {
            for (CaseResult r : failures) {
                md.append("- **").append(r.id()).append("** [").append(r.category()).append("] ")
                        .append(r.evalCase().question()).append('\n');
                for (String f : r.failures()) {
                    md.append("  - ").append(f).append('\n');
                }
                // 失败信息里必须带上"它到底答了什么"：只写"没覆盖核心事实"，
                // 看报告的人还得去翻日志才能判断是模型的问题还是判据的问题。
                md.append("  - 实际答案: ").append(abbreviate(r.answer())).append('\n');
            }
            md.append('\n');
        }

        md.append("## 延迟（进程内，毫秒）\n\n");
        md.append("| 指标 | P50 | P95 | 最大 | 含义 |\n| --- | --- | --- | --- | --- |\n");
        md.append(row("首字延迟", results.stream().map(CaseResult::firstEventMillis).toList(),
                "发起 run 到第一个进度事件，对应前端首次看到反馈"));
        md.append(row("首个观察", results.stream().map(CaseResult::firstStepMillis).toList(),
                "第一次拿到工具结果，第一次有实质内容"));
        md.append(row("完整答案", results.stream().map(CaseResult::totalMillis).toList(),
                "run 返回，不含 HTTP/SSE 传输"));
        md.append('\n');

        md.append("## 并发会话探针（虚拟线程，答案须与串行逐字节一致）\n\n");
        md.append("| 并发会话数 | 墙钟耗时(ms) | 结果 |\n| --- | --- | --- |\n");
        for (ConcurrencyRow row : concurrency) {
            md.append("| ").append(row.sessions()).append(" | ").append(row.elapsedMillis()).append(" | ")
                    .append(row.clean() ? "零串号" : "发现 " + row.mismatches().size() + " 处不一致").append(" |\n");
        }
        md.append('\n');

        md.append("## 逐条明细\n\n");
        md.append("| 用例 | 分类 | 租户 | 结果 | 证据(预/工具) | 引用覆盖率 | 形状 | 首字(ms) | 命中文档 |\n");
        md.append("| --- | --- | --- | --- | --- | --- | --- | --- | --- |\n");
        for (CaseResult r : results) {
            md.append("| ").append(r.id())
                    .append(" | ").append(r.category())
                    .append(" | ").append(r.evalCase().tenantId())
                    .append(" | ").append(r.passed() ? "PASS" : "FAIL")
                    .append(" | ").append(r.contextSnippets()).append(" / ").append(r.toolHits())
                    .append(" | ").append(String.format("%.0f%%", r.citeOverlap() * 100))
                    .append(" | ").append(shape(r))
                    .append(" | ").append(r.firstEventMillis())
                    .append(" | ").append(r.titles().isEmpty() ? "-" : String.join("、", r.titles()))
                    .append(" |\n");
        }
        return md.toString();
    }

    /** 形状指标的可读写法。空表示这条答案既没套模板也没说拒答话术（真模型的常态）。 */
    private static String shape(CaseResult result) {
        List<String> marks = new ArrayList<>();
        if (result.templateShape()) {
            marks.add("模板");
        }
        if (result.refusalShape()) {
            marks.add("拒答话术");
        }
        return marks.isEmpty() ? "-" : String.join("+", marks);
    }

    private static String row(String name, List<Long> values, String meaning) {
        return "| " + name + " | " + percentile(values, 0.50) + " | " + percentile(values, 0.95)
                + " | " + (values.isEmpty() ? 0 : values.stream().mapToLong(Long::longValue).max().orElse(0))
                + " | " + meaning + " |\n";
    }

    // ------------------------------------------------------------------

    private static long millis(long nanos) {
        return nanos < 0 ? -1L : nanos / 1_000_000L;
    }

    private static String abbreviate(String text) {
        if (text == null) {
            return "(null)";
        }
        String flat = text.replaceAll("\\s+", " ").trim();
        return flat.length() <= 120 ? flat : flat.substring(0, 120) + "…";
    }

    /** 记录首字延迟的监听器。只读时间戳，不做任何阻塞或输出。 */
    private static final class TrackingListener implements ProgressListener {

        private final long startedAt = System.nanoTime();
        private volatile long firstEventNanos = -1L;
        private volatile long firstStepNanos = -1L;

        @Override
        public void onRoundStart(int round) {
            if (firstEventNanos < 0) {
                firstEventNanos = System.nanoTime() - startedAt;
            }
        }

        @Override
        public void onStep(StepRecord step) {
            if (firstStepNanos < 0) {
                firstStepNanos = System.nanoTime() - startedAt;
            }
        }
    }

    /** 默认并发档位。 */
    public static int[] defaultConcurrencyLevels() {
        return new int[]{32, 64, 128, 256};
    }

    /** 便于日志里打印当前档位。 */
    public static String describeLevels(int[] levels) {
        return Arrays.toString(levels);
    }
}
