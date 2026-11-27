package com.tradehub.app.mq.local;

import com.tradehub.app.storage.InMemoryLocalMessageStore;
import com.tradehub.domain.mq.DelayLevel;
import com.tradehub.domain.mq.LocalMessage;
import com.tradehub.domain.mq.LocalMessageState;
import com.tradehub.domain.mq.MessagePublisher;
import com.tradehub.domain.mq.RetryPolicy;
import com.tradehub.domain.mq.SendReceipt;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("LocalMessageRelay：投递、退避重投、判死")
class LocalMessageRelayTest {

    private static final String TOPIC = "ORDER_TIMEOUT";
    private static final Instant T0 = Instant.parse("2026-09-28T00:00:00Z");
    private static final Duration BACKOFF = Duration.ofSeconds(5);
    private static final int MAX_ATTEMPTS = 3;

    private InMemoryLocalMessageStore store;
    private FakePublisher publisher;
    private MutableClock clock;
    private LocalMessageRelay relay;

    @BeforeEach
    void setUp() {
        store = new InMemoryLocalMessageStore(Clock.fixed(T0, ZoneOffset.UTC));
        publisher = new FakePublisher();
        clock = new MutableClock(T0);
        // 固定间隔、3 次预算：退避与上限都取成可精确断言的整数。
        RetryPolicy policy = new RetryPolicy(MAX_ATTEMPTS, BACKOFF, BACKOFF, 1.0d);
        relay = new LocalMessageRelay(store, publisher, policy, clock, 200);
    }

    private LocalMessage enqueueDelayed(String messageId, String bizKey) {
        return store.enqueue(LocalMessage.initial(messageId, TOPIC, bizKey, "body-" + bizKey,
                DelayLevel.MINUTES_30, MAX_ATTEMPTS, clock.instant()));
    }

    private LocalMessage enqueueImmediate(String messageId, String bizKey) {
        return store.enqueue(LocalMessage.initial(messageId, TOPIC, bizKey, "body-" + bizKey,
                LocalMessage.NO_DELAY, MAX_ATTEMPTS, clock.instant()));
    }

    @Nested
    @DisplayName("投递成功：延迟消息进终态，普通消息等确认")
    class Success {

        @Test
        @DisplayName("延迟消息被受理 → CONFIRMED，并如实按延迟档位发出（不是普通 send）")
        void delayedGoesStraightToConfirmed() {
            enqueueDelayed("msg-1", "SO-1");

            LocalMessageRelay.SweepResult result = relay.sweep();

            assertThat(result.delivered()).isEqualTo(1);
            assertThat(result.retried()).isZero();
            assertThat(relay.stats().delivered()).isEqualTo(1);

            LocalMessage after = store.find("msg-1").orElseThrow();
            assertThat(after.state()).isEqualTo(LocalMessageState.CONFIRMED);
            assertThat(after.attempts()).isEqualTo(1);
            // 若这里错调了 send()，延迟会变成"立刻投递" —— 关单消息 30 分钟后才该生效，
            // 而这两种实现在回执上都是 accepted，光看结果分不出来，所以必须断言调用面。
            assertThat(publisher.delayLevels).containsExactly(DelayLevel.MINUTES_30);
        }

        @Test
        @DisplayName("普通消息被受理 → SENT，并把确认截止时刻写进下一次到期时间")
        void immediateWaitsForConfirmation() {
            enqueueImmediate("msg-1", "SO-1");

            relay.sweep();

            LocalMessage after = store.find("msg-1").orElseThrow();
            assertThat(after.state()).isEqualTo(LocalMessageState.SENT);
            assertThat(after.nextAttemptAt()).isEqualTo(T0.plus(BACKOFF));
            assertThat(publisher.delayLevels).isEmpty();
        }
    }

    @Nested
    @DisplayName("投递失败：被拒与抛异常走同一条退避时间线")
    class FailurePaths {

