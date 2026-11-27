package com.tradehub.domain.mq;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("LocalMessage：状态迁移规则（终态不可降级）")
class LocalMessageTest {

    private static final Instant T0 = Instant.parse("2026-09-28T00:00:00Z");
    private static final Instant T1 = T0.plusSeconds(60);

    private static LocalMessage delayed(int maxAttempts) {
        return LocalMessage.initial("msg-1", "ORDER_TIMEOUT", "SO-20260928-1",
                "{\"orderId\":\"SO-20260928-1\"}", DelayLevel.MINUTES_30, maxAttempts, T0);
    }

    private static LocalMessage immediate(int maxAttempts) {
        return LocalMessage.initial("msg-2", "ORDER_CREATED", "SO-20260928-2",
                "{\"orderId\":\"SO-20260928-2\"}", LocalMessage.NO_DELAY, maxAttempts, T0);
    }

    @Nested
    @DisplayName("初始记录")
    class Initial {

        @Test
        @DisplayName("入表即待投递：state=INIT、尝试次数为 0、立刻到期")
        void startsAsDueInitWithZeroAttempts() {
            LocalMessage message = delayed(5);
            assertThat(message.state()).isEqualTo(LocalMessageState.INIT);
            assertThat(message.attempts()).isZero();
            assertThat(message.nextAttemptAt()).isEqualTo(T0);
            // 到期时刻等于入表时刻而不是"入表 + 业务延迟"：业务延迟由 delayLevel 表达、
            // 由 broker 执行；本地消息表上的时间只管「什么时候重试投递动作」。
            assertThat(message.nextAttemptAt()).isEqualTo(message.createdAt());
            assertThat(message.lastError()).isNull();
            assertThat(message.delayed()).isTrue();
        }

        @Test
        @DisplayName("delayLevel=0 表示普通消息（不是非法值）")
        void zeroDelayLevelMeansImmediate() {
            assertThat(immediate(5).delayed()).isFalse();
        }

        @Test
        @DisplayName("越界延迟档位被拒 —— 否则 broker 会静默按 1 秒处理")
        void rejectsOutOfRangeDelayLevel() {
            assertThatThrownBy(() -> LocalMessage.initial("m", "T", "K", "{}", 19, 5, T0))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("延迟档位");
        }
    }

    @Nested
    @DisplayName("受理成功后的去向：延迟消息直接终态，普通消息等确认")
    class Acceptance {

        @Test
        @DisplayName("延迟消息被受理即 CONFIRMED（延迟是 broker 的职责，中继等不到它的生效）")
        void delayedMessageIsConfirmedOnAcceptance() {
            LocalMessage after = delayed(5).acceptedByBroker(T0, T1);
            assertThat(after.state()).isEqualTo(LocalMessageState.CONFIRMED);
            assertThat(after.attempts()).isEqualTo(1);
            // 若这里错误地进了 SENT，中继会认为它没送达，于是每隔 5s 重投一次 ——
            // 把一条 30 分钟后才该关单的消息变成一串立刻关单的消息。
            assertThat(after.state()).isNotEqualTo(LocalMessageState.SENT);
        }

        @Test
        @DisplayName("普通消息被受理进 SENT，确认截止时刻写入 nextAttemptAt")
        void immediateMessageWaitsForConfirmation() {
            LocalMessage after = immediate(5).acceptedByBroker(T0, T1);
            assertThat(after.state()).isEqualTo(LocalMessageState.SENT);
            assertThat(after.attempts()).isEqualTo(1);
            assertThat(after.nextAttemptAt()).isEqualTo(T1);
        }

