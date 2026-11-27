package com.tradehub.app.order;

import com.tradehub.app.storage.InMemoryOrderRepository;
import com.tradehub.app.storage.InMemoryStockJournal;
import com.tradehub.app.storage.InMemoryStockRepository;
import com.tradehub.app.tx.InMemoryUnitOfWork;
import com.tradehub.domain.ledger.StockJournal;
import com.tradehub.domain.order.OrderEvent;
import com.tradehub.domain.order.OrderRecord;
import com.tradehub.domain.order.OrderRepository;
import com.tradehub.domain.order.OrderStatus;
import com.tradehub.domain.stock.StockGate;
import com.tradehub.domain.stock.StockRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 订单生命周期（支付 / 取消 / 发货 / 确认收货）的行为测试。
 *
 * <h2>本类要钉住的三条不变量</h2>
 * <ol>
 *   <li><b>支付 = 预扣转实扣</b>：{@code total} 与 {@code reserved} <b>同时</b>减。
 *       只减一个会让总量或可用量单边虚高，而两种偏差都不会报错。</li>
 *   <li><b>取消 = 只还 reserved</b>：{@code total} 不动。货还在，只是不再被这单占着。</li>
 *   <li><b>输掉 CAS 的请求不产生任何副作用</b>：这是超时关单与支付并发时最贵的一条 ——
 *       输家若"顺手"还了库存，就等于给一个已支付订单凭空加货。</li>
 * </ol>
 *
 * <h2>为什么库存断言要看 {@code total}/{@code reserved} 两个数</h2>
 * 只看"可售量"会漏掉"总量被悄悄改动"这一类错误：{@code total - reserved} 在
 * "总量与预扣都减了 1"和"两者都没动"之外还有别的组合，而它们只在两个数一起看时才分得开。
 */
class OrderLifecycleServiceTest {

    private static final String SKU = "SKU-T1";
    private static final String ORDER = "O-T1";
    private static final Instant NOW = Instant.parse("2026-11-27T00:00:00Z");

    private InMemoryOrderRepository orders;
    private InMemoryStockRepository stock;
    private InMemoryStockJournal journal;
    private RecordingGate gate;
    private OrderLifecycleService service;

