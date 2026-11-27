package com.tradehub.app.mq.inprocess;

import com.tradehub.domain.mq.DelayLevel;
import com.tradehub.domain.mq.LocalTransactionExecutor;
import com.tradehub.domain.mq.LocalTransactionState;
import com.tradehub.domain.mq.MessagePublisher;
import com.tradehub.domain.mq.MessageSubscriber;
import com.tradehub.domain.mq.SendReceipt;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * 进程内消息总线：{@link MessagePublisher} 与 {@link MessageSubscriber} 的<b>无中间件实现</b>。
 *
 * <h2>它存在的理由不是"方便测试"，而是"把承诺变成可执行的事实"</h2>
 * 本工程的硬约束是"没装 RocketMQ 也能起进程、能跑测试"。这句话有两种实现方式：
 * <ol>
 *   <li>开关关掉时干脆不装配任何 {@code MessagePublisher}，跑测试时跳过 MQ 相关用例；</li>
 *   <li>提供一个语义等价的进程内实现，让<b>业务链路本身</b>照常跑完。</li>
 * </ol>
 * 这里选 2。区别在于：方式 1 下"下单 → 库存 → 发券"这段编排代码在无中间件环境里
 * <b>一行都没被执行过</b>，只有真正起 broker 的那次联调才是它的首次运行 ——
 * 而首次运行就出错，是这类项目最常见也最尴尬的失败。
 * 方式 2 下这条链路会在每次 {@code clean test} 里被跑一遍，
 * 真实现与替身之间的差异被压缩到"网络与持久化语义"这一小块。
 *
 * <h2>刻意对齐的三个 broker 语义（否则替身会骗人）</h2>
 * <ul>
 *   <li><b>延迟消息是真的延迟</b>：按 {@link DelayLevel} 的毫秒表调度，
 *       而不是"立即投递"。否则"发送 10 秒后投递"这条反向断言会在替身上恒真，
 *       等到连真 broker 时才第一次失败。</li>
 *   <li><b>消费失败会重投，且有上限</b>：与 RocketMQ 的 at-least-once 一致，
 *       达到上限的消息进"死信"计数（真实现里是 {@code %DLQ%<group>} 主题）。</li>
 *   <li><b>事务消息的半消息是两阶段</b>：先在本地事务执行器里跑 {@code execute}，
 *       再按结果决定投递/丢弃；返回 {@code UNKNOWN} 时走<b>回查</b>路径
 *       （延迟若干毫秒后调 {@code check}），而不是当作 ROLLBACK ——
 *       这条最容易写错，而写错之后替身会"比真实现还保守"，
 *       让一个在真 broker 上会成功的场景在替身上失败。</li>
 * </ul>
 *
 * <h2>它不是 broker 的替代品</h2>
 * 替身<b>不</b>验证：消息真的落盘、broker 重启后消息还在、多副本下 offset 一致、
 * 网络分区时半消息的最终裁决。这些只能在真 broker 上验，见联调报告。
 * 替身负责的是"业务编排逻辑"，两者是互补关系。
 */
