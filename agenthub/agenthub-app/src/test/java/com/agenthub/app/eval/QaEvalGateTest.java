package com.agenthub.app.eval;

import com.agenthub.app.chat.ChatService;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 问答评测门禁 —— CI 里跑的那道卡。
 *
 * <h2>它防的是什么</h2>
 * 防的是"局部调优导致能力回退"：改一句 Prompt、换一个切分策略、
 * 调一个检索权重，都可能让某一类问题悄悄变差，而单测是绿的
 * （单测断言的是"代码按预期调用"，不是"答案对不对"）。
 * 这个测试断言的是<b>端到端答案</b>，所以它能在单元测试看不见的地方变红。
 *
 * <h2>阈值为什么不是 100%</h2>
 * 当前实测是 27/27 全绿，但门禁卡在 100% 会让任何一次无关波动（例如语料的正常扩充）
 * 直接把 CI 卡死，最后一定会被人加 {@code @Disabled} 掉 —— 那才是真正的失败。
 * 所以按分类设阈值，并留出余量；隔离这条单独卡死 100%，因为它是安全属性，
 * 不存在"偶尔泄漏一次可以接受"。
 *
 * <h2>报告落在哪</h2>
 * {@code agenthub-app/target/eval-report.md}。门禁脚本会把它复制到工程根目录，
 * 因为 {@code mvn clean} 会清掉 target —— 报告要能被归档、被下一次对比。
 */
@DisplayName("问答评测门禁：多跳推理 / 指代消解 / 库外拒答 / 跨租户隔离")
class QaEvalGateTest {

    /** 整体通过率下限。 */
    private static final double MIN_OVERALL = 0.90d;
    /** 单类通过率下限。 */
    private static final double MIN_PER_CATEGORY = 0.90d;
    /** 跨租户隔离必须零缺陷 —— 这是安全属性，不给余量。 */
    private static final double MIN_ISOLATION = 1.00d;
    /** 首字延迟 P95 上限（毫秒）。进程内同步调用，超过这个数说明引入了不该有的等待。 */
    private static final long MAX_FIRST_EVENT_P95_MILLIS = 200L;
    /** 完整答案 P95 上限（毫秒）。 */
    private static final long MAX_TOTAL_P95_MILLIS = 2_000L;

    private static final Path REPORT = Path.of("target", "eval-report.md");

    private static ChatService chat;
    private static List<EvalCase> cases;
    private static List<QaEvalRunner.CaseResult> results;
    private static List<QaEvalRunner.ConcurrencyRow> concurrency;
    private static double minEvidence;

