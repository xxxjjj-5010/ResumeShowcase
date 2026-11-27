package com.tradehub.app.stock;

import com.tradehub.domain.stock.StockGate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 库存闸门（Redis Lua 预扣）的 <b>Java 侧契约</b>测试。
 *
 * <h2>这一层测得到什么、测不到什么（必须写清楚，否则会被当成"Lua 已验"）</h2>
 * <pre>
 *   测得到：脚本返回值 -> 裁决 的映射；异常降级；幂等分支的记账；计数器
 *   测不到：Lua 脚本本身在 Redis 里的原子语义（那需要一台真 Redis）
 * </pre>
 * Lua 那段是"判定 + 自增"必须在同一个脚本里才成立的东西，它只能由真实 Redis 证明。
 * 所以本类用桩替换 {@link StringRedisTemplate}，把<b>脚本的输出</b>当成输入，
 * 专门钉住"拿到这个返回值之后业务上应该怎么走"。
 *
 * <p>真实验证步骤见 {@code docs/VERIFY.md}：起 Redis 后加
 * {@code --tradehub.stock.gate-enabled=true} 打一轮并发下单，看
 * {@code /api/stock-gate/stats} 的 {@code rejected} 与超卖笔数。
 */
class RedisLuaStockGateTest {

    /**
     * 待发用的 Redis 模板桩。
     *
     * <p>只重写 {@code execute(script, keys, args)} —— 闸门<b>只走这一个入口</b>
     * （这一点是刻意的：脚本只有一条调用路径，才不会有"有的分支走 EVAL、有的分支走
     * 多次命令"这种只能在真 Redis 上暴露的原子性缺口）。
     */
    private static final class StubRedis extends StringRedisTemplate {

        private final Deque<Object> replies = new ArrayDeque<>();
        private RuntimeException failure;

        void willReply(Object reply) {
            replies.add(reply);
        }

        void willFail(RuntimeException e) {
            this.failure = e;
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
            if (failure != null) {
                throw failure;
            }
            return (T) replies.poll();
        }
    }

    private static RedisLuaStockGate gate(StubRedis redis) {
        return new RedisLuaStockGate(redis, "test:", Duration.ofHours(2));
    }

    @Nested
    @DisplayName("预扣裁决")
    class Reserve {

        @Test
        @DisplayName("脚本返回 1 → 放行，并带回剩余可售")
        void admitted() {
            StubRedis redis = new StubRedis();
            redis.willReply(List.of(1L, 97L));

            StockGate.Outcome outcome = gate(redis).reserve("O-1", "SKU-A", 3);

            assertThat(outcome.decision()).isEqualTo(StockGate.Decision.ADMITTED);
            assertThat(outcome.available()).isEqualTo(97);
            assertThat(outcome.admitted()).isTrue();
        }

        @Test
        @DisplayName("脚本返回 -1 → 拒绝（终局，不再进数据库）")
        void rejected() {
            StubRedis redis = new StubRedis();
            redis.willReply(List.of(-1L, 0L));

            StockGate.Outcome outcome = gate(redis).reserve("O-2", "SKU-A", 99);

            assertThat(outcome.decision()).isEqualTo(StockGate.Decision.REJECTED);
            assertThat(outcome.available()).isZero();
        }

        @Test
        @DisplayName("脚本返回 -2（未预热）→ 旁路，交数据库兜底")
        void notWarmed() {
            StubRedis redis = new StubRedis();
            redis.willReply(List.of(-2L, 0L));

            StockGate.Outcome outcome = gate(redis).reserve("O-3", "SKU-A", 1);

            assertThat(outcome.decision()).isEqualTo(StockGate.Decision.BYPASSED);
            // 旁路时可用量必须是"未知"(-1)，不能是 0 —— 0 是一个"确实卖完了"的真实结论。
            assertThat(outcome.available()).isEqualTo(-1);
        }

        @Test
        @DisplayName("脚本返回 2（本单已预扣过）→ 仍算放行，但说明是重复提交")
        void duplicateIsIdempotent() {
            StubRedis redis = new StubRedis();
            redis.willReply(List.of(2L, 50L));

            StockGate.Outcome outcome = gate(redis).reserve("O-4", "SKU-A", 1);

            assertThat(outcome.decision()).isEqualTo(StockGate.Decision.ADMITTED);
            assertThat(outcome.detail()).contains("重复");
        }

