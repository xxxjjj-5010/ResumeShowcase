package com.tradehub.app.mq.local;

import com.tradehub.domain.mq.DelayLevel;
import com.tradehub.domain.mq.LocalMessage;
import com.tradehub.domain.mq.LocalMessageState;
import com.tradehub.domain.mq.LocalMessageStore;
import com.tradehub.domain.mq.MessagePublisher;
import com.tradehub.domain.mq.RetryPolicy;
import com.tradehub.domain.mq.SendReceipt;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 本地消息表的中继（定时补偿重投的执行体）。
 *
 * <h2>它是这个机制里唯一会调用 {@code publisher} 的地方</h2>
 * 这一条比它做的任何事都重要。业务代码（下单、支付）<b>再也不能直接把消息发给 broker</b>：
 * 一旦允许，就会有人写下"先提交订单、再发消息"，缺口（#25-4）就原样回来了。
 * 业务唯一的写入口是往消息表插一条 {@code INIT}，投递由这里统一执行 ——
 * 于是"消息到底有没有发出去"变成"表里这条记录现在是什么状态"，
 * 一个可以查、可以算、可以告警的问题。
 *
 * <h2>一轮扫描（{@link #sweep()}）的三步</h2>
 * <pre>
 *   1. selectDue(now, batchSize)   取到期且未到终点的记录（限批，让一轮有界）
 *   2. 逐条投递；每条的结果落到三种写回之一：
 *        受理           → advance(SENT 或 CONFIRMED)
 *        失败且有预算   → advance(仍待投递 + 新的 nextAttemptAt)
 *        失败且无预算   → advance(FAILED) + ERROR 告警
 *   3. 任何一条的失败都<b>不能</b>中断整批
 * </pre>
 * 第 3 条是有代价的取舍：它意味着 publisher 里一个愚蠢的 NPE 也不会上抛，
 * 而是被当成"可重试的投递失败"。取舍的理由是收益不对称 ——
 * 上抛的后果是"一条坏消息让后面所有消息永远投不出去"（整批阻塞），
 * 不上抛的后果是"坏消息在 maxAttempts 轮后带着异常信息落 FAILED"（可见、可查、不扩散）。
 * 后者是个可观测的失败，前者是个不可观测的停摆。
 *
 * <h2>退避时间线同时被复用为"等待下游确认"的窗口</h2>
 * 普通消息投出去后进 {@code SENT}，等待下游确认；等不到就按同一条时间线重投。
 * 这是一个<b>有意的简化</b>：严格来说"重试投递"与"等待确认"应当是两套时长
 * （后者通常长得多）。这里合用一条，换来的是"所有时间行为都只由一个
 * {@link RetryPolicy} 决定"，可以在离线单测里被精确断言。代价写在明处：
 * 确认窗口偏短会把慢性消费方变成重复投递 —— 而重复投递在本工程是安全的，
 * 因为消费端幂等键就是订单状态本身。
 */
public class LocalMessageRelay {

    private static final Logger log = LoggerFactory.getLogger(LocalMessageRelay.class);

    /** 一轮扫描的默认上限。 */
    public static final int DEFAULT_BATCH_SIZE = 200;

    private final LocalMessageStore store;
    private final MessagePublisher publisher;
    private final RetryPolicy retryPolicy;
    private final Clock clock;
    private final int batchSize;

    private final AtomicLong sweeps = new AtomicLong();
    private final AtomicLong kicked = new AtomicLong();
    private final AtomicLong scanned = new AtomicLong();
    private final AtomicLong delivered = new AtomicLong();
    private final AtomicLong retried = new AtomicLong();
    private final AtomicLong deadLettered = new AtomicLong();
    private final AtomicLong skipped = new AtomicLong();

    public LocalMessageRelay(LocalMessageStore store,
                             MessagePublisher publisher,
                             RetryPolicy retryPolicy,
                             Clock clock,
                             int batchSize) {
        if (store == null || publisher == null || retryPolicy == null || clock == null) {
            throw new IllegalArgumentException("store/publisher/retryPolicy/clock must not be null");
        }
        if (batchSize < 1) {
            throw new IllegalArgumentException("batchSize 必须 >= 1，实际 " + batchSize);
        }
        this.store = store;
        this.publisher = publisher;
        this.retryPolicy = retryPolicy;
        this.clock = clock;
        this.batchSize = batchSize;
    }

    /**
     * 扫一轮：把当前到期的记录尽量投出去。
     *
     * @return 本轮各结果的数量（供测试精确断言，也供日志）
     */
    public SweepResult sweep() {
        Instant now = clock.instant();
        List<LocalMessage> due = store.selectDue(now, batchSize);
        sweeps.incrementAndGet();
        scanned.addAndGet(due.size());

        int d = 0;
        int r = 0;
        int dead = 0;
        int skip = 0;
        for (LocalMessage message : due) {
            switch (deliver(message, now)) {
                case DELIVERED -> d++;
                case RETRIED -> r++;
                case DEAD_LETTERED -> dead++;
                case SKIPPED, NOT_DUE, NOT_FOUND -> skip++;
            }
        }
        if (!due.isEmpty()) {
            log.debug("本地消息表扫描：选中={} 投出={} 待重投={} 判死={} 跳过={}",
                    due.size(), d, r, dead, skip);
        }
        return new SweepResult(due.size(), d, r, dead, skip);
    }

    /**
     * 只投一条（供下单提交后"立刻踢一脚"用）。
     *
     * <p>为什么需要这个而不是提交后直接调 {@link #sweep()}：下单请求的响应里要带上
     * "超时关单已排定"的结论（第 #25-4 轮的 43 条断言正是看这一点）。
     * 若靠定时扫描，这个结论要等到下一次扫描才成立 —— 于是接口的语义从
     * "我保证排定了"退化成"我保证最终会排定"，而后者对调用方没有价值。
     * 这里在事务提交后同步投一次，把"毫秒级立刻可观察"补回来；
     * 投失败也<b>不影响</b>下单成功 —— 记录还在表里，扫描会重投。
     *
     * @return 本次投递的结果；记录不存在返回 {@link Outcome#NOT_FOUND}
     */
    public Outcome deliverOne(String messageId) {
        Instant now = clock.instant();
        Optional<LocalMessage> found = store.find(messageId);
        if (found.isEmpty()) {
            return Outcome.NOT_FOUND;
        }
        LocalMessage message = found.get();
        if (message.nextAttemptAt().isAfter(now)) {
            return Outcome.NOT_DUE;
        }
        kicked.incrementAndGet();
        return deliver(message, now);
    }

    /**
     * 单条投递：唯一一处会碰 broker 的逻辑。
     *
     * <p>流程上刻意把"判定"和"写回"分开，中间不持有任何锁：
     * 判定依据的是<b>读取时的快照</b>，写回用 CAS 兜住"读完之后被别人改过"。
     * 这正是 {@link LocalMessageStore#advance} 存在的理由。
     */
    private Outcome deliver(LocalMessage message, Instant now) {
        if (!message.state().pending()) {
            return Outcome.SKIPPED;
        }
        int attemptNo = message.nextAttemptNumber();
        if (attemptNo == 0) {
            // 预算已空却还活着 —— 这种记录本不该存在（状态机不允许），
            // 出现了就说明有人在库上手工改过。判死它，比让它继续占着扫描窗口好。
            LocalMessage dead = message.deliveryFailed(now,
                    "预算已空（attempts=" + message.attempts() + " >= maxAttempts=" + message.maxAttempts()
                            + "）却仍处于待投递态，判定为被外部改写过的脏记录");
            return writeOrSkip(message, dead, true);
        }

        String error;
        SendReceipt receipt = null;
        try {
            receipt = message.delayed()
                    ? publisher.sendDelay(message.topic(), message.bizKey(), message.body(), message.delayLevel())
                    : publisher.send(message.topic(), message.bizKey(), message.body());
            error = receipt.accepted() ? null : "broker 未受理：" + receipt.detail();
        } catch (RuntimeException e) {
            error = "投递抛异常：" + e.getClass().getSimpleName() + "：" + e.getMessage();
        }

        if (error == null) {
            // 受理成功。延迟消息直接进终态（延迟是 broker 的职责，中继等不到它的生效），
            // 普通消息进 SENT 等下游确认 —— 这个分支在 LocalMessage 里，这里不重复判断。
            LocalMessage next = message.acceptedByBroker(now, retryPolicy.nextAttemptAt(now, attemptNo));
            if (log.isInfoEnabled()) {
                log.info("本地消息已投出 messageId={} topic={} bizKey={} 第{}次 结果={} 延迟={}",
                        message.messageId(), message.topic(), message.bizKey(), attemptNo,
                        next.state(), DelayLevel.describe(message.delayLevel()));
            }
            return writeOrSkip(message, next, false);
        }

        LocalMessage next = attemptNo >= message.maxAttempts()
                // 最后一次机会用掉了，失败即终点。
                ? message.deliveryFailed(now, error)
                : message.deliveryRejected(now, retryPolicy.nextAttemptAt(now, attemptNo), error);
        return writeOrSkip(message, next, true);
    }

    /**
     * 写回；CAS 失败表示这条已被别人处理过，跳过而不是报错。
     *
     * @param alarm 判死时是否打 ERROR（只有落 FAILED 才需要，因为那只意味着
     *              "一条业务意图永远没能送达"，必须有人介入）
     */
    private Outcome writeOrSkip(LocalMessage before, LocalMessage after, boolean alarm) {
        boolean written = store.advance(before.messageId(), before.state(), after);
        if (!written) {
            // 两个中继抢同一条，或者被手工改库。这不是错误，是 CAS 的正常结局。
            log.debug("本地消息状态推进未生效（已被并发的处理者改动）messageId={} 期望状态={}",
                    before.messageId(), before.state());
            skipped.incrementAndGet();
            return Outcome.SKIPPED;
        }
        if (after.state() == LocalMessageState.FAILED) {
            deadLettered.incrementAndGet();
            if (alarm) {
                log.error("本地消息重投预算耗尽，已判死（需要人工介入：查到记录后改回 INIT 并清零 attempts）"
                                + "messageId={} topic={} bizKey={} attempts={} 最后错误={}",
                        after.messageId(), after.topic(), after.bizKey(), after.attempts(), after.lastError());
            }
            return Outcome.DEAD_LETTERED;
        }
        if (after.state().pending()) {
            retried.incrementAndGet();
            log.warn("本地消息投递失败，已排入重投 messageId={} topic={} bizKey={} attempts={} 下次尝试={} 原因={}",
                    after.messageId(), after.topic(), after.bizKey(), after.attempts(),
                    after.nextAttemptAt(), after.lastError());
            return Outcome.RETRIED;
        }
        delivered.incrementAndGet();
        return Outcome.DELIVERED;
    }

    /** 排障端点用的累计统计。 */
    public RelayStats stats() {
        return new RelayStats(sweeps.get(), kicked.get(), scanned.get(), delivered.get(),
                retried.get(), deadLettered.get(), skipped.get(),
                store.countByState(), batchSize, retryPolicy.describe(),
                "批内失败不中断整批；退避时间线同时充当下游确认窗口");
    }

    /** 单条投递的结局。 */
    public enum Outcome {
        /** 已被 broker 受理并写回。 */
        DELIVERED,
        /** 投递失败但还有预算，已排入下一次。 */
        RETRIED,
        /** 预算耗尽，已落 {@code FAILED}。 */
        DEAD_LETTERED,
        /** 状态已变（并发处理者赢了 CAS，或已到终点），本次不动。 */
        SKIPPED,
        /** 还没到期（仅 {@link #deliverOne} 会返回）。 */
        NOT_DUE,
        /** 记录不存在（仅 {@link #deliverOne} 会返回）。 */
        NOT_FOUND
    }

    /** 一轮扫描的结果。 */
    public record SweepResult(int selected, int delivered, int retried, int deadLettered, int skipped) {

        public boolean idle() {
            return selected == 0;
        }
    }

    /**
     * 中继的累计统计。
     *
     * @param byState     各状态存量。<b>下游告警看的是这里</b>：
     *                    {@code INIT} 长期不降说明投不出去，{@code FAILED} 增长说明有意图永久丢失。
     * @param batchSize   单轮上限（暴露出来是为了让"选中数一直等于上限"这件事能被识别为积压）
     */
    public record RelayStats(long sweeps,
                             long kicked,
                             long scanned,
                             long delivered,
                             long retried,
                             long deadLettered,
                             long skipped,
                             java.util.Map<LocalMessageState, Long> byState,
                             int batchSize,
                             String policy,
                             String note) {
    }
}