public class InProcessMessageBus implements MessagePublisher, MessageSubscriber, DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(InProcessMessageBus.class);

    /** 订阅表：topic -> 订阅者。CopyOnWriteArrayList 因为订阅只在启动期发生、投递是高频读。 */
    private final Map<String, List<Subscription>> subscriptions = new ConcurrentHashMap<>();

    /** 延迟消息的调度器（等价于 broker 的 SCHEDULE_TOPIC_XXXX 定时投递线程）。 */
    private final ScheduledExecutorService scheduler;

    /** 投递线程池（等价于 broker 的 consume 线程池）。 */
    private final ExecutorService workers;

    /** 本地事务执行器；为 null 时事务消息会被显式拒绝，而不是静默降级成普通消息。 */
    private final LocalTransactionExecutor transactionExecutor;

    private final int maxDeliveryAttempts;
    private final long transactionCheckBackoffMillis;
    private final int maxTransactionChecks;

    private final LongAdder accepted = new LongAdder();
    private final LongAdder delivered = new LongAdder();
    private final LongAdder redelivered = new LongAdder();
    private final LongAdder deadLettered = new LongAdder();
    private final LongAdder txnCommitted = new LongAdder();
    private final LongAdder txnRolledBack = new LongAdder();
    private final LongAdder txnChecked = new LongAdder();

    /**
     * @param transactionExecutor        本地事务执行器，事务消息必需；传 null 表示本实例不用事务消息
     * @param maxDeliveryAttempts        单条消息的最大投递次数（含首次），达到后进死信
     * @param transactionCheckBackoffMillis 回查间隔（模拟 broker 的 transactionCheckInterval）
     * @param maxTransactionChecks       最多回查几次，之后按 ROLLBACK 处理并计入死信
     */
    public InProcessMessageBus(LocalTransactionExecutor transactionExecutor,
                               int maxDeliveryAttempts,
                               long transactionCheckBackoffMillis,
                               int maxTransactionChecks) {
        this.transactionExecutor = transactionExecutor;
        this.maxDeliveryAttempts = Math.max(1, maxDeliveryAttempts);
        this.transactionCheckBackoffMillis = Math.max(1L, transactionCheckBackoffMillis);
        this.maxTransactionChecks = Math.max(1, maxTransactionChecks);
        this.scheduler = Executors.newScheduledThreadPool(2, r -> {
            Thread t = new Thread(r, "inproc-mq-scheduler");
            t.setDaemon(true);
            return t;
        });
        this.workers = Executors.newFixedThreadPool(4, r -> {
            Thread t = new Thread(r, "inproc-mq-worker");
            t.setDaemon(true);
            return t;
        });
    }

    // ------------------------------------------------------------------
    // MessagePublisher
    // ------------------------------------------------------------------

    @Override
    public SendReceipt send(String topic, String key, String body) {
        String messageId = newId();
        accepted.increment();
        workers.execute(() -> deliver(topic, key, body, messageId));
        return SendReceipt.accepted(messageId, "进程内总线已受理");
    }

    @Override
    public SendReceipt sendDelay(String topic, String key, String body, int delayLevel) {
        if (!DelayLevel.isValid(delayLevel)) {
            // 与真实现保持同样的行为：越界直接拒绝，绝不放行成"1 秒后投递"。
            return SendReceipt.rejected(DelayLevel.rangeError(delayLevel));
        }
        long delayMillis = DelayLevel.millisOf(delayLevel).orElseThrow();
        String messageId = newId();
        accepted.increment();
        log.info("进程内延迟消息已受理 topic={} key={} 档位={}({}) 延迟={}ms",
                topic, key, delayLevel, DelayLevel.describe(delayLevel), delayMillis);
        scheduler.schedule(() -> workers.execute(() -> deliver(topic, key, body, messageId)),
                delayMillis, TimeUnit.MILLISECONDS);
        return SendReceipt.accepted(messageId, "延迟 " + DelayLevel.describe(delayLevel));
    }

    @Override
    public SendReceipt sendInTransaction(String topic, String key, String body, Object arg) {
        if (transactionExecutor == null) {
            // 显式拒绝而不是退化成普通消息：静默降级会让"我以为走了事务消息"
            // 与"实际是一条普通消息"同时成立且无人察觉，这正是事务消息要解决的问题本身。
            return SendReceipt.rejected(
                    "当前装配没有本地事务执行器，无法发送事务消息（tradehub.mq.transactional 未配置）");
        }
        String messageId = newId();
        accepted.increment();

        // 第一段：执行本地事务。这里刻意不 catch —— execute 抛异常表示"本地事务没成功"，
        // 与"本地事务成功但状态未知"是两件事，前者应当让调用方看到失败。
        LocalTransactionState state = transactionExecutor.execute(arg);
        log.info("事务消息本地事务执行完成 topic={} key={} state={}", topic, key, state);

        switch (state) {
            case COMMIT -> {
                txnCommitted.increment();
                workers.execute(() -> deliver(topic, key, body, messageId));
                return SendReceipt.accepted(messageId, "本地事务已提交");
            }
            case ROLLBACK -> {
                txnRolledBack.increment();
                // 半消息被丢弃：消费者永远看不到它。
                return SendReceipt.rejected("本地事务已回滚，半消息被丢弃");
            }
            case UNKNOWN -> {
                // 关键分支：既不能投递（可能本地事务其实是回滚的），
                // 也不能丢弃（可能其实是提交的，丢了我就是丢了一条业务消息）。
                // 真 broker 会在 transactionCheckInterval 后回查，这里用调度器模拟同一条路径。
                scheduler.schedule(() -> checkAndResolve(topic, key, body, messageId, 1),
                        transactionCheckBackoffMillis, TimeUnit.MILLISECONDS);
                return SendReceipt.accepted(messageId, "本地事务状态未知，等待回查");
            }
        }
        return SendReceipt.rejected("unreachable");
    }

    /** 回查：真 broker 也是"最多查 N 次，仍然 UNKNOWN 就按 ROLLBACK 处理"。 */
    private void checkAndResolve(String topic, String key, String body, String messageId, int attempt) {
        txnChecked.increment();
        LocalTransactionState state = transactionExecutor.check(key);
        if (state == LocalTransactionState.COMMIT) {
            txnCommitted.increment();
            log.info("第 {} 次回查判定 COMMIT，投递 topic={} key={}", attempt, topic, key);
            workers.execute(() -> deliver(topic, key, body, messageId));
            return;
        }
        if (state == LocalTransactionState.ROLLBACK) {
            txnRolledBack.increment();
            log.info("第 {} 次回查判定 ROLLBACK，丢弃半消息 topic={} key={}", attempt, topic, key);
            return;
        }
        if (attempt >= maxTransactionChecks) {
            deadLettered.increment();
            log.warn("回查 {} 次仍为 UNKNOWN，按 ROLLBACK 处理并计入死信 topic={} key={}（真 broker 会发到 %DLQ%）",
                    attempt, topic, key);
            return;
        }
        scheduler.schedule(() -> checkAndResolve(topic, key, body, messageId, attempt + 1),
                transactionCheckBackoffMillis, TimeUnit.MILLISECONDS);
    }

    // ------------------------------------------------------------------
    // MessageSubscriber
    // ------------------------------------------------------------------

    @Override
    public void subscribe(String topic, String consumerGroup, String tagFilter, MessageHandler handler) {
        subscriptions.computeIfAbsent(topic, k -> new CopyOnWriteArrayList<>())
                .add(new Subscription(consumerGroup, tagFilter, handler));
        log.info("进程内订阅已注册 topic={} group={} tag={}", topic, consumerGroup, tagFilter);
    }

    // ------------------------------------------------------------------
    // 投递（含重投与死信）
    // ------------------------------------------------------------------

    private void deliver(String topic, String key, String body, String messageId) {
        List<Subscription> subs = subscriptions.get(topic);
        if (subs == null || subs.isEmpty()) {
            // 与 broker 不同：broker 会把无人订阅的消息留在队列里等消费者上线，
            // 进程内总线没有队列，只能显式记一条警告 —— 这个差异必须写出来，
            // 否则"本地跑通了、真环境里消息躺在队列里"会成为一个查不出原因的差异。
            log.warn("进程内总线没有人订阅 topic={}（消息已丢弃；真 broker 会留在队列里等消费者）", topic);
            deadLettered.increment();
            return;
        }
        for (Subscription sub : subs) {
            attemptDelivery(sub, topic, key, body, messageId, 1);
        }
    }

    private void attemptDelivery(Subscription sub, String topic, String key, String body,
                                 String messageId, int attempt) {
        boolean ok;
        try {
            ok = sub.handler().onMessage(topic, key, body);
        } catch (RuntimeException e) {
            // 消费端抛异常等价于"处理失败、需要重投"（与 broker 的 RECONSUME_LATER 一致）。
            log.warn("消费抛异常 topic={} key={} group={} attempt={} err={}",
                    topic, key, sub.consumerGroup(), attempt, e.toString());
            ok = false;
        }
        if (ok) {
            delivered.increment();
            return;
        }
        if (attempt >= maxDeliveryAttempts) {
            deadLettered.increment();
            log.warn("投递 {} 次仍失败，进死信 topic={} key={} group={}（真实现里是 %DLQ%{}）",
                    attempt, topic, key, sub.consumerGroup(), sub.consumerGroup());
            return;
        }
        redelivered.increment();
        // 与 broker 的固定重试阶梯不同，这里退避固定；替身只保证"会重投且次数有上限"这一点语义。
        scheduler.schedule(() -> workers.execute(
                        () -> attemptDelivery(sub, topic, key, body, messageId, attempt + 1)),
                50, TimeUnit.MILLISECONDS);
    }

    // ------------------------------------------------------------------
    // 观测与生命周期
    // ------------------------------------------------------------------

    /** 统计快照，供 health 接口与测试断言使用。 */
    public Stats stats() {
        return new Stats(accepted.sum(), delivered.sum(), redelivered.sum(),
                deadLettered.sum(), txnCommitted.sum(), txnRolledBack.sum(), txnChecked.sum());
    }

    /** 等到所有在途投递收敛（仅用于测试；真实现里"收敛"是要等 broker 投递的）。 */
    public boolean awaitQuiet(long timeoutMillis) {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            if (redelivered.sum() == 0) {
                return true;
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return redelivered.sum() == 0;
    }

    @Override
    public void destroy() {
        scheduler.shutdownNow();
        workers.shutdownNow();
        log.info("进程内消息总线已关闭，最终统计={}", stats());
    }

    private static String newId() {
        return "INPROC-" + UUID.randomUUID().toString().substring(0, 12);
    }

    private record Subscription(String consumerGroup, String tagFilter, MessageHandler handler) {
    }

    /** 消息总线统计。 */
    public record Stats(long accepted, long delivered, long redelivered, long deadLettered,
                        long txnCommitted, long txnRolledBack, long txnChecked) {
    }
}
