package com.tradehub.app.mq.inprocess;

import com.tradehub.domain.mq.DelayLevel;
import com.tradehub.domain.mq.LocalTransactionExecutor;
import com.tradehub.domain.mq.LocalTransactionState;
import com.tradehub.domain.mq.SendReceipt;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 进程内消息总线的语义测试。
 *
 * <h2>这个类在测什么（以及不测什么）</h2>
 * 测的是<b>业务编排所依赖的那几条 MQ 语义</b>，而不是 RocketMQ 本身：
 * 延迟是否真的延迟、失败是否重投、重投是否有上限、事务消息的三个分支
 * （COMMIT / ROLLBACK / UNKNOWN→回查）是否各自走对。
 *
 * <p>不测：消息真的落盘、broker 重启后消息还在、多副本 offset 一致。
 * 那些只能在真 broker 上验（见联调报告）。这里的价值是让上述语义在
 * <b>每次 {@code clean test}</b> 里都被跑一遍，而不是只在起 broker 的那一次。
 *
 * <h2>为什么坚持用轮询等待而不是 {@code Thread.sleep(固定时长)}</h2>
 * 固定 sleep 有两个毛病：短了会偶发失败（CI 上最常见的那种"重跑就好了"），
 * 长了会拖慢每一次构建。轮询 + 超时是"至少等了这么久"的下界语义，
 * 只要求"最终会满足"，不假设机器有多快 —— 与 {@code java-maven-offline-verify}
 * 技能里那条"能容忍至多 N 毫秒、但不能容忍至少 N 毫秒"的教训正好相反，
 * 这里我们<b>只</b>依赖"至少"。
 */
class InProcessMessageBusTest {

    private static final String TOPIC = "ORDER_CREATE_TOPIC";

    /** 可配置行为的本地事务执行器替身。 */
    private static class StubTxExecutor implements LocalTransactionExecutor {
        volatile LocalTransactionState first = LocalTransactionState.COMMIT;
        volatile LocalTransactionState checkResult = LocalTransactionState.COMMIT;
        final AtomicInteger checkCalls = new AtomicInteger();

        @Override
        public LocalTransactionState execute(Object arg) {
            return first;
        }

        @Override
        public LocalTransactionState check(String bizKey) {
            checkCalls.incrementAndGet();
            return checkResult;
        }
    }

    private StubTxExecutor tx;
    private InProcessMessageBus bus;
    private final List<String> received = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() {
        tx = new StubTxExecutor();
        // 回查退避取 30ms：测试里要观察"回查后才投递"，但不能真的等 broker 的默认间隔。
        bus = new InProcessMessageBus(tx, 3, 30L, 3);
        received.clear();
        bus.subscribe(TOPIC, "order-consumer", "*", (t, k, b) -> {
            received.add(k);
            return true;
        });
    }

    @AfterEach
    void tearDown() {
        bus.destroy();
    }

    // ------------------------------------------------------------------

    @Nested
    @DisplayName("普通消息")
    class Plain {

        @Test
        @DisplayName("投递被受理并最终送达订阅者")
        void deliveredToSubscriber() {
            SendReceipt receipt = bus.send(TOPIC, "ORD-1", "{\"id\":\"ORD-1\"}");
            assertThat(receipt.accepted()).isTrue();
            assertThat(receipt.messageId()).isNotBlank();

            assertThat(awaitUntil(() -> received.contains("ORD-1"), 3000))
                    .as("普通消息应当在超时前送达订阅者").isTrue();
        }

        @Test
        @DisplayName("无人订阅时计入死信而不是静默丢弃")
        void noSubscriberCountsAsDeadLetter() {
            long before = bus.stats().deadLettered();
            bus.send("NOBODY_LISTENS", "ORD-2", "{}");

            assertThat(awaitUntil(() -> bus.stats().deadLettered() > before, 3000))
                    .as("真 broker 会把消息留在队列里等消费者；进程内总线没有队列，"
                            + "必须显式计入死信，否则'消息发了但没人收'会被静默吞掉").isTrue();
        }
    }

    @Nested
    @DisplayName("延迟消息")
    class Delayed {