        @Test
        @DisplayName("broker 未受理 → 留在 INIT、次数 +1、按退避排下一次，并记下原因")
        void rejectedIsRescheduled() {
            enqueueDelayed("msg-1", "SO-1");
            publisher.accept = false;

            LocalMessageRelay.SweepResult result = relay.sweep();

            assertThat(result.retried()).isEqualTo(1);
            LocalMessage after = store.find("msg-1").orElseThrow();
            assertThat(after.state()).isEqualTo(LocalMessageState.INIT);
            assertThat(after.attempts()).isEqualTo(1);
            assertThat(after.nextAttemptAt()).isEqualTo(T0.plus(BACKOFF));
            assertThat(after.lastError()).contains("未受理");
        }

        @Test
        @DisplayName("投递抛异常 → 与「未受理」同样处置（异常不能吞掉，也不能带崩整批）")
        void thrownIsRescheduledToo() {
            enqueueDelayed("msg-1", "SO-1");
            publisher.boom = true;

            assertThat(relay.sweep().retried()).isEqualTo(1);

            LocalMessage after = store.find("msg-1").orElseThrow();
            assertThat(after.state()).isEqualTo(LocalMessageState.INIT);
            assertThat(after.attempts()).isEqualTo(1);
            assertThat(after.nextAttemptAt()).isEqualTo(T0.plus(BACKOFF));
            assertThat(after.lastError()).contains("抛异常").contains("IllegalStateException");
        }

        @Test
        @DisplayName("退避未到期不重投；到期后重投，且次数继续累加")
        void retriesOnlyAfterBackoffElapsed() {
            enqueueDelayed("msg-1", "SO-1");
            publisher.accept = false;

            relay.sweep(); // 第 1 次尝试失败
            assertThat(store.find("msg-1").orElseThrow().attempts()).isEqualTo(1);

            clock.advance(BACKOFF.minusSeconds(1));
            assertThat(relay.sweep().selected()).isZero();

            clock.advance(Duration.ofSeconds(1));
            assertThat(relay.sweep().retried()).isEqualTo(1);
            assertThat(store.find("msg-1").orElseThrow().attempts()).isEqualTo(2);
        }

        @Test
        @DisplayName("尝试次数正好等于预算：最后一次失败即判死，不再排重投")
        void exhaustsBudgetAndDeadLetters() {
            enqueueDelayed("msg-1", "SO-1");
            publisher.accept = false;

            relay.sweep();
            clock.advance(BACKOFF);
            relay.sweep();

            // 第 3 次是最后一次机会。
            clock.advance(BACKOFF);
            LocalMessageRelay.SweepResult last = relay.sweep();
            assertThat(last.deadLettered()).isEqualTo(1);

            LocalMessage after = store.find("msg-1").orElseThrow();
            assertThat(after.state()).isEqualTo(LocalMessageState.FAILED);
            assertThat(after.attempts()).isEqualTo(MAX_ATTEMPTS);
            assertThat(after.lastError()).contains("未受理");

            // 判死之后即使把时间推得很远也不会被再选中 —— 预算判决是终局的。
            clock.advance(Duration.ofHours(1));
            assertThat(relay.sweep().selected()).isZero();
            assertThat(relay.stats().deadLettered()).isEqualTo(1);
        }

        @Test
        @DisplayName("判死只发生在预算耗尽那一刻，不是每轮都报")
        void deadLetterIsCountedOnce() {
            enqueueDelayed("msg-1", "SO-1");
            publisher.accept = false;

            for (int i = 0; i < MAX_ATTEMPTS; i++) {
                relay.sweep();
                clock.advance(BACKOFF);
            }
            assertThat(relay.stats().deadLettered()).isEqualTo(1);
            assertThat(relay.stats().retried()).isEqualTo(MAX_ATTEMPTS - 1);
        }
    }

    @Nested
    @DisplayName("批内隔离：一条坏消息不能拖住整批")
    class BatchIsolation {

