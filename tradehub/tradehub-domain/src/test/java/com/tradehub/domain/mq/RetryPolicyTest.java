package com.tradehub.domain.mq;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("RetryPolicy：确定性退避 + 投递预算（无抖动）")
class RetryPolicyTest {

    private static final Instant T0 = Instant.parse("2026-09-28T00:00:00Z");

    @Nested
    @DisplayName("退避时间线")
    class Backoff {

        @Test
        @DisplayName("默认档：5s 起、2 倍增长")
        void defaultSequenceGrowsByTwo() {
            RetryPolicy policy = RetryPolicy.defaults();
            assertThat(policy.backoffAfter(1)).isEqualTo(Duration.ofSeconds(5));
            assertThat(policy.backoffAfter(2)).isEqualTo(Duration.ofSeconds(10));
            assertThat(policy.backoffAfter(3)).isEqualTo(Duration.ofSeconds(20));
            assertThat(policy.backoffAfter(4)).isEqualTo(Duration.ofSeconds(40));
        }

        @Test
        @DisplayName("在 maxBackoff 处封顶，且极大序号不会溢出成负数或 Infinity")
        void capsAtMaxAndNeverOverflows() {
            RetryPolicy policy = new RetryPolicy(60, Duration.ofSeconds(5), Duration.ofMinutes(5), 2.0d);
            assertThat(policy.backoffAfter(10)).isEqualTo(Duration.ofMinutes(5));
            // 若实现里用 Math.pow 算增长再取 min，这里会先溢出：2^999 变成 Infinity，
            // min 拿到的结果就不再是 maxBackoff。这一步就是为抓它而写的。
            assertThat(policy.backoffAfter(999)).isEqualTo(Duration.ofMinutes(5));
        }

        @Test
        @DisplayName("multiplier=1.0 表示固定间隔（退避不动）")
        void multiplierOfOneIsFixedInterval() {
            RetryPolicy policy = new RetryPolicy(5, Duration.ofSeconds(7), Duration.ofMinutes(5), 1.0d);
            assertThat(policy.backoffAfter(1)).isEqualTo(Duration.ofSeconds(7));
            assertThat(policy.backoffAfter(9)).isEqualTo(Duration.ofSeconds(7));
        }

        @Test
        @DisplayName("同一入参反复调用结果完全相同 —— 这就是「无抖动」的可执行定义")
        void isDeterministic() {
            RetryPolicy policy = RetryPolicy.defaults();
            Instant once = policy.nextAttemptAt(T0, 3);
            for (int i = 0; i < 50; i++) {
                assertThat(policy.nextAttemptAt(T0, 3)).isEqualTo(once);
            }
            assertThat(once).isEqualTo(T0.plusSeconds(20));
        }

        @Test
        @DisplayName("nextAttemptAt = 失败时刻 + 对应退避")
        void nextAttemptAtAddsBackoffToFailureInstant() {
            RetryPolicy policy = RetryPolicy.defaults();
            assertThat(policy.nextAttemptAt(T0, 1)).isEqualTo(T0.plusSeconds(5));
        }
    }

    @Nested
    @DisplayName("预算口径：maxAttempts 是「最多尝试几次」")
    class Budget {

        @Test
        @DisplayName("attempts 达到上限即为耗尽（不是超过才算）")
        void exhaustedAtExactlyMaxAttempts() {
            RetryPolicy policy = new RetryPolicy(3, Duration.ofSeconds(1), Duration.ofSeconds(4), 2.0d);
            assertThat(policy.exhausted(1)).isFalse();
            assertThat(policy.exhausted(2)).isFalse();
            // 差一错误最常见的落点：若这里写成 attempts > maxAttempts，
            // maxAttempts=3 就会真的投递 4 次，而日志上看不出任何异常。
            assertThat(policy.exhausted(3)).isTrue();
            assertThat(policy.exhausted(4)).isTrue();
        }
    }

    @Nested
    @DisplayName("入参校验：非法策略必须在装配期就炸掉")
    class Validation {

        @Test
        @DisplayName("maxAttempts < 1 被拒（否则会造出一条永不投递的消息）")
        void rejectsNonPositiveMaxAttempts() {
            assertThatThrownBy(() -> new RetryPolicy(0, Duration.ofSeconds(1), Duration.ofSeconds(2), 2.0d))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("maxAttempts");
        }

        @Test
        @DisplayName("退避时长必须为正")
        void rejectsNonPositiveInitialBackoff() {
            assertThatThrownBy(() -> new RetryPolicy(3, Duration.ZERO, Duration.ofSeconds(2), 2.0d))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("initialBackoff");
        }

        @Test
        @DisplayName("maxBackoff 不能小于 initialBackoff")
        void rejectsMaxSmallerThanInitial() {
            assertThatThrownBy(() -> new RetryPolicy(3, Duration.ofSeconds(5), Duration.ofSeconds(1), 2.0d))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("maxBackoff");
        }

        @Test
        @DisplayName("multiplier < 1 被拒（那是催促不是退避）")
        void rejectsShrinkingMultiplier() {
            assertThatThrownBy(() -> new RetryPolicy(3, Duration.ofSeconds(5), Duration.ofSeconds(60), 0.5d))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("multiplier");
        }

        @Test
        @DisplayName("backoffAfter 的序号从 1 开始")
        void rejectsZeroAttemptNumber() {
            RetryPolicy policy = RetryPolicy.defaults();
            assertThatThrownBy(() -> policy.backoffAfter(0))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("从 1 开始");
        }

        @Test
        @DisplayName("describe() 说清无抖动这一取舍，避免运维当成 bug")
        void describeExplainsTheNoJitterTradeoff() {
            assertThat(RetryPolicy.defaults().describe())
                    .contains("maxAttempts=5")
                    .contains("无抖动");
        }
    }
}
