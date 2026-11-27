package com.tradehub.app.ledger;

import com.tradehub.domain.ledger.Discrepancy;
import com.tradehub.domain.ledger.ReconciliationReport;
import com.tradehub.domain.ledger.ReconciliationService;
import com.tradehub.domain.ledger.TradeLedgerSnapshot;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 定时对账任务（#25-6）：把六本账抄成快照，交给
 * {@link ReconciliationService} 比对，留住最后一份结论。
 *
 * <h2>它为什么必须"每次都留痕"，而不是只在有差异时才记</h2>
 * 一个只在异常时说话的监控，在它长期沉默时有两种完全不同的解释：
 * "一直很平"与"它压根没跑"。这两个解释的处置方式相反（一个是等着就行，
 * 一个是抢修调度）。所以这里<b>每一轮都把结论存下来</b>（{@code lastReport}），
 * 并单独记 {@code runs} / {@code failures} 两个计数 —— 自检端点据此可以回答
 * "最后一次对账是什么时候、对上多少条、差异几条"，
 * 而不是仅仅回答"现在有没有差异"。
 *
 * <h2>差异非 0 的日志等级：ERROR，且带证据</h2>
 * 对账发现差异意味着"六本账里至少有两本对不上"，它<b>不会自愈</b>
 * （不像本地消息表的 INIT，中继过一会儿自己就投出去了）。
 * 所以它必须打到 ERROR，并且每条差异都要能在日志里直接读到
 * "哪一个主体（订单 / SKU）、期望什么、实际什么、去查哪本账" ——
 * 这正是 {@link Discrepancy} 五个字段的设计目的：让告警本身可处置。
 *
 * <h2>为什么空账套不算"通过"，而且要单独说</h2>
 * 空账套（{@code checkedItems == 0}）时差异率恒为 0，若把它当"平"上报，
 * 就等于用一个"永远好看"的数骗自己（见 {@code ReconciliationReport.emptyScope}）。
 * 所以这一分支单独打一条 INFO，明说"没有可比对的账"，让读日志的人一眼看到
 * "这一轮其实什么都没对上"，而不是"这一轮很干净"。
 *
 * <h2>它与中间件无关</h2>
 * 本任务不需要 broker、不需要 PG —— 它只读仓储。<b>默认开启</b>，
 * 因为"一个默认关闭的对账"和"没有对账"是同一件事
 * （与 {@code LocalMessageSweeper} 同一条准则）。
 */