        @Test
        @DisplayName("A 抛异常、B 照常投出（上抛会让后面所有消息永远投不出去）")
        void oneBadMessageDoesNotBlockTheRest() {
            enqueueDelayed("msg-a", "SO-A");
            enqueueDelayed("msg-b", "SO-B");
            publisher.boomKeys.add("SO-A");

            LocalMessageRelay.SweepResult result = relay.sweep();

            assertThat(result.retried()).isEqualTo(1);
            assertThat(result.delivered()).isEqualTo(1);
            assertThat(store.find("msg-b").orElseThrow().state()).isEqualTo(LocalMessageState.CONFIRMED);
            assertThat(store.find("msg-a").orElseThrow().state()).isEqualTo(LocalMessageState.INIT);
        }

        @Test
        @DisplayName("batchSize 限制单轮投递条数（积压时也不会占住线程）")
        void batchSizeBoundsOneSweep() {
            LocalMessageRelay small = new LocalMessageRelay(store, publisher,
                    new RetryPolicy(MAX_ATTEMPTS, BACKOFF, BACKOFF, 1.0d), clock, 2);
            enqueueDelayed("msg-a", "SO-A");
            enqueueDelayed("msg-b", "SO-B");
            enqueueDelayed("msg-c", "SO-C");

            assertThat(small.sweep().selected()).isEqualTo(2);
            assertThat(small.sweep().selected()).isEqualTo(1);
        }

        @Test
        @DisplayName("并发中继抢同一条：CAS 失败的一方记为跳过，而不是伪造一次成功")
        void losingTheCasIsSkipped() {
            enqueueDelayed("msg-1", "SO-1");
            // 模拟另一个中继在本轮投递期间把这条抢先判死了。
            publisher.onBeforeReturn = () -> {
                LocalMessage current = store.find("msg-1").orElseThrow();
                store.advance("msg-1", current.state(), current.deliveryFailed(T0, "另一个中继抢先判死"));
            };

            LocalMessageRelay.SweepResult result = relay.sweep();

            assertThat(result.delivered()).isZero();
            assertThat(result.skipped()).isEqualTo(1);
            assertThat(relay.stats().skipped()).isEqualTo(1);
            assertThat(relay.stats().delivered()).isZero();
            assertThat(store.find("msg-1").orElseThrow().state()).isEqualTo(LocalMessageState.FAILED);
        }
    }

    @Nested
    @DisplayName("单条投递入口（下单提交后立刻踢一脚用）")
    class SingleDelivery {

        @Test
        @DisplayName("记录不存在 → NOT_FOUND")
        void unknownMessage() {
            assertThat(relay.deliverOne("nobody")).isEqualTo(LocalMessageRelay.Outcome.NOT_FOUND);
        }

        @Test
        @DisplayName("还没到退避时间 → NOT_DUE，不发出去")
        void notYetDue() {
            LocalMessage pending = enqueueDelayed("msg-1", "SO-1")
                    .deliveryRejected(T0, T0.plus(BACKOFF), "先失败一次");
            store.advance("msg-1", LocalMessageState.INIT, pending);

            assertThat(relay.deliverOne("msg-1")).isEqualTo(LocalMessageRelay.Outcome.NOT_DUE);
            assertThat(publisher.keys).isEmpty();
        }

        @Test
        @DisplayName("到期 → 立刻投出，不等下一次扫描（否则「已排定」就退化成「最终会排定」）")
        void deliversImmediatelyWhenDue() {
            enqueueDelayed("msg-1", "SO-1");
            assertThat(relay.deliverOne("msg-1")).isEqualTo(LocalMessageRelay.Outcome.DELIVERED);
            assertThat(store.find("msg-1").orElseThrow().state()).isEqualTo(LocalMessageState.CONFIRMED);
            assertThat(relay.stats().kicked()).isEqualTo(1);
        }