        @Test
        @DisplayName("普通消息不给确认截止时刻被拒（给了就没有任何时刻会重投它）")
        void immediateMessageRequiresConfirmDeadline() {
            assertThatThrownBy(() -> immediate(5).acceptedByBroker(T0, null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("确认截止时刻");
        }

        @Test
        @DisplayName("预算已空却仍发起投递：抛异常而不是静默多投一次")
        void refusesDeliveryBeyondBudget() {
            LocalMessage exhaustedButPending = new LocalMessage("m", "T", "K", "{}", LocalMessage.NO_DELAY,
                    LocalMessageState.INIT, 2, 2, T0, null, T0, T0);
            assertThatThrownBy(() -> exhaustedButPending.acceptedByBroker(T0, T1))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("预算已用尽");
        }
    }

    @Nested
    @DisplayName("投递失败：有预算就重修，没预算就判死")
    class Failure {

        @Test
        @DisplayName("有预算：状态保持原样（已交出去过这件事不因一次重投失败而撤销）、次数 +1")
        void rejectedKeepsStateAndCountsAttempt() {
            LocalMessage after = delayed(5).deliveryRejected(T0, T1, "broker 未受理：队列满");
            assertThat(after.state()).isEqualTo(LocalMessageState.INIT);
            assertThat(after.attempts()).isEqualTo(1);
            assertThat(after.nextAttemptAt()).isEqualTo(T1);
            assertThat(after.lastError()).isEqualTo("broker 未受理：队列满");
        }

        @Test
        @DisplayName("SENT 上重投失败仍留在 SENT（不退回 INIT）")
        void rejectedFromSentStaysSent() {
            LocalMessage sent = immediate(5).acceptedByBroker(T0, T1);
            LocalMessage after = sent.deliveryRejected(T1, T1.plusSeconds(10), "投递抛异常：连接被拒");
            assertThat(after.state()).isEqualTo(LocalMessageState.SENT);
            assertThat(after.attempts()).isEqualTo(2);
        }

        @Test
        @DisplayName("最后一次尝试失败必须判死，不许再排一次重投")
        void lastAttemptMustBeDeadLettered() {
            // attempts=2 / maxAttempts=3 → 本次是第 3 次，也是最后一次。
            LocalMessage lastChance = new LocalMessage("m", "T", "K", "{}", LocalMessage.NO_DELAY,
                    LocalMessageState.INIT, 2, 3, T0, null, T0, T0);
            assertThatThrownBy(() -> lastChance.deliveryRejected(T0, T1, "又失败了"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("最后一次尝试");
        }

        @Test
        @DisplayName("判死：状态 FAILED、原因写进 lastError（这是事后唯一的现场）")
        void failedCarriesTheReason() {
            LocalMessage after = immediate(1).deliveryFailed(T0, "消息体超过 broker 上限");
            assertThat(after.state()).isEqualTo(LocalMessageState.FAILED);
            assertThat(after.lastError()).isEqualTo("消息体超过 broker 上限");
            assertThat(after.state().terminal()).isTrue();
        }

        @Test
        @DisplayName("失败原因不能为空 —— 空原因的 FAILED 记录无法排障")
        void requiresFailureReason() {
            assertThatThrownBy(() -> immediate(5).deliveryFailed(T0, "  "))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("失败原因不能为空");
        }

        @Test
        @DisplayName("每失败一次都覆盖写最新现场（不是只记第一次）")
        void overwritesLastErrorEachTime() {
            LocalMessage first = delayed(5).deliveryRejected(T0, T1, "第一次：连接超时");
            LocalMessage second = first.deliveryRejected(T1, T1.plusSeconds(10), "第二次：队列满");
            assertThat(second.lastError()).isEqualTo("第二次：队列满");
        }
    }

    @Nested
    @DisplayName("下游确认")
    class Confirmation {

        @Test
        @DisplayName("SENT 上确认 → CONFIRMED")
        void sentCanBeConfirmed() {
            LocalMessage after = immediate(5).acceptedByBroker(T0, T1).confirmed(T1);
            assertThat(after.state()).isEqualTo(LocalMessageState.CONFIRMED);
            assertThat(after.updatedAt()).isEqualTo(T1);
        }

        @Test
        @DisplayName("重复确认幂等（确认也走网络，重发是常态）")
        void repeatedConfirmationIsIdempotent() {
            LocalMessage confirmed = immediate(5).acceptedByBroker(T0, T1).confirmed(T1);
            assertThat(confirmed.confirmed(T1.plusSeconds(1))).isSameAs(confirmed);
        }

        @Test
        @DisplayName("INIT 上确认抛异常（还没投出去的消息不可能被下游消费到）")
        void confirmingInitIsRejected() {
            assertThatThrownBy(() -> immediate(5).confirmed(T1))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("不能被下游确认");
        }

        @Test
        @DisplayName("FAILED 上确认被拒（判死的记录不该被悄悄改成已确认，宁可让人看一眼）")
        void confirmingFailedIsRejected() {
            LocalMessage failed = immediate(1).deliveryFailed(T0, "不可重试");
            assertThatThrownBy(() -> failed.confirmed(T1))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("不能被下游确认");
        }
    }

    @Nested
    @DisplayName("终态不可降级：到了终点，任何迁移都必须被挡住")
    class TerminalIsFrozen {

        @Test
        @DisplayName("CONFIRMED 不能被打回待投递（打回 = 制造一次重复投递 = 重复扣款）")
        void confirmedCannotGoBackToPending() {
            LocalMessage confirmed = delayed(5).acceptedByBroker(T0, T1);
            assertThatThrownBy(() -> confirmed.deliveryRejected(T1, T1, "假装又失败了"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("终态不可降级");
        }

        @Test
        @DisplayName("FAILED 不能被重新投入投递（否则运维刚处理完的告警会自己复活）")
        void failedCannotBeRevived() {
            LocalMessage failed = immediate(1).deliveryFailed(T0, "预算耗尽");
            assertThatThrownBy(() -> failed.acceptedByBroker(T1, T1))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("终态不可降级");
        }
    }

    @Nested
    @DisplayName("构造期校验：这些不变量对每个状态都成立")
    class Invariants {

        @Test
        @DisplayName("业务键不能为空（它就是消费端的幂等键）")
        void bizKeyIsMandatory() {
            assertThatThrownBy(() -> LocalMessage.initial("m", "T", "  ", "{}", 0, 5, T0))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("幂等键");
        }

        @Test
        @DisplayName("消息体不能为空（投递前必须已完成序列化）")
        void bodyIsMandatory() {
            assertThatThrownBy(() -> LocalMessage.initial("m", "T", "K", " ", 0, 5, T0))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("序列化");
        }

        @Test
        @DisplayName("尝试次数不得越出预算")
        void attemptsMustStayWithinBudget() {
            assertThatThrownBy(() -> new LocalMessage("m", "T", "K", "{}", 0,
                    LocalMessageState.INIT, 3, 2, T0, null, T0, T0))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("0..maxAttempts");
        }

        @Test
        @DisplayName("updatedAt 不得早于 createdAt")
        void updatedAtCannotPrecedeCreatedAt() {
            assertThatThrownBy(() -> new LocalMessage("m", "T", "K", "{}", 0,
                    LocalMessageState.INIT, 0, 2, T0, null, T1, T0))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("早于");
        }

        @Test
        @DisplayName("预算已空但仍待投递：exhausted 为真、nextAttemptNumber 为 0（正常路径造不出来的防御性判据）")
        void exhaustedIsTrueOnlyForManuallyBuiltRecord() {
            LocalMessage stall = new LocalMessage("m", "T", "K", "{}", LocalMessage.NO_DELAY,
                    LocalMessageState.INIT, 2, 2, T0, null, T0, T0);
            assertThat(stall.exhausted()).isTrue();
            assertThat(stall.nextAttemptNumber()).isZero();
        }

        @Test
        @DisplayName("预算判据只看已发生的尝试次数，且终态一律不算待投递")
        void exhaustedReflectsAttempts() {
            LocalMessage fresh = immediate(2);
            assertThat(fresh.exhausted()).isFalse();
            assertThat(fresh.nextAttemptNumber()).isEqualTo(1);

            LocalMessage onceTried = fresh.deliveryRejected(T0, T1, "第一次失败");
            assertThat(onceTried.attempts()).isEqualTo(1);
            // 1 < 2：还有一次机会，所以它仍然是可投递的。
            assertThat(onceTried.exhausted()).isFalse();
            assertThat(onceTried.nextAttemptNumber()).isEqualTo(2);

            // exhausted 问的是「还能不能投」，终态已经不属于这一类，一律为 false。
            assertThat(onceTried.deliveryFailed(T1, "判死").exhausted()).isFalse();
        }
    }
}