public class ReconciliationTask {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationTask.class);

    private final LedgerSnapshotSource snapshotSource;
    private final ReconciliationService reconciliationService;
    private final Clock clock;

    private final AtomicLong runs = new AtomicLong();
    private final AtomicLong failures = new AtomicLong();
    private final AtomicLong lastDiscrepancyCount = new AtomicLong();

    /**
     * 最后一份对账结论。
     *
     * <p>{@code volatile} 而不是加锁：写只有一个线程（调度线程 / 手工触发），
     * 读可能来自 HTTP 线程。引用赋值是原子的，读者要么看到上一份、要么看到新的 ——
     * 两份都是完整不可变的 {@link ReconciliationReport}（record + {@code List.copyOf}），
     * 所以不存在"读到写了一半的报告"。
     */
    private volatile ReconciliationReport lastReport;

    public ReconciliationTask(LedgerSnapshotSource snapshotSource,
                              ReconciliationService reconciliationService,
                              Clock clock) {
        if (snapshotSource == null) {
            throw new IllegalArgumentException("snapshotSource must not be null");
        }
        if (reconciliationService == null) {
            throw new IllegalArgumentException("reconciliationService must not be null");
        }
        this.snapshotSource = snapshotSource;
        this.reconciliationService = reconciliationService;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    /**
     * 定时入口。间隔与首次延迟都可由配置覆盖（见 {@code application.yml} 的 {@code tradehub.reconciliation}）。
     *
     * <p>与 {@code LocalMessageSweeper} 同两条纪律：固定<b>间隔</b>（不是固定频率，
     * 避免慢轮次互相叠加）、首次延迟不为 0（启动瞬间上下文还在装配，
     * 那一刻的对账结果会被"种子库存刚写完、订单还没有"这种瞬时状态污染）。
     *
     * <p>⚠️ 间隔刻意比本地消息表的扫描（5 秒）大得多：对账是"盘点"，
     * 它要看到的是一个<b>相对稳定</b>的账，而不是"正好抓在一次事务的两半之间"的中间态。
     * 来得太快，假差异就会淹没真差异。
     */
    @Scheduled(fixedDelayString = "${tradehub.reconciliation.interval-ms:60000}",
            initialDelayString = "${tradehub.reconciliation.initial-delay-ms:10000}")
    public void reconcileOnSchedule() {
        runOnce();
    }

    /**
     * 执行一轮对账（定时触发与手工触发共用这一条路径）。
     *
     * <p>取数或比对抛异常<b>不</b>往上传：一个后台定时任务把异常抛出去，
     * 表现为"日志里一行堆栈、然后这个任务就再没有下一轮"（取决于调度器配置），
     * 而对账失败本身不该让调度停摆。所以这里捕获、记 {@code failures}、
     * 并让 {@code lastReport} 保持上一份（不覆盖成"看起来干净"的空报告）。
     */
    public void runOnce() {
        runs.incrementAndGet();
        try {
            TradeLedgerSnapshot snapshot = snapshotSource.snapshot();
            ReconciliationReport report = reconciliationService.reconcile(snapshot, Instant.now(clock));
            lastReport = report;
            lastDiscrepancyCount.set(report.discrepancyCount());
            report(report);
        } catch (RuntimeException e) {
            failures.incrementAndGet();
            // 取数失败（连不上库）与比对失败（快照不合法）是两类问题，但处置相同：
            // 先保证这条 ERROR 带着堆栈落到日志里，下一轮再试。不覆盖 lastReport ——
            // 覆盖成"空报告"会让端点显示"刚对过、很干净"，而事实是"这一轮根本没对上"。
            log.error("对账任务本轮失败（保留上一份结论，下一轮重试）：{}", e.getMessage(), e);
        }
    }

    private void report(ReconciliationReport report) {
        if (report.emptyScope()) {
            log.info("对账完成：没有可比对的账（checkedItems=0），差异率 0 不具意义 —— "
                    + "判据见 ReconciliationReport.emptyScope()");
            return;
        }
        if (report.clean()) {
            log.info("对账通过：checkedItems={} 差异 0 差异率={}", report.checkedItems(), report.discrepancyRate());
            return;
        }
        // 差异非 0：先给一行"按种类聚合"的汇总（人要的是"哪儿不对"），
        // 再逐条给明细（人要的是"具体哪一单 / 哪个 SKU、去查哪本账"）。
        log.error("对账发现差异：checkedItems={} 差异={} 差异率={} 分布={}",
                report.checkedItems(), report.discrepancyCount(), report.discrepancyRate(), report.byKind());
        for (Discrepancy discrepancy : report.discrepancies()) {
            log.error("对账差异 [{}] 主体={} 期望={} 实际={} —— {}",
                    discrepancy.kind(), discrepancy.subject(),
                    discrepancy.expected(), discrepancy.actual(), discrepancy.detail());
        }
    }

    /** 最后一份对账结论；从未跑过时为空。 */
    public ReconciliationReport lastReport() {
        return lastReport;
    }

    /** 观测统计（供自检端点）。 */
    public Stats stats() {
        ReconciliationReport report = lastReport;
        return new Stats(runs.get(), failures.get(), lastDiscrepancyCount.get(),
                report == null ? null : report.checkedAt(),
                report == null ? 0 : report.checkedItems(),
                report != null && report.emptyScope());
    }

    /**
     * @param runs                 已执行轮数（{@code runs} 长期不增 = 调度停了）
     * @param failures             取数/比对失败的轮数
     * @param lastDiscrepancyCount 最近一轮的差异条目数
     * @param lastCheckedAt        最近一轮的取数时刻（{@code null} = 从未跑过）
     * @param lastCheckedItems     最近一轮的对账条目数（差异率的<b>分母</b>）
     * @param lastEmptyScope       最近一轮的分母是否为 0（"没对上账"，不是"账是平的"）
     */
    public record Stats(long runs, long failures, long lastDiscrepancyCount, Instant lastCheckedAt,
                        long lastCheckedItems, boolean lastEmptyScope) {
    }

    /** 供测试断言：一次对账产生的差异明细（缺省为空）。 */
    public List<Discrepancy> lastDiscrepancies() {
        ReconciliationReport report = lastReport;
        return report == null ? List.of() : report.discrepancies();
    }
}