        @Test
        @DisplayName("10s 档不会立刻投递（反向断言，防止替身退化成'立即投递'）")
        void doesNotDeliverImmediately() throws InterruptedException {
            bus.sendDelay(TOPIC, "ORD-LATE", "{}", DelayLevel.SECONDS_10);

            // 1.5s 远小于 10s；这条断言的作用是钉住"延迟真的生效"。
            Thread.sleep(1500);
            assertThat(received)
                    .as("选了 %s 档却在 1.5s 内就投递了，说明延迟语义没有生效",
                            DelayLevel.describe(DelayLevel.SECONDS_10))
                    .doesNotContain("ORD-LATE");
        }

        @Test
        @DisplayName("1s 档最终会投递（正向断言）")
        void deliversAfterDelay() {
            bus.sendDelay(TOPIC, "ORD-TIMEOUT", "{}", DelayLevel.SECONDS_1);

            assertThat(awaitUntil(() -> received.contains("ORD-TIMEOUT"), 5000))
                    .as("1s 档应当在 5s 内投递").isTrue();
        }

        @Test
        @DisplayName("档位越界直接拒绝，且不会退化成 1 秒后投递")
        void rejectsOutOfRangeLevel() {
            SendReceipt receipt = bus.sendDelay(TOPIC, "ORD-BAD", "{}", 99);

            assertThat(receipt.accepted()).isFalse();
            assertThat(receipt.detail()).contains("1..18");
            assertThat(received).doesNotContain("ORD-BAD");
        }
    }

    @Nested
    @DisplayName("重投与死信")
    class Retry {

        @Test
        @DisplayName("消费失败会重投，达到上限后进死信")
        void retriesThenDeadLetters() {
            AtomicInteger attempts = new AtomicInteger();
            bus.subscribe("FLAKY_TOPIC", "flaky-consumer", "*", (t, k, b) -> {
                attempts.incrementAndGet();
                return false;   // 永远失败
            });

            bus.send("FLAKY_TOPIC", "ORD-FLAKY", "{}");

            assertThat(awaitUntil(() -> bus.stats().deadLettered() > 0, 5000))
                    .as("连续失败的消息最终必须进死信").isTrue();
            assertThat(attempts.get())
                    .as("重投次数应当等于配置的上限 3，而不是无限重试").isEqualTo(3);
        }

        @Test
        @DisplayName("消费抛异常等价于失败（与 broker 的 RECONSUME_LATER 一致）")
        void exceptionMeansReconsume() {
            bus.subscribe("THROW_TOPIC", "throw-consumer", "*", (t, k, b) -> {
                throw new IllegalStateException("下游炸了");
            });

            bus.send("THROW_TOPIC", "ORD-THROW", "{}");

            assertThat(awaitUntil(() -> bus.stats().deadLettered() > 0, 5000)).isTrue();
        }
    }

    @Nested
    @DisplayName("事务消息")
    class Transactional {

        @Test
        @DisplayName("COMMIT：本地事务成功后才投递")
        void commitDelivers() {
            tx.first = LocalTransactionState.COMMIT;
            SendReceipt receipt = bus.sendInTransaction(TOPIC, "ORD-TX-OK", "{}", "arg");

            assertThat(receipt.accepted()).isTrue();
            assertThat(awaitUntil(() -> received.contains("ORD-TX-OK"), 3000)).isTrue();
            assertThat(bus.stats().txnCommitted()).isEqualTo(1);
            assertThat(bus.stats().txnChecked()).isZero();
        }

        @Test
        @DisplayName("ROLLBACK：消费者永远看不到这条消息")
        void rollbackNeverDelivers() throws InterruptedException {
            tx.first = LocalTransactionState.ROLLBACK;
            SendReceipt receipt = bus.sendInTransaction(TOPIC, "ORD-TX-NO", "{}", "arg");

            assertThat(receipt.accepted())
                    .as("回滚不是'投递失败'，而是一次成功的裁决；回执应当说明半消息已被丢弃")
                    .isFalse();
            Thread.sleep(300);
            assertThat(received).doesNotContain("ORD-TX-NO");
            assertThat(bus.stats().txnRolledBack()).isEqualTo(1);
        }