        @Test
        @DisplayName("数量非正时不碰 Redis，直接旁路（自增负数会凭空造出可售量）")
        void nonPositiveQuantityBypasses() {
            StubRedis redis = new StubRedis();

            StockGate.Outcome outcome = gate(redis).reserve("O-5", "SKU-A", 0);

            assertThat(outcome.decision()).isEqualTo(StockGate.Decision.BYPASSED);
            assertThat(outcome.detail()).contains("数量非正");
        }
    }

    @Nested
    @DisplayName("故障降级")
    class Degradation {

        @Test
        @DisplayName("Redis 抛异常 → 旁路而不是把下单打成 500")
        void redisFailureBypasses() {
            StubRedis redis = new StubRedis();
            redis.willFail(new IllegalStateException("connection refused"));

            RedisLuaStockGate gate = gate(redis);
            StockGate.Outcome outcome = gate.reserve("O-6", "SKU-A", 1);

            assertThat(outcome.decision()).isEqualTo(StockGate.Decision.BYPASSED);
            assertThat(gate.stats().errors()).isEqualTo(1);
            assertThat(gate.stats().bypassed()).isEqualTo(1);
        }

        @Test
        @DisplayName("脚本返回格式不对 → 旁路 + 记一次错误（契约被破坏，不是运行时波动）")
        void malformedReplyBypasses() {
            StubRedis redis = new StubRedis();
            redis.willReply(List.of(1L)); // 少一个元素

            RedisLuaStockGate gate = gate(redis);
            StockGate.Outcome outcome = gate.reserve("O-7", "SKU-A", 1);

            assertThat(outcome.decision()).isEqualTo(StockGate.Decision.BYPASSED);
            assertThat(gate.stats().errors()).isEqualTo(1);
        }

        @Test
        @DisplayName("撤销/归还/实扣失败都只记账，不向上抛")
        void settleFailuresAreSwallowed() {
            StubRedis redis = new StubRedis();
            redis.willFail(new IllegalStateException("boom"));

            RedisLuaStockGate gate = gate(redis);

            gate.undoReserve("O-8", "SKU-A", 1);
            gate.release("SKU-A", 1);
            gate.commit("SKU-A", 1);

            // undo=1、release=1、commit=1，共 3 次
            assertThat(gate.stats().errors()).isEqualTo(3);
        }
    }

    @Nested
    @DisplayName("计数与活动状态")
    class Observability {

        @Test
        @DisplayName("三种裁决各自计数，拒绝占比按 全部请求 计算")
        void counters() {
            StubRedis redis = new StubRedis();
            redis.willReply(List.of(1L, 9L));
            redis.willReply(List.of(-1L, 0L));
            redis.willReply(List.of(-2L, 0L));

            RedisLuaStockGate gate = gate(redis);
            gate.reserve("A", "SKU-A", 1);
            gate.reserve("B", "SKU-A", 9);
            gate.reserve("C", "SKU-A", 1);

            StockGate.Stats stats = gate.stats();
            assertThat(stats.admitted()).isEqualTo(1);
            assertThat(stats.rejected()).isEqualTo(1);
            assertThat(stats.bypassed()).isEqualTo(1);
            assertThat(stats.rejectRatio()).isCloseTo(1.0 / 3, org.assertj.core.data.Offset.offset(1e-9));
        }

        @Test
        @DisplayName("active() 为真：它与「闸门没开」的空实现必须能被区分开")
        void active() {
            assertThat(gate(new StubRedis()).active()).isTrue();
            assertThat(StockGate.noop().active()).isFalse();
        }

        @Test
        @DisplayName("空实现恒旁路，且不产生任何计数")
        void noopAlwaysBypasses() {
            StockGate noop = StockGate.noop();
            assertThat(noop.reserve("O", "SKU-A", 1).decision()).isEqualTo(StockGate.Decision.BYPASSED);
            assertThat(noop.stats().bypassed()).isZero();
            assertThat(noop.warm("SKU-A", 1, 0)).isFalse();
        }
    }
}