        @Test
        @DisplayName("已到终点的记录 → 跳过，不重复投")
        void terminalRecordIsSkipped() {
            enqueueDelayed("msg-1", "SO-1");
            relay.deliverOne("msg-1");
            assertThat(relay.deliverOne("msg-1")).isEqualTo(LocalMessageRelay.Outcome.SKIPPED);
            assertThat(publisher.keys).hasSize(1);
        }
    }

    @Nested
    @DisplayName("装配期校验与统计自述")
    class Wiring {

        @Test
        @DisplayName("batchSize < 1 被拒")
        void rejectsBadBatchSize() {
            RetryPolicy policy = new RetryPolicy(3, BACKOFF, BACKOFF, 1.0d);
            assertThatThrownBy(() -> new LocalMessageRelay(store, publisher, policy, clock, 0))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("batchSize");
        }

        @Test
        @DisplayName("空转一轮不被当成投递：selected=0 且各项计数不动")
        void idleSweepCountsNothing() {
            LocalMessageRelay.SweepResult result = relay.sweep();
            assertThat(result.idle()).isTrue();
            assertThat(relay.stats().sweeps()).isEqualTo(1);
            assertThat(relay.stats().scanned()).isZero();
            assertThat(relay.stats().delivered()).isZero();
        }

        @Test
        @DisplayName("统计带上存量分布、批量与策略描述 —— 告警看的是存量，不是历史累计")
        void statsCarryTheBacklogAndThePolicy() {
            enqueueDelayed("msg-1", "SO-1");
            relay.sweep();

            LocalMessageRelay.RelayStats stats = relay.stats();
            assertThat(stats.byState()).containsEntry(LocalMessageState.CONFIRMED, 1L);
            assertThat(stats.batchSize()).isEqualTo(200);
            assertThat(stats.policy()).contains("maxAttempts=3").contains("无抖动");
            assertThat(stats.note()).contains("批内失败不中断整批");
        }

        @Test
        @DisplayName("中继永不发事务消息（那是下单链路的职责，越界即失败）")
        void relayNeverSendsTransactionalMessages() {
            assertThatThrownBy(() -> publisher.sendInTransaction("T", "K", "{}", new Object()))
                    .isInstanceOf(UnsupportedOperationException.class)
                    .hasMessageContaining("中继");
        }
    }

    /** 可注入的假投递器：只记录调用面，不碰网络。 */
    private static final class FakePublisher implements MessagePublisher {

        private final List<String> keys = new ArrayList<>();
        private final List<Integer> delayLevels = new ArrayList<>();
        private final Set<String> boomKeys = new HashSet<>();

        private boolean accept = true;
        private boolean boom = false;
        private Runnable onBeforeReturn;

        @Override
        public SendReceipt send(String topic, String key, String body) {
            return reply(key, null);
        }

        @Override
        public SendReceipt sendDelay(String topic, String key, String body, int delayLevel) {
            return reply(key, delayLevel);
        }

        @Override
        public SendReceipt sendInTransaction(String topic, String key, String body, Object arg) {
            throw new UnsupportedOperationException("中继永远不该发事务消息 —— 那是下单链路的东西");
        }

        private SendReceipt reply(String key, Integer delayLevel) {
            keys.add(key);
            if (delayLevel != null) {
                delayLevels.add(delayLevel);
            }
            if (onBeforeReturn != null) {
                onBeforeReturn.run();
            }
            if (boom || boomKeys.contains(key)) {
                throw new IllegalStateException("网络断了");
            }
            return accept ? SendReceipt.accepted("mid-" + key) : SendReceipt.rejected("broker 队列满");
        }
    }

    /** 可手动推进的时钟：退避时间线必须能被精确走到，而不是靠 sleep 去等。 */
    private static final class MutableClock extends Clock {

        private Instant now;

        private MutableClock(Instant start) {
            this.now = start;
        }

        private void advance(Duration duration) {
            this.now = this.now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
