package com.tradehub.app.mq.local;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

import java.time.Clock;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 本地消息表的<b>定时补偿</b>驱动器：每隔一小段固定时间招呼中继扫一轮。
 *
 * <h2>为什么这件事必须有一个驱动器，而且它值得单独一个类</h2>
 * 没有它，本地消息表只是"一张记录了该发什么的表"—— 下单后那条消息能不能出去，
 * 取决于下单请求恰好成功投了一次（{@code deliverOne} 的那一脚）。
 * 那一脚失败之后，记录会静静地躺在 {@code INIT} 上<b>直到进程结束</b>：
 * 表是对的、状态机是对的、中继也是对的，唯独没有人来按按钮。
 * 这类"所有零件都对、整机不转"的故障在日志里几乎不留痕迹，所以这里把它做成一个
 * 有统计、可被自检端点看见的对象（{@link #stats()}），而不是一行 {@code @Scheduled} 注解。
 *
 * <h2>最要命的一个坑：定时任务抛出异常会被<b>永久取消</b></h2>
 * Spring 的 {@code @Scheduled} 底层是 {@code ScheduledExecutorService}。任务抛出未捕获异常时，
 * 那个 future 就被标记为完成（异常态），<b>后续调度再也不会发生</b> ——
 * 不重启进程永远不会恢复，而日志里只有孤零零一条栈。
 * 所以 {@link #sweepOnce()} 把中继的调用整个包起来：中继自己已经做到"批内失败不中断整批"，
 * 这里是第二道闸，防的是"连中继都抛了"（比如表实现里的 NPE）。
 *
 * <h2>为什么扫描间隔是固定间隔（fixedDelay）而不是固定频率（fixedRate）</h2>
 * 固定频率下，若某一轮扫描比间隔还慢（表里积压很多、broker 很慢），
 * 轮次会互相叠加，最终变成"同一个线程池里塞满并发扫描"—— 而扫描本身是幂等的，
 * 叠加不会让积压更快清掉，只会让日志与统计互相污染。
 * 固定间隔（上一轮结束后再等 N 毫秒）天然自我限流。
 * 代价是"积压时扫描频率会下降"，但那正是此时最不该做的事（雪上加霜）。
 */
public class LocalMessageSweeper {

    private static final Logger log = LoggerFactory.getLogger(LocalMessageSweeper.class);

    private final LocalMessageRelay relay;
    private final Clock clock;

    private final AtomicLong runs = new AtomicLong();
    private final AtomicLong failedRuns = new AtomicLong();

    /** 最近一轮的明细。用 volatile 而不是加锁：读的人是排障端点，读到"上一轮"是可接受的。 */
    private volatile long lastSelected;
    private volatile long lastDelivered;
    private volatile long lastRetried;
    private volatile long lastDeadLettered;
    private volatile long lastSkipped;
    private volatile Instant lastRunAt;
    private volatile String lastError;

    public LocalMessageSweeper(LocalMessageRelay relay, Clock clock) {
        if (relay == null) {
            throw new IllegalArgumentException("relay must not be null");
        }
        this.relay = relay;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    /**
     * 定时入口。间隔与首次延迟都可由配置覆盖（见 application.yml 的 {@code tradehub.local-message}）。
     *
     * <p>首次延迟刻意不为 0：应用刚起来时 Spring 上下文还在装配、下游消费者可能刚注册完，
     * 这一瞬间的扫描没有意义（表里多半也没有到期记录），却会在启动日志里参一脚，
     * 让"启动是否正常"多一个无关的变量。
     */
    @Scheduled(fixedDelayString = "${tradehub.local-message.sweep-interval-ms:5000}",
            initialDelayString = "${tradehub.local-message.sweep-initial-delay-ms:1000}")
    public void sweepOnSchedule() {
        sweepOnce();
    }

    /**
     * 扫一轮（单测与将来的"手工触发一次"端点都走这里）。
     *
     * @return 本轮结果；中继抛异常时返回 {@code null} 并计入 {@link Stats#failedRuns()}
     */
    public LocalMessageRelay.SweepResult sweepOnce() {
        try {
            LocalMessageRelay.SweepResult result = relay.sweep();
            lastSelected = result.selected();
            lastDelivered = result.delivered();
            lastRetried = result.retried();
            lastDeadLettered = result.deadLettered();
            lastSkipped = result.skipped();
            lastError = null;
            lastRunAt = clock.instant();
            runs.incrementAndGet();
            return result;
        } catch (RuntimeException e) {
            // 吞掉但不静默：计数 + ERROR。吞是必须的（否则定时任务被永久取消），
            // 记下来也是必须的（否则"补偿停了"这件事只能靠积压慢慢发现）。
            failedRuns.incrementAndGet();
            lastError = e.getClass().getSimpleName() + ": " + e.getMessage();
            lastRunAt = clock.instant();
            log.error("本地消息表扫描抛异常（已隔离，定时任务继续；注意：若不隔离，"
                    + "@Scheduled 任务会被永久取消且不重启不恢复）", e);
            return null;
        }
    }

    /**
     * 扫描器统计，供自检端点。
     *
     * @param failedRuns 抛异常的次数。<b>非 0 就是"补偿在报错但还活着"</b>，
     *                   与"扫描停了"是两件不同的事 —— 后者看 {@code lastRunAt} 是否在原地不动
     * @param lastError  最近一次异常摘要；正常时为 {@code null}
     */
    public record Stats(long runs, long failedRuns, long lastSelected, long lastDelivered,
                        long lastRetried, long lastDeadLettered, long lastSkipped,
                        Instant lastRunAt, String lastError) {
    }

    public Stats stats() {
        return new Stats(runs.get(), failedRuns.get(), lastSelected, lastDelivered,
                lastRetried, lastDeadLettered, lastSkipped, lastRunAt, lastError);
    }
}