        @Test
        @DisplayName("UNKNOWN → 回查判 COMMIT 后才投递（最容易写错的一条分支）")
        void unknownThenCheckCommit() {
            tx.first = LocalTransactionState.UNKNOWN;
            tx.checkResult = LocalTransactionState.COMMIT;

            // 记录"投递发生的那一刻，回查是否已经调用过"。
            // ⚠️ 这里刻意<b>不</b>写成"紧接着断言还没投递"：
            // 回查退避是 30ms，而两条语句之间的耗时（类加载、AssertJ 首次初始化、
            // GC 抖动）完全可能超过 30ms —— 那样写出来的是一条墙钟假设，
            // 在快机器上恒绿、在慢机器上偶发红，而它想表达的语义其实与时间无关：
            // "投递必须发生在回查之后"。所以我们断言的是先后关系，不是时间间隔。
            java.util.concurrent.atomic.AtomicBoolean checkRanBeforeDelivery =
                    new java.util.concurrent.atomic.AtomicBoolean(false);
            bus.subscribe("TX_UNKNOWN_TOPIC", "tx-unknown-consumer", "*", (t, k, b) -> {
                checkRanBeforeDelivery.set(tx.checkCalls.get() > 0);
                received.add(k);
                return true;
            });

            SendReceipt receipt = bus.sendInTransaction("TX_UNKNOWN_TOPIC", "ORD-TX-UNKNOWN", "{}", "arg");

            assertThat(receipt.accepted())
                    .as("状态未知不是失败：半消息既没投递也没丢弃，回执应当说明在等回查")
                    .isTrue();
            assertThat(receipt.detail()).contains("回查");

            assertThat(awaitUntil(() -> received.contains("ORD-TX-UNKNOWN"), 5000))
                    .as("回查判定 COMMIT 后应当投递").isTrue();
            assertThat(checkRanBeforeDelivery)
                    .as("投递必须发生在回查之后：先投递等于把'不知道'当成'成功'")
                    .isTrue();
            assertThat(tx.checkCalls.get()).isEqualTo(1);
            assertThat(bus.stats().txnChecked()).isEqualTo(1);
        }

        @Test
        @DisplayName("UNKNOWN → 回查判 ROLLBACK 则不投递")
        void unknownThenCheckRollback() {
            tx.first = LocalTransactionState.UNKNOWN;
            tx.checkResult = LocalTransactionState.ROLLBACK;

            bus.sendInTransaction(TOPIC, "ORD-TX-UNK-NO", "{}", "arg");

            assertThat(awaitUntil(() -> tx.checkCalls.get() >= 1, 3000)).isTrue();
            assertThat(awaitUntil(() -> bus.stats().txnRolledBack() >= 1, 3000)).isTrue();
            assertThat(received).doesNotContain("ORD-TX-UNK-NO");
        }

        @Test
        @DisplayName("回查次数用尽仍 UNKNOWN → 进死信，绝不当成 COMMIT")
        void unknownExhaustsChecks() {
            tx.first = LocalTransactionState.UNKNOWN;
            tx.checkResult = LocalTransactionState.UNKNOWN;   // 永远查不出来

            bus.sendInTransaction(TOPIC, "ORD-TX-STUCK", "{}", "arg");

            assertThat(awaitUntil(() -> bus.stats().deadLettered() > 0, 6000))
                    .as("永远查不出的半消息必须落到死信，让人能查到").isTrue();
            assertThat(tx.checkCalls.get())
                    .as("回查次数应当等于配置上限 3").isEqualTo(3);
            assertThat(received).doesNotContain("ORD-TX-STUCK");
        }

        @Test
        @DisplayName("没有本地事务执行器时，事务消息被显式拒绝而不是降级成普通消息")
        void rejectedWhenNoExecutor() {
            InProcessMessageBus bare = new InProcessMessageBus(null, 3, 30L, 3);
            try {
                SendReceipt receipt = bare.sendInTransaction(TOPIC, "ORD-NO-TX", "{}", "arg");
                assertThat(receipt.accepted()).isFalse();
                assertThat(receipt.detail()).contains("事务消息");
                assertThat(received)
                        .as("静默降级成普通消息会让'我以为走了事务消息'与'实际不是'同时成立")
                        .doesNotContain("ORD-NO-TX");
            } finally {
                bare.destroy();
            }
        }
    }

    // ------------------------------------------------------------------

    /** 轮询直到条件成立；只依赖"最终会成立"，不假设机器速度。 */
    private static boolean awaitUntil(BooleanSupplier condition, long timeoutMillis) {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            try {
                Thread.sleep(15);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return condition.getAsBoolean();
    }
}