    /**
     * 只跑一轮，两个测试共用结果。
     *
     * <p>不拆成"一个测试跑评测、一个测试跑并发"各跑一遍的原因：
     * 跑分要花时间，而两个测试看到的结果必须来自<b>同一次</b>运行，
     * 否则报告里的延迟和通过率是两次不同运行拼起来的，对比时会互相打架。
     */
    @BeforeAll
    static void runOnce() throws IOException {
        chat = QaEvalRunner.chatService();
        cases = EvalCase.load();
        minEvidence = QaEvalRunner.currentMinEvidence();
        results = QaEvalRunner.runAll(chat, cases);
        concurrency = QaEvalRunner.probeConcurrency(chat, cases, QaEvalRunner.defaultConcurrencyLevels());

        String markdown = QaEvalRunner.renderMarkdown(results, concurrency, minEvidence,
                LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
        Files.createDirectories(REPORT.getParent());
        Files.writeString(REPORT, markdown, StandardCharsets.UTF_8);

        // 把摘要打到测试输出里：CI 失败时第一眼看的就是这段，不该逼人去翻报告文件
        System.out.println("=== AgentHub 评测摘要（报告: " + REPORT.toAbsolutePath() + "）===");
        System.out.printf("证据阈值 min-evidence=%.2f, 用例=%d, 通过=%d (%.1f%%)%n",
                minEvidence, results.size(),
                results.stream().filter(QaEvalRunner.CaseResult::passed).count(),
                QaEvalRunner.passRate(results) * 100);
        for (Map.Entry<String, QaEvalRunner.CategoryStat> e : QaEvalRunner.byCategory(results).entrySet()) {
            QaEvalRunner.CategoryStat s = e.getValue();
            System.out.printf("  %-12s %2d/%2d  %.1f%%%n", s.category(), s.passed(), s.total(), s.rate() * 100);
        }
        System.out.println("  首字延迟 P50=" + QaEvalRunner.percentile(
                results.stream().map(QaEvalRunner.CaseResult::firstEventMillis).toList(), 0.50)
                + "ms P95=" + QaEvalRunner.percentile(
                results.stream().map(QaEvalRunner.CaseResult::firstEventMillis).toList(), 0.95) + "ms");
        System.out.println("  完整答案 P50=" + QaEvalRunner.percentile(
                results.stream().map(QaEvalRunner.CaseResult::totalMillis).toList(), 0.50)
                + "ms P95=" + QaEvalRunner.percentile(
                results.stream().map(QaEvalRunner.CaseResult::totalMillis).toList(), 0.95) + "ms");
        for (QaEvalRunner.ConcurrencyRow row : concurrency) {
            System.out.printf("  并发 %3d 会话: %dms %s%n", row.sessions(), row.elapsedMillis(),
                    row.clean() ? "零串号" : row.mismatches());
        }
    }

    @Test
    @DisplayName("整体与分类通过率达到阈值，且失败项必须是为零的隔离缺陷")
    void passRatesMeetThresholds() {
        String failureDetail = results.stream()
                .filter(r -> !r.passed())
                .map(r -> r.id() + ": " + String.join("; ", r.failures()))
                .reduce((a, b) -> a + "\n" + b)
                .orElse("(无失败项)");

        assertThat(QaEvalRunner.passRate(results))
                .as("整体通过率不达标。失败明细：\n" + failureDetail)
                .isGreaterThanOrEqualTo(MIN_OVERALL);

        Map<String, QaEvalRunner.CategoryStat> byCategory = QaEvalRunner.byCategory(results);
        byCategory.forEach((category, stat) -> {
            double floor = "isolation".equals(category) ? MIN_ISOLATION : MIN_PER_CATEGORY;
            assertThat(stat.rate())
                    .as("分类 %s 通过率 %.1f%% 低于下限 %.1f%%。失败明细：\n%s",
                            category, stat.rate() * 100, floor * 100, failureDetail)
                    .isGreaterThanOrEqualTo(floor);
        });

        assertThat(byCategory).as("四个场景分类都应有用例").hasSize(EvalCase.CATEGORIES.size());
    }

    @Test
    @DisplayName("首字延迟与完整答案延迟在预算内")
    void latencyWithinBudget() {
        long firstEventP95 = QaEvalRunner.percentile(
                results.stream().map(QaEvalRunner.CaseResult::firstEventMillis).toList(), 0.95);
        long totalP95 = QaEvalRunner.percentile(
                results.stream().map(QaEvalRunner.CaseResult::totalMillis).toList(), 0.95);

        assertThat(firstEventP95).as("首字延迟 P95 超预算").isLessThanOrEqualTo(MAX_FIRST_EVENT_P95_MILLIS);
        assertThat(totalP95).as("完整答案 P95 超预算").isLessThanOrEqualTo(MAX_TOTAL_P95_MILLIS);
    }

    @Test
    @DisplayName("并发会话零串号：答案必须与串行逐字节一致")
    void concurrentSessionsDoNotCrossTalk() {
        for (QaEvalRunner.ConcurrencyRow row : concurrency) {
            assertThat(row.mismatches())
                    .as("并发 %d 会话时出现串号，说明租户上下文或进度通道被共享了", row.sessions())
                    .isEmpty();
        }
        assertThat(concurrency).as("至少探测一个并发档位").isNotEmpty();
    }

    @Test
    @DisplayName("评测集本身可用：用例数与最少样本量要求")
    void evalSetIsSane() {
        // 用例太少时通过率没有统计意义，而且容易让人误以为"全绿=能力齐备"。
        assertThat(cases.size()).as("评测集规模过小").isGreaterThanOrEqualTo(20);
        assertThat(cases.stream().map(EvalCase::id).distinct().count())
                .as("用例 id 必须唯一，否则报告里定位不到具体是哪条").isEqualTo(cases.size());
        assertThat(cases.stream().filter(EvalCase::expectRefuse).count())
                .as("拒答类用例必须占到一定比例，否则测不出'什么都答'这种回退")
                .isGreaterThanOrEqualTo(8);
    }
}
