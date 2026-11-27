package com.tradehub.domain.order;

import com.tradehub.common.exception.BizException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("OrderNoGenerator 订单号生成器（基因法）")
class OrderNoGeneratorTest {

    private static final ZoneId ZONE = ZoneOffset.UTC;

    /** 可手动拨动的时钟，用来构造"同一毫秒内连续发号"这种在真实时间下不可复现的场景。 */
    private static final class MutableClock extends Clock {

        private final AtomicLong millis;

        MutableClock(long startMillis) {
            this.millis = new AtomicLong(startMillis);
        }

        void advance(long ms) {
            millis.addAndGet(ms);
        }

        @Override
        public ZoneId getZone() {
            return ZONE;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis.get());
        }
    }

    private static MutableClock clockAt() {
        return new MutableClock(Instant.parse("2026-03-15T10:20:30.456Z").toEpochMilli());
    }

    private static final OrderNoGenerator.ShardSpec SPEC_4X4 = new OrderNoGenerator.ShardSpec(4, 4);

    @Nested
    @DisplayName("格式与前缀")
    class Format {

        @Test
        @DisplayName("定长 22 位纯数字，前缀就是时间戳")
        void format() {
            OrderNoGenerator gen = new OrderNoGenerator(SPEC_4X4, new OrderNoGenerator.LocalSequenceSupplier(), clockAt());
            String orderNo = gen.next("A");

            assertThat(orderNo).hasSize(OrderNoGenerator.LENGTH).hasSize(22);
            assertThat(orderNo).containsOnlyDigits();
            assertThat(OrderNoGenerator.timestampOf(orderNo)).isEqualTo("20260315102030456");
            assertThat(orderNo).startsWith("20260315102030456");
        }

        @Test
        @DisplayName("同毫秒内序列从 000 开始递增，3 位补零")
        void sequencePadding() {
            OrderNoGenerator gen = new OrderNoGenerator(SPEC_4X4, new OrderNoGenerator.LocalSequenceSupplier(), clockAt());
            String first = gen.next("A");
            String second = gen.next("A");

            assertThat(OrderNoGenerator.sequenceOf(first)).isZero();
            assertThat(OrderNoGenerator.sequenceOf(second)).isEqualTo(1);
            assertThat(first).endsWith("000");
            assertThat(second).endsWith("001");
        }
    }

    @Nested
    @DisplayName("分片基因")
    class ShardGene {

        @Test
        @DisplayName("userId \"A\" 的 hashCode 为 65，65 % 16 = 1，基因必须是 01")
        void geneIsDeterministic() {
            assertThat("A".hashCode()).isEqualTo(65);
            assertThat(OrderNoGenerator.shardGene("A", SPEC_4X4)).isEqualTo(1);

            OrderNoGenerator gen = new OrderNoGenerator(SPEC_4X4, new OrderNoGenerator.LocalSequenceSupplier(), clockAt());
            String orderNo = gen.next("A");

            assertThat(OrderNoGenerator.geneOf(orderNo)).isEqualTo(1);
            // 17~19 位是基因，2 位补零
            assertThat(orderNo.substring(17, 19)).isEqualTo("01");
        }

        @Test
        @DisplayName("同一 userId 永远落在同一分片，不同 userId 会被打散")
        void stableAndSpread() {
            Set<Integer> genes = new HashSet<>();
            for (int i = 0; i < 64; i++) {
                String userId = "user-" + i;
                int g1 = OrderNoGenerator.shardGene(userId, SPEC_4X4);
                int g2 = OrderNoGenerator.shardGene(userId, SPEC_4X4);
                assertThat(g1).as("同一 userId 必须稳定").isEqualTo(g2);
                assertThat(g1).isBetween(0, SPEC_4X4.shardCount() - 1);
                genes.add(g1);
            }
            assertThat(genes).as("64 个用户应覆盖到多个分片").hasSizeGreaterThan(8);
        }

        @Test
        @DisplayName("基因 -> 库下标 / 表下标，且能拼出物理表名")
        void locate() {
            OrderNoGenerator gen = new OrderNoGenerator(SPEC_4X4, new OrderNoGenerator.LocalSequenceSupplier(), clockAt());
            String orderNo = gen.next("A");

            OrderNoGenerator.ShardLocation loc = OrderNoGenerator.locate(orderNo, SPEC_4X4);
            assertThat(loc.dataSourceIndex()).isEqualTo(0);
            assertThat(loc.tableIndex()).isEqualTo(1);
            assertThat(loc.tableName("trade_order")).isEqualTo("trade_order_0_1");
        }

        @Test
        @DisplayName("基因越界（分片数被改小过）必须显式报错，不能猜一个位置")
        void geneOutOfRangeRejected() {
            String orderNo = "20260315102030456" + "99" + "001";
            assertThatThrownBy(() -> OrderNoGenerator.locate(orderNo, SPEC_4X4))
                    .isInstanceOf(BizException.class)
                    .hasMessageContaining("超出当前分片总数");
        }

        @Test
        @DisplayName("基因只有 2 位，分片总数超过 100 直接拒绝构造")
        void shardCountUpperBound() {
            assertThatThrownBy(() -> new OrderNoGenerator.ShardSpec(11, 10))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("不能超过 100");
            assertThat(new OrderNoGenerator.ShardSpec(10, 10).shardCount()).isEqualTo(100);
        }
    }

    @Nested
    @DisplayName("唯一性与有序性")
    class UniquenessAndOrder {

        @Test
        @DisplayName("同一毫秒内连发 1000 个订单号，零重复")
        void uniqueWithinSameMillisecond() {
            OrderNoGenerator gen = new OrderNoGenerator(SPEC_4X4, new OrderNoGenerator.LocalSequenceSupplier(), clockAt());
            Set<String> seen = new HashSet<>();
            for (int i = 0; i <= OrderNoGenerator.MAX_SEQUENCE; i++) {
                assertThat(seen.add(gen.next("A"))).as("第 %d 个订单号重复", i).isTrue();
            }
            assertThat(seen).hasSize(1000);
        }

        @Test
        @DisplayName("跨毫秒发 5000 个订单号，零重复且时间戳前缀字典序单调不减")
        void uniqueAndMonotonicAcrossMillis() {
            MutableClock clock = clockAt();
            OrderNoGenerator gen = new OrderNoGenerator(SPEC_4X4, new OrderNoGenerator.LocalSequenceSupplier(), clock);

            Set<String> seen = new HashSet<>();
            String prevTimestamp = null;
            for (int i = 0; i < 5000; i++) {
                if (i % 500 == 0) {
                    clock.advance(1);
                }
                String orderNo = gen.next("user-" + (i % 7));
                assertThat(seen.add(orderNo)).isTrue();

                String timestamp = OrderNoGenerator.timestampOf(orderNo);
                if (prevTimestamp != null) {
                    // 断言的是"毫秒粒度上字典序 == 时间序"，不是整串严格递增。
                    // 同一毫秒内 gene 位排在 seq 位之前，用户不同则 gene 不同，
                    // 整串顺序会被 gene 主导 —— 但那属于同一毫秒，时间语义不受影响。
                    assertThat(timestamp)
                            .as("订单号的 17 位时间戳前缀必须单调不减")
                            .isGreaterThanOrEqualTo(prevTimestamp);
                }
                prevTimestamp = timestamp;
            }
            assertThat(seen).hasSize(5000);
        }

        @Test
        @DisplayName("同一用户连续发号：整串字典序严格递增（时间戳进位与序列递增共同保证）")
        void strictlyIncreasingForSameUser() {
            MutableClock clock = clockAt();
            OrderNoGenerator gen = new OrderNoGenerator(SPEC_4X4, new OrderNoGenerator.LocalSequenceSupplier(), clock);

            String previous = null;
            for (int i = 0; i < 1500; i++) {
                if (i % 700 == 0) {
                    clock.advance(1);
                }
                String orderNo = gen.next("user-fixed");
                if (previous != null) {
                    // 同一用户 => 基因位相同 => 比较实际落在 (时间戳, 序列) 上，必须严格变大。
                    // 这就是"订单号可以直接当排序键"的成立条件。
                    assertThat(orderNo)
                            .as("同一用户的订单号必须严格递增")
                            .isGreaterThan(previous);
                }
                previous = orderNo;
            }
        }

        @Test
        @DisplayName("乱序到达的毫秒绝不重发号位：序列号在同一毫秒内绝不重复（2026-09-28 压测缺陷回归）")
        void seatNeverRepeatsWhenMillisArriveOutOfOrder() {
            OrderNoGenerator.LocalSequenceSupplier supplier = new OrderNoGenerator.LocalSequenceSupplier();
            // 这就是压测里发生的事：调用方在锁外读时钟，于是到达顺序可以乱序、可以回退。
            // 旧实现用 `lastMilli != epochMilli` 判"换毫秒"，遇到 100 之后又收到 100，
            // 就把该毫秒的序列号清零重发 —— (100, 0) 被发了两次，订单号跟着重复。
            long[] arrivals = {100L, 100L, 101L, 100L, 101L, 99L, 102L, 102L, 100L, 103L, 101L};

            Set<String> seats = new HashSet<>();
            for (long ms : arrivals) {
                OrderNoGenerator.Seat seat = supplier.next(ms);
                assertThat(seats.add(seat.epochMilli() + "/" + seat.sequence()))
                        .as("入参毫秒 %d 时重复发放了号位 %s", ms, seat)
                        .isTrue();
            }
            assertThat(seats).hasSize(arrivals.length);
        }

        @Test
        @DisplayName("时钟回拨不产生重复号：时间戳跟随已生效毫秒，不回退")
        void clockRollbackDoesNotReissue() {
            MutableClock clock = clockAt();
            OrderNoGenerator gen = new OrderNoGenerator(SPEC_4X4,
                    new OrderNoGenerator.LocalSequenceSupplier(), clock);
            Set<String> seen = new HashSet<>();

            for (int i = 0; i < 10; i++) {
                assertThat(seen.add(gen.next("A"))).isTrue();
            }
            clock.advance(5);
            for (int i = 0; i < 10; i++) {
                assertThat(seen.add(gen.next("A"))).isTrue();
            }
            clock.advance(-3);   // 时钟回拨：NTP 校时、虚拟机迁移都会造成
            for (int i = 0; i < 10; i++) {
                assertThat(seen.add(gen.next("A"))).as("时钟回拨后重发了订单号").isTrue();
            }
            assertThat(seen).hasSize(30);
        }

        @Test
        @DisplayName("并发发号：8 线程 × 400 个，同一用户零重复（读表锁外是缺陷的全部来源）")
        void noDuplicatesUnderConcurrency() throws Exception {
            MutableClock clock = clockAt();
            OrderNoGenerator gen = new OrderNoGenerator(SPEC_4X4,
                    new OrderNoGenerator.LocalSequenceSupplier(), clock);
            int threads = 8;
            int perThread = 400;
            Set<String> seen = ConcurrentHashMap.newKeySet();
            CountDownLatch ready = new CountDownLatch(threads);
            CountDownLatch go = new CountDownLatch(1);
            List<Thread> workers = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                Thread worker = new Thread(() -> {
                    ready.countDown();
                    try {
                        go.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    for (int i = 0; i < perThread; i++) {
                        // 固定用户 => 基因位恒定 => 订单号重复当且仅当号位重复，
                        // 这让本用例只考察发号本身，不被分片基因的取值分布干扰。
                        seen.add(gen.next("user-fixed"));
                        if (i % 40 == 0) {
                            // 持续推动时钟，制造"读到旧毫秒、迟到才进锁"的窗口 —— 正是缺陷触发条件。
                            clock.advance(1);
                        }
                    }
                }, "order-no-" + t);
                workers.add(worker);
                worker.start();
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            for (Thread worker : workers) {
                worker.join(30_000);
                assertThat(worker.isAlive()).as("发号线程未在 30s 内结束").isFalse();
            }
            assertThat(seen).hasSize(threads * perThread);
        }

        @Test
        @DisplayName("本毫秒序列耗尽时抛可重试异常，绝不回绕产生重复号")
        void sequenceExhaustedIsRetryable() {
            OrderNoGenerator gen = new OrderNoGenerator(SPEC_4X4, new OrderNoGenerator.LocalSequenceSupplier(), clockAt());
            for (int i = 0; i <= OrderNoGenerator.MAX_SEQUENCE; i++) {
                gen.next("A");
            }
            assertThatThrownBy(() -> gen.next("A"))
                    .isInstanceOf(BizException.class)
                    .satisfies(e -> {
                        BizException be = (BizException) e;
                        assertThat(be.getCode()).isEqualTo("B0101");
                        // 上游凭 retryable 决定是否重投，而不是靠 catch 具体异常类型去猜
                        assertThat(be.isRetryable()).isTrue();
                    });
        }
    }

    @Nested
    @DisplayName("入参与非法订单号")
    class Validation {

        @Test
        @DisplayName("userId 为空直接拒绝：算不出基因就等于查不到分片")
        void blankUserId() {
            OrderNoGenerator gen = new OrderNoGenerator(SPEC_4X4, new OrderNoGenerator.LocalSequenceSupplier(), clockAt());
            assertThatThrownBy(() -> gen.next("  ")).isInstanceOf(BizException.class);
            assertThatThrownBy(() -> gen.next(null)).isInstanceOf(BizException.class);
        }

        @Test
        @DisplayName("长度不对或含非数字的订单号一律拒绝")
        void malformedOrderNo() {
            assertThatThrownBy(() -> OrderNoGenerator.geneOf("123")).isInstanceOf(BizException.class);
            assertThatThrownBy(() -> OrderNoGenerator.geneOf(null)).isInstanceOf(BizException.class);
            assertThatThrownBy(() -> OrderNoGenerator.geneOf("20260315102030456" + "0A" + "001"))
                    .isInstanceOf(BizException.class)
                    .hasMessageContaining("纯数字");
        }
    }
}
