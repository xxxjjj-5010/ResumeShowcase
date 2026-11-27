package com.tradehub.app.order;

import com.tradehub.app.storage.InMemoryCouponHoldRepository;
import com.tradehub.app.storage.InMemoryOrderRepository;
import com.tradehub.app.storage.InMemoryStockJournal;
import com.tradehub.app.storage.InMemoryStockRepository;
import com.tradehub.app.tx.InMemoryUnitOfWork;
import com.tradehub.domain.order.OrderRecord;
import com.tradehub.domain.order.OrderRepository;
import com.tradehub.domain.order.OrderStatus;
import com.tradehub.domain.promo.CouponHold;
import com.tradehub.domain.stock.StockDomainService;
import com.tradehub.domain.stock.StockDomainService.DeductOutcome;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 超时关单用例的对象级测试（<b>不起总线、不造消息</b>）。
 *
 * <h2>为什么关单要比下单多测一层</h2>
 * 下单的失败是"可见的"：用户拿到错误码、库存没动，一切当面对齐。
 * 关单的失败是<b>沉默的</b>：订单在 30 分钟后被取消、日志在 INFO 级别、
 * 库存少还了 2 件、券永远停在 HELD —— 这些都不产生任何报错，
 * 只会在一段时间之后以"库存账实不符"的形式出现，而那时已经查不到是哪一单。
 *
 * <p>所以这里把五种结局<b>逐一单独钉住</b>，而不是只测"能关单"这一条happy path。
 * 其中两条是资损方向相反的错误，各有一句话必须成立：
 * <ul>
 *   <li>{@link SkippedWhenAlreadyPaid#前一个动作赢过CAS时绝不归还任何东西} ——
 *       给<b>已支付</b>订单还库存就是超卖；</li>
 *   <li>{@link Idempotency#重复投递不会二次释放} —— 重复释放券就是资损。</li>
 * </ul>
 */
class OrderTimeoutCloseServiceTest {

    private static final String ORDER_ID = "TEST-ORDER-0001";
    private static final String SKU = "SKU-UNIT-1";
    private static final int TOTAL = 5;
    private static final int QTY = 2;
    private static final long AMOUNT = 19900L;

    private InMemoryOrderRepository orderRepository;
    private InMemoryStockRepository stockRepository;
    private InMemoryCouponHoldRepository couponHoldRepository;
    private InMemoryStockJournal stockJournal;
    private InMemoryUnitOfWork unitOfWork;
    private Clock clock;

    /** 固定时钟：让留痕里的 {@code decidedAt} 可预期（也让测试不依赖真实时间）。 */
    private static final Clock FIXED = Clock.fixed(Instant.parse("2026-09-27T10:00:00Z"), ZoneOffset.UTC);

    @BeforeEach
    void setUp() {
        orderRepository = new InMemoryOrderRepository();
        stockRepository = new InMemoryStockRepository();
        couponHoldRepository = new InMemoryCouponHoldRepository();
        stockJournal = new InMemoryStockJournal();
        unitOfWork = new InMemoryUnitOfWork();
        clock = FIXED;
        stockRepository.seed(SKU, TOTAL, 0);
    }

    private OrderTimeoutCloseService service() {
        return new OrderTimeoutCloseService(orderRepository, stockRepository,
                couponHoldRepository, stockJournal, unitOfWork, clock);
    }

    /** 造一张"下单成功"的现场：订单待支付 + 库存已预扣 + 券占用 HELD。 */
    private void givenPlacedOrder() {
        DeductOutcome outcome = StockDomainService.reserve(stockRepository.find(SKU).orElseThrow(), QTY);
        assertThat(outcome)
                .as("测试现场搭建失败：库存不足以预扣 %s 件", QTY)
                .isInstanceOf(DeductOutcome.Allowed.class);
        stockRepository.save(((DeductOutcome.Allowed) outcome).after());
        orderRepository.insert(OrderRecord.created(ORDER_ID, "U-1", SKU, QTY, AMOUNT,
                Instant.now(clock)));
        couponHoldRepository.save(CouponHold.held(ORDER_ID, AMOUNT));
    }

    // ------------------------------------------------------------------
    // 正常关单
    // ------------------------------------------------------------------

    @Nested
    @DisplayName("关单成功：状态、库存、券三处同时归位")
    class Closed {

        @Test
        @DisplayName("待支付订单被关掉，库存归还、券释放，且都不是覆盖写")
        void closesAndReleasesBoth() {
            givenPlacedOrder();
            assertThat(stockRepository.find(SKU).orElseThrow().reserved())
                    .as("前置现场：库存确实被占住了（否则后面的归还断言会恒真）").isEqualTo(QTY);
            OrderTimeoutCloseService svc = service();

            var report = svc.closeIfTimedOut(ORDER_ID);

            assertThat(report.outcome()).isEqualTo(OrderTimeoutCloseService.CloseOutcome.CLOSED);
            assertThat(report.statusBefore()).isEqualTo(OrderStatus.CREATED);
            assertThat(report.statusAfter()).isEqualTo(OrderStatus.CANCELLED);
            assertThat(report.decidedAt()).isEqualTo(Instant.now(FIXED));

            assertThat(orderRepository.find(ORDER_ID).orElseThrow().status())
                    .as("订单状态由状态机给出目标，而不是在 Service 里手写 CANCELLED")
                    .isEqualTo(OrderStatus.CANCELLED);

            var stock = stockRepository.find(SKU).orElseThrow();
            assertThat(stock.reserved()).isZero();
            assertThat(stock.available())
                    .as("可售量必须回到全量：关单只归还本单占用的 2 件").isEqualTo(TOTAL);

            assertThat(couponHoldRepository.find(ORDER_ID).orElseThrow().state())
                    .isEqualTo(CouponHold.State.RELEASED);
            assertThat(couponHoldRepository.heldCount()).isZero();

            assertThat(svc.stats().closed()).isEqualTo(1);
        }

        @Test
        @DisplayName("统计里每一条都记在正确的位置上")
        void statsLandInTheRightBuckets() {
            givenPlacedOrder();
            OrderTimeoutCloseService svc = service();

            svc.closeIfTimedOut(ORDER_ID);

            var stats = svc.stats();
            assertThat(stats.closed()).isEqualTo(1);
            assertThat(stats.stockReleased()).isEqualTo(1);
            assertThat(stats.couponReleased()).isEqualTo(1);
            assertThat(stats.stockReleaseFailures()).isZero();
            assertThat(stats.couponReleaseFailures()).isZero();
            assertThat(stats.casLost()).isZero();
            assertThat(stats.orderMissing()).isZero();
            assertThat(stats.decided()).isEqualTo(1);
        }

        @Test
        @DisplayName("没用到券的订单：不产生释放计数，也不算失败")
        void orderWithoutCouponIsNotAFailure() {
            givenPlacedOrder();
            // 造一个"本单未用券"的现场：占用表里没有这张单
            InMemoryCouponHoldRepository noCoupon = new InMemoryCouponHoldRepository();
            OrderTimeoutCloseService svc = new OrderTimeoutCloseService(orderRepository,
                    stockRepository, noCoupon, stockJournal, unitOfWork, clock);

            var report = svc.closeIfTimedOut(ORDER_ID);

            assertThat(report.outcome()).isEqualTo(OrderTimeoutCloseService.CloseOutcome.CLOSED);
            assertThat(report.couponDetail()).contains("本单未用券");
            assertThat(svc.stats().couponReleased())
                    .as("'本来就没用券'与'释放成功'必须分开记账，否则重复释放看不出来").isZero();
            assertThat(svc.stats().couponReleaseFailures()).isZero();
            assertThat(stockRepository.find(SKU).orElseThrow().reserved())
                    .as("没券不影响库存归还").isZero();
        }
    }

    // ------------------------------------------------------------------
    // 幂等
    // ------------------------------------------------------------------

    @Nested
    @DisplayName("幂等：重复投递不多还一分钱")
    class Idempotency {

        @Test
        @DisplayName("重复投递不会二次释放（券的重复释放就是资损）")
        void secondDeliveryIsSkippedNotReReleased() {
            givenPlacedOrder();
            OrderTimeoutCloseService svc = service();

            var first = svc.closeIfTimedOut(ORDER_ID);
            var second = svc.closeIfTimedOut(ORDER_ID);

            assertThat(first.outcome()).isEqualTo(OrderTimeoutCloseService.CloseOutcome.CLOSED);
            assertThat(second.outcome())
                    .as("第二次读到 CANCELLED（终态），归入幂等跳过而不是再关一次")
                    .isEqualTo(OrderTimeoutCloseService.CloseOutcome.SKIPPED_ALREADY_CLOSED);

            var stats = svc.stats();
            assertThat(stats.closed()).isEqualTo(1);
            assertThat(stats.skippedAlreadyClosed()).isEqualTo(1);
            assertThat(stats.couponReleased())
                    .as("整个过程只释放了一次").isEqualTo(1);
            assertThat(stats.stockReleased()).isEqualTo(1);
            assertThat(stats.decided())
                    .as("两条消息都得到了裁决 —— 这条断言让'幂等'不是靠'第二条没送到'蒙对的")
                    .isEqualTo(2);
            assertThat(stats.stockReleaseFailures())
                    .as("重复归还没有把 reserved 减成负数（那会让可售量凭空增加）").isZero();

            assertThat(stockRepository.find(SKU).orElseThrow().reserved()).isZero();
            assertThat(couponHoldRepository.find(ORDER_ID).orElseThrow().state())
                    .isEqualTo(CouponHold.State.RELEASED);
        }

        @Test
        @DisplayName("占用已被别人释放过：幂等跳过，不再计一次释放")
        void releaseIsIdempotentAtDomainLevelToo() {
            givenPlacedOrder();
            // 模拟"占用已经被别的路径释放过"（例如人工补单或取消接口先跑了一遍）
            couponHoldRepository.save(CouponHold.held(ORDER_ID, AMOUNT).tryRelease().orElseThrow());

            var report = service().closeIfTimedOut(ORDER_ID);

            assertThat(report.outcome()).isEqualTo(OrderTimeoutCloseService.CloseOutcome.CLOSED);
            assertThat(report.couponDetail()).contains("幂等跳过");
            assertThat(couponHoldRepository.find(ORDER_ID).orElseThrow().state())
                    .isEqualTo(CouponHold.State.RELEASED);
        }
    }

    // ------------------------------------------------------------------
    // 输给支付
    // ------------------------------------------------------------------

    @Nested
    @DisplayName("关单输给支付时必须放弃，且什么都不还")
    class SkippedWhenAlreadyPaid {

        @Test
        @DisplayName("订单已支付：跳过，库存与券一动不动")
        void paidOrderIsUntouched() {
            givenPlacedOrder();
            orderRepository.compareAndSetStatus(ORDER_ID, OrderStatus.CREATED, OrderStatus.PAID);

            var report = service().closeIfTimedOut(ORDER_ID);

            assertThat(report.outcome())
                    .isEqualTo(OrderTimeoutCloseService.CloseOutcome.SKIPPED_ALREADY_PAID);
            assertThat(report.statusBefore()).isEqualTo(OrderStatus.PAID);
            assertThat(report.statusAfter())
                    .as("跳过时状态不变，statusAfter 就是读到的状态")
                    .isEqualTo(OrderStatus.PAID);

            assertThat(stockRepository.find(SKU).orElseThrow().reserved())
                    .as("给已支付订单还库存 = 超卖：可售量凭空变大，别人能买走已卖掉的货")
                    .isEqualTo(QTY);
            assertThat(couponHoldRepository.find(ORDER_ID).orElseThrow().state())
                    .as("已支付订单的券占用不能被关单释放").isEqualTo(CouponHold.State.HELD);
        }

        @Test
        @DisplayName("前一个动作赢过CAS时绝不归还任何东西")
        void casLostReleasesNothing() {
            givenPlacedOrder();
            // 用一份"读到 CREATED、但 CAS 一定失手"的仓储来复现这个窗口：
            // 关单读状态与写状态之间被支付抢先，这正是真库上 UPDATE ... WHERE status=CREATED
            // 返回 affectedRows=0 的那一瞬间。内存实现里无法自然制造这个窗口，
            // 所以用一个显式的替身把它钉住 —— 这条规则比"能关单"更重要。
            OrderRepository losing = new OrderRepository() {
                @Override
                public void insert(OrderRecord order) {
                    orderRepository.insert(order);
                }

                @Override
                public Optional<OrderRecord> find(String orderId) {
                    return orderRepository.find(orderId);
                }

                @Override
                public boolean compareAndSetStatus(String orderId, OrderStatus expected,
                                                   OrderStatus target) {
                    // 支付抢先：状态在这一瞬间变成了 PAID，于是带条件的更新影响 0 行
                    orderRepository.compareAndSetStatus(orderId, expected, OrderStatus.PAID);
                    return false;
                }
            };
            OrderTimeoutCloseService svc = new OrderTimeoutCloseService(losing, stockRepository,
                    couponHoldRepository, stockJournal, unitOfWork, clock);

            var report = svc.closeIfTimedOut(ORDER_ID);

            assertThat(report.outcome()).isEqualTo(OrderTimeoutCloseService.CloseOutcome.CAS_LOST);
            assertThat(report.statusAfter())
                    .as("留痕里要能看到'实际变成了什么'，否则排障时只知道输了、不知道输给谁")
                    .isEqualTo(OrderStatus.PAID);

            var stats = svc.stats();
            assertThat(stats.casLost()).isEqualTo(1);
            assertThat(stats.closed()).isZero();
            assertThat(stats.stockReleased()).isZero();
            assertThat(stats.couponReleased()).isZero();

            assertThat(stockRepository.find(SKU).orElseThrow().reserved())
                    .as("这一步是本类存在的理由：归还必须在赢得 CAS <b>之后</b>，顺序反了就是超卖")
                    .isEqualTo(QTY);
            assertThat(couponHoldRepository.find(ORDER_ID).orElseThrow().state())
                    .isEqualTo(CouponHold.State.HELD);
        }
    }

    // ------------------------------------------------------------------
    // 数据异常
    // ------------------------------------------------------------------

    @Nested
    @DisplayName("数据异常：要能报出来，不能静默")
    class DataAnomalies {

        @Test
        @DisplayName("订单不存在：记 ORDER_MISSING 并告警（不抛异常给消费者）")
        void missingOrderIsReportedNotThrown() {
            OrderTimeoutCloseService svc = service();

            var report = svc.closeIfTimedOut("TEST-ORDER-NOPE");

            assertThat(report.outcome()).isEqualTo(OrderTimeoutCloseService.CloseOutcome.ORDER_MISSING);
            assertThat(report.statusBefore()).isNull();
            assertThat(report.statusAfter()).isNull();
            assertThat(svc.stats().orderMissing()).isEqualTo(1);
            assertThat(svc.stats().decided()).isEqualTo(1);
        }

        @Test
        @DisplayName("SKU 记录丢失：订单照常关闭，但失败必须计数（主流程已成功，收尾失败不回滚）")
        void stockReleaseFailureDoesNotRollBackTheClose() {
            givenPlacedOrder();
            // SKU 消失：归还无处可还。真环境里对应"商品被删了但订单还在占用"。
            InMemoryStockRepository withoutSku = new InMemoryStockRepository();
            OrderTimeoutCloseService svc = new OrderTimeoutCloseService(orderRepository, withoutSku,
                    couponHoldRepository, stockJournal, unitOfWork, clock);

            var report = svc.closeIfTimedOut(ORDER_ID);

            assertThat(report.outcome())
                    .as("关单本身已经落定（它是对外生效的裁决），不能因为收尾失败而回滚")
                    .isEqualTo(OrderTimeoutCloseService.CloseOutcome.CLOSED);
            assertThat(report.stockDetail()).contains("需对账");
            assertThat(orderRepository.find(ORDER_ID).orElseThrow().status())
                    .isEqualTo(OrderStatus.CANCELLED);

            var stats = svc.stats();
            assertThat(stats.stockReleaseFailures())
                    .as("库存泄漏必须有独立的计数器，否则它只是一条被淹没在 INFO 里的日志")
                    .isEqualTo(1);
            assertThat(stats.stockReleased()).isZero();
            assertThat(stats.couponReleased())
                    .as("库存归还失败不应影响券的释放：两件事互相独立").isEqualTo(1);
        }
    }

    // ------------------------------------------------------------------
    // 观测口径
    // ------------------------------------------------------------------

    @Test
    @DisplayName("留痕保留最近 N 条且不无限增长")
    void recentClosesAreBounded() {
        OrderTimeoutCloseService svc = service();
        for (int i = 0; i < 60; i++) {
            svc.closeIfTimedOut("TEST-ORDER-" + i);
        }
        assertThat(svc.recentCloses())
                .as("观测用的留痕必须有上限，否则它会随订单量一起涨成内存泄漏")
                .hasSize(50);
        assertThat(svc.recentCloses().get(49).orderId())
                .as("保留的是最近的：最后一条应当是最后一次裁决")
                .isEqualTo("TEST-ORDER-59");
    }
}