    @BeforeEach
    void setUp() {
        orders = new InMemoryOrderRepository();
        stock = new InMemoryStockRepository();
        journal = new InMemoryStockJournal();
        gate = new RecordingGate();

        stock.seed(SKU, 10, 2);
        orders.insert(OrderRecord.created(ORDER, "u-1", SKU, 1, 9900L, NOW));

        service = new OrderLifecycleService(orders, stock, journal, gate,
                new InMemoryUnitOfWork(), null, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private void seedOrder(String orderId, OrderStatus status) {
        orders.insert(new OrderRecord(orderId, "u-1", SKU, 1, 9900L, status, NOW));
    }

    @Nested
    @DisplayName("支付：预扣转实扣")
    class Pay {

        @Test
        @DisplayName("CREATED → PAID，且 total 与 reserved 同时减 1")
        void commitsStock() {
            OrderLifecycleService.LifecycleReport report = service.apply(ORDER, OrderEvent.PAY_SUCCESS);

            assertThat(report.outcome()).isEqualTo(OrderLifecycleService.Outcome.APPLIED);
            assertThat(report.statusAfter()).isEqualTo(OrderStatus.PAID);
            assertThat(orders.find(ORDER).orElseThrow().status()).isEqualTo(OrderStatus.PAID);

            var after = stock.find(SKU).orElseThrow();
            assertThat(after.total()).isEqualTo(9);
            assertThat(after.reserved()).isEqualTo(1);
        }

        @Test
        @DisplayName("闸门的 total/reserved 也必须跟着减（影子不能只说一半）")
        void syncsGate() {
            service.apply(ORDER, OrderEvent.PAY_SUCCESS);

            assertThat(gate.calls).containsExactly("commit:" + SKU + ":1");
        }

        @Test
        @DisplayName("流水写一条 RELEASE：预扣转实扣在账上就是 reserved 的减少")
        void writesJournal() {
            service.apply(ORDER, OrderEvent.PAY_SUCCESS);

            List<StockJournal.Entry> entries = journal.findByOrder(ORDER);
            assertThat(entries).hasSize(1);
            assertThat(entries.get(0).kind()).isEqualTo(StockJournal.Kind.RELEASE);
            // 余额恒等式：reserved 必须等于流水净额之和。
            assertThat(entries.stream().mapToInt(StockJournal.Entry::signedQuantity).sum())
                    .isEqualTo(-1);
        }

        @Test
        @DisplayName("重复支付被状态机拒绝，且库存再也不会变动")
        void secondPayIsRejected() {
            service.apply(ORDER, OrderEvent.PAY_SUCCESS);
            OrderLifecycleService.LifecycleReport second = service.apply(ORDER, OrderEvent.PAY_SUCCESS);

            assertThat(second.outcome()).isEqualTo(OrderLifecycleService.Outcome.STATUS_ILLEGAL);
            var after = stock.find(SKU).orElseThrow();
            assertThat(after.total()).isEqualTo(9);
            assertThat(after.reserved()).isEqualTo(1);
        }
    }

    @Nested
    @DisplayName("取消：只还预扣")
    class Cancel {

        @Test
        @DisplayName("CREATED → CANCELLED，reserved 减 1 而 total 不变")
        void releasesStockOnly() {
            OrderLifecycleService.LifecycleReport report = service.apply(ORDER, OrderEvent.USER_CANCEL);

            assertThat(report.outcome()).isEqualTo(OrderLifecycleService.Outcome.APPLIED);
            assertThat(report.statusAfter()).isEqualTo(OrderStatus.CANCELLED);

            var after = stock.find(SKU).orElseThrow();
            assertThat(after.total()).isEqualTo(10);
            assertThat(after.reserved()).isEqualTo(1);
            assertThat(gate.calls).containsExactly("release:" + SKU + ":1");
        }

        @Test
        @DisplayName("已支付订单不能取消（状态机拒绝），库存不动")
        void cannotCancelPaid() {
            seedOrder("O-PAID", OrderStatus.PAID);

            OrderLifecycleService.LifecycleReport report = service.apply("O-PAID", OrderEvent.USER_CANCEL);

            assertThat(report.outcome()).isEqualTo(OrderLifecycleService.Outcome.STATUS_ILLEGAL);
            var after = stock.find(SKU).orElseThrow();
            assertThat(after.total()).isEqualTo(10);
            assertThat(after.reserved()).isEqualTo(2);
        }
    }

    @Nested
    @DisplayName("发货 / 确认收货：不动库存")
    class Fulfilment {

        @Test
        @DisplayName("发货与收货只改状态，库存两个数都不变")
        void doesNotTouchStock() {
            seedOrder("O-PAID2", OrderStatus.PAID);

            assertThat(service.apply("O-PAID2", OrderEvent.SHIP).statusAfter()).isEqualTo(OrderStatus.SHIPPED);
            assertThat(service.apply("O-PAID2", OrderEvent.CONFIRM_RECEIPT).statusAfter())
                    .isEqualTo(OrderStatus.COMPLETED);

            var after = stock.find(SKU).orElseThrow();
            assertThat(after.total()).isEqualTo(10);
            assertThat(after.reserved()).isEqualTo(2);
            assertThat(gate.calls).isEmpty();
        }
    }

    @Nested
    @DisplayName("裁决失败时不得产生副作用")
    class NoSideEffectsOnLoss {

        @Test
        @DisplayName("CAS 失手 → 状态与库存都不变（否则会给已支付订单加货）")
        void casLost() {
            // 包装一层：读得到订单，但 CAS 永远失手（模拟"支付与关单同时到达，我输了"）。
            OrderRepository alwaysLosing = new OrderRepository() {
                @Override
                public void insert(OrderRecord order) {
                    orders.insert(order);
                }

                @Override
                public Optional<OrderRecord> find(String orderId) {
                    return orders.find(orderId);
                }

                @Override
                public boolean compareAndSetStatus(String orderId, OrderStatus expected, OrderStatus target) {
                    return false;
                }
            };

            OrderLifecycleService losing = new OrderLifecycleService(alwaysLosing, stock, journal, gate,
                    new InMemoryUnitOfWork(), null, Clock.fixed(NOW, ZoneOffset.UTC));

            OrderLifecycleService.LifecycleReport report = losing.apply(ORDER, OrderEvent.PAY_SUCCESS);

            assertThat(report.outcome()).isEqualTo(OrderLifecycleService.Outcome.CAS_LOST);
            assertThat(report.statusAfter()).isEqualTo(OrderStatus.CREATED);
            assertThat(orders.find(ORDER).orElseThrow().status()).isEqualTo(OrderStatus.CREATED);
            assertThat(stock.find(SKU).orElseThrow().reserved()).isEqualTo(2);
            assertThat(gate.calls).isEmpty();
            assertThat(losing.stats().casLost()).isEqualTo(1);
        }

        @Test
        @DisplayName("订单不存在 → ORDER_MISSING，不抛异常")
        void orderMissing() {
            OrderLifecycleService.LifecycleReport report = service.apply("O-NOPE", OrderEvent.PAY_SUCCESS);

            assertThat(report.outcome()).isEqualTo(OrderLifecycleService.Outcome.ORDER_MISSING);
            assertThat(report.statusBefore()).isNull();
            assertThat(stock.find(SKU).orElseThrow().reserved()).isEqualTo(2);
        }
    }

    @Nested
    @DisplayName("观测")
    class Observability {

        @Test
        @DisplayName("统计能区分「生效」「状态不允许」「订单不存在」三种结局")
        void stats() {
            service.apply(ORDER, OrderEvent.PAY_SUCCESS);
            service.apply(ORDER, OrderEvent.PAY_SUCCESS);
            service.apply("O-NOPE", OrderEvent.PAY_SUCCESS);

            OrderLifecycleService.Stats stats = service.stats();
            assertThat(stats.applied()).isEqualTo(1);
            assertThat(stats.statusIllegal()).isEqualTo(1);
            assertThat(stats.orderMissing()).isEqualTo(1);
            assertThat(stats.stockFailures()).isZero();
            // 没传 DistributedLock → 如实报告"只有 CAS 在挡并发"
            assertThat(stats.lockAvailable()).isFalse();
        }
    }

    /** 记录闸门调用，供断言"影子有没有跟着动"。 */
    private static final class RecordingGate implements StockGate {

        private final List<String> calls = new ArrayList<>();

        @Override
        public Outcome reserve(String orderId, String skuId, int quantity) {
            calls.add("reserve:" + skuId + ":" + quantity);
            return Outcome.admitted(0);
        }

        @Override
        public void undoReserve(String orderId, String skuId, int quantity) {
            calls.add("undo:" + skuId + ":" + quantity);
        }

        @Override
        public void release(String skuId, int quantity) {
            calls.add("release:" + skuId + ":" + quantity);
        }

        @Override
        public void commit(String skuId, int quantity) {
            calls.add("commit:" + skuId + ":" + quantity);
        }

        @Override
        public boolean active() {
            return true;
        }

        @Override
        public Stats stats() {
            return new Stats(0, 0, 0, 0, 0, 0);
        }
    }
}
