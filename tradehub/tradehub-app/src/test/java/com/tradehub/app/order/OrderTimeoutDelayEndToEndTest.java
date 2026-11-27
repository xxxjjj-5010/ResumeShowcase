package com.tradehub.app.order;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tradehub.app.mq.inprocess.InProcessMessageBus;
import com.tradehub.app.mq.local.LocalMessageRelay;
import com.tradehub.app.storage.InMemoryCouponHoldRepository;
import com.tradehub.app.storage.InMemoryLocalMessageStore;
import com.tradehub.app.storage.InMemoryLocalTransactionLog;
import com.tradehub.app.storage.InMemoryOrderRepository;
import com.tradehub.app.storage.InMemoryStockJournal;
import com.tradehub.app.storage.InMemoryStockRepository;
import com.tradehub.app.tx.InMemoryUnitOfWork;
import com.tradehub.domain.mq.DelayLevel;
import com.tradehub.domain.mq.RetryPolicy;
import com.tradehub.domain.order.OrderNoGenerator;
import com.tradehub.domain.order.OrderStatus;
import com.tradehub.domain.promo.CouponHold;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 延迟消息 → 超时关单 → 归还库存与券 的端到端链路测试（<b>零中间件、真延迟</b>）。
 *
 * <h2>为什么"真延迟"这四个字值得单独说</h2>
 * 这条链路里最容易写错、也最难在单测里发现的一件事是：
 * <b>{@code sendDelay} 被实现成了 {@code send}</b>。
 * 写成"立即投递"之后，所有正向断言（关单发生了、库存还了、券释放了）<b>照样全绿</b> ——
 * 因为消息确实到了、关单确实做了。区别只在于它发生在下单后的 3 毫秒，而不是 30 分钟。
 *
 * <p>而后果是灾难性的：用户刚下完单还没来得及付款，订单就被自动取消了。
 * 所以这里的断言必须包含<b>时间</b>这一维：消息在延迟未到时不能出现，
 * 在延迟到时必须出现（见 {@link RealDelay#延迟未到时关单不会提前发生}）。
 * 进程内替身按 {@link DelayLevel} 的真实毫秒表调度，正是为了让这条断言在离线环境里可测。
 *
 * <h2>反向断言为什么要等一个明显超过延迟的窗口</h2>
 * "还没发生"是关于未来的断言。用一个小于延迟的窗口去验证它，等于什么都没验。
 * 这里的原则与 {@code OrderPlacementTransactionTest} 一致：正向断言走轮询，反向断言给足下界。
 */
class OrderTimeoutDelayEndToEndTest {

    private static final String SKU = "SKU-DELAY-1";
    private static final String USER = "U-3001";
    private static final int TOTAL = 5;
    private static final int QTY = 2;
    private static final long AMOUNT = 19900L;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private InMemoryOrderRepository orderRepository;
    private InMemoryStockRepository stockRepository;
    private InMemoryCouponHoldRepository couponHoldRepository;
    private InMemoryLocalTransactionLog transactionLog;
    private InMemoryLocalMessageStore messageStore;
    private InMemoryStockJournal stockJournal;
    private OrderTimeoutSchedule timeoutSchedule;
    private OrderTransactionExecutor executor;
    private InProcessMessageBus bus;
    private StockNotificationConsumer stockConsumer;
    private CouponNotificationConsumer promoConsumer;
    private OrderTimeoutCloseService closeService;
    private OrderTimeoutCloseConsumer timeoutConsumer;

    @AfterEach
    void tearDown() {
        // 关掉总线会同时取消所有尚未到期的延迟任务 —— 这一点与真 broker 不同：
        // 真 broker 上"应用重启"不会让已排定的延迟消息消失。这个差异由联调报告覆盖。
        // 每个用例都先调 placement(...) 把图建起来，但这里仍判一次 null：
        // 让"忘了建图"以一条清晰的空指针暴露，而不是在 tearDown 里抛一个与本用例无关的异常。
        if (bus != null) {
            bus.destroy();
        }
    }

    /**
     * 按给定延迟档位重组一整套运行图，返回下单服务。
     *
     * <h2>为什么"档位"必须在这里重组整张图，而不能只换一个构造参数</h2>
     * #25-5 之后，延迟档位不再是"下单服务发消息时用的参数"，而是
     * {@link OrderTimeoutSchedule} 的属性 —— 因为那条关单消息是<b>在本地事务里落表</b>的，
     * 而落表发生在 {@link OrderTransactionExecutor} 里（业务代码里已不允许出现 {@code sendDelay}）。
     * 于是"这一单用几档"由执行器持有的 schedule 决定；总线（它按档位的真实毫秒表调度）、
     * 消费者、中继都必须与它同一张图，否则"落表用的档位"与"投递用的档位"会来自两个不同对象，
     * 而症状是"延迟语义看起来对了，只是档位不是你以为的那个"。
     */
    private OrderPlacementService placement(int delayLevel) {
        orderRepository = new InMemoryOrderRepository();
        stockRepository = new InMemoryStockRepository();
        stockRepository.seed(SKU, TOTAL, 0);
        couponHoldRepository = new InMemoryCouponHoldRepository();
        transactionLog = new InMemoryLocalTransactionLog();
        stockJournal = new InMemoryStockJournal();

        messageStore = new InMemoryLocalMessageStore(Clock.systemUTC());
        timeoutSchedule = new OrderTimeoutSchedule(MAPPER, delayLevel, 5, messageStore);
        executor = new OrderTransactionExecutor(orderRepository, stockRepository, transactionLog,
                stockJournal, new InMemoryUnitOfWork(), null, timeoutSchedule);

        bus = new InProcessMessageBus(executor, 3, 20L, 3);
        stockConsumer = new StockNotificationConsumer(orderRepository, bus);
        promoConsumer = new CouponNotificationConsumer(orderRepository, couponHoldRepository, bus);
        closeService = new OrderTimeoutCloseService(orderRepository, stockRepository,
                couponHoldRepository, stockJournal, new InMemoryUnitOfWork(), null);
        timeoutConsumer = new OrderTimeoutCloseConsumer(closeService, bus, MAPPER);

        stockConsumer.register();
        promoConsumer.register();
        timeoutConsumer.register();

        return new OrderPlacementService(bus,
                OrderNoGenerator.forSingleInstance(new OrderNoGenerator.ShardSpec(2, 2)),
                orderRepository, transactionLog, MAPPER, timeoutSchedule,
                new LocalMessageRelay(messageStore, bus, RetryPolicy.defaults(), Clock.systemUTC(), 200));
    }

    // ------------------------------------------------------------------

    @Test
    @DisplayName("1 秒档：延迟到期后订单被关掉，库存与券都归位")
    void delayedMessageClosesTheOrderAndReleasesBoth() {
        OrderPlacementService placement = placement(DelayLevel.SECONDS_1);

        PlaceOrderResult result = placement.place(USER, SKU, QTY, AMOUNT);
        assertThat(result.accepted()).isTrue();
        String orderId = result.orderId();

        // 两个下游 + 一条延迟消息都在下单成功后按序发生。
        assertThat(awaitUntil(() -> promoConsumer.grantedCount() == 1, 3000))
                .as("营销侧先要把占用写下来，否则关单时没东西可还").isTrue();
        assertThat(couponHoldRepository.find(orderId).orElseThrow().state())
                .isEqualTo(CouponHold.State.HELD);

        // 真延迟：1 秒档，用 8 秒的窗口等它到期（下界远大于 1000ms，不会因为机器快而假绿）
        assertThat(awaitUntil(() -> closeService.stats().closed() == 1, 8000))
                .as("延迟到期后必须真的关单").isTrue();

        assertThat(timeoutConsumer.receivedCount()).isGreaterThanOrEqualTo(1);
        assertThat(timeoutConsumer.unparsableCount()).isZero();

        assertThat(orderRepository.find(orderId).orElseThrow().status())
                .isEqualTo(OrderStatus.CANCELLED);

        var stock = stockRepository.find(SKU).orElseThrow();
        assertThat(stock.reserved()).as("库存必须归还").isZero();
        assertThat(stock.available()).isEqualTo(TOTAL);

        assertThat(couponHoldRepository.find(orderId).orElseThrow().state())
                .as("券占用必须释放").isEqualTo(CouponHold.State.RELEASED);
        assertThat(couponHoldRepository.heldCount()).isZero();

        var stats = closeService.stats();
        assertThat(stats.stockReleased()).isEqualTo(1);
        assertThat(stats.couponReleased()).isEqualTo(1);
        assertThat(stats.stockReleaseFailures()).isZero();
        assertThat(stats.couponReleaseFailures()).isZero();
        assertThat(placement.scheduleStats().timeoutScheduled())
                .as("下单时确实排了这条延迟消息（否则上面的关单可能是别的东西触发的）")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("延迟未到时关单不会提前发生（这条断言专门防'延迟被写成立即投递'）")
    void doesNotCloseBeforeTheDelayElapses() throws InterruptedException {
        // 用 10 秒档，然后只观察 1.5 秒。若实现把 sendDelay 写成了 send，
        // 消息会在几十毫秒内到达并立刻关单 —— 这里就会抓到。
        OrderPlacementService placement = placement(DelayLevel.SECONDS_10);

        PlaceOrderResult result = placement.place(USER, SKU, QTY, AMOUNT);
        assertThat(result.accepted()).isTrue();

        assertThat(awaitUntil(() -> promoConsumer.grantedCount() == 1, 3000))
                .as("先确认即时消息那条链路是通的 —— 否则'没有关单'可能只是因为整条链路都挂了")
                .isTrue();

        Thread.sleep(1500L);

        assertThat(closeService.stats().decided())
                .as("10 秒档的延迟消息在 1.5 秒时不应该到达；到达了说明延迟语义被打回成了立即投递")
                .isZero();
        assertThat(orderRepository.find(result.orderId()).orElseThrow().status())
                .as("订单必须还停在待支付").isEqualTo(OrderStatus.CREATED);
        assertThat(stockRepository.find(SKU).orElseThrow().reserved())
                .as("库存占用必须还在（提前关单会把它还掉）").isEqualTo(QTY);
        assertThat(placement.scheduleStats().timeoutScheduled())
                .as("排单本身是成功的，只是还没到期 —— 与'压根没排上'要能区分")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("已支付的订单：延迟消息到达后必须放弃，什么都不还")
    void paidOrderSurvivesTheTimeoutMessage() {
        // 用 10 秒档，让排定的那条消息在测试期内不会自己触发，
        // 然后手工投一条同主题的消息来模拟"它到期了"。这样竞态被消除，断言是确定的。
        OrderPlacementService placement = placement(DelayLevel.SECONDS_10);

        PlaceOrderResult result = placement.place(USER, SKU, QTY, AMOUNT);
        String orderId = result.orderId();
        assertThat(awaitUntil(() -> promoConsumer.grantedCount() == 1, 3000)).isTrue();

        // 用户在这 30 分钟里付了钱
        assertThat(orderRepository.compareAndSetStatus(orderId, OrderStatus.CREATED, OrderStatus.PAID))
                .as("支付必须先落定，否则这个测试验的是另一件事").isTrue();

        assertThat(deliverTimeoutManually(orderId))
                .as("手工投递一条同主题的延迟消息（模拟它到期）").isTrue();

        // ⚠️ 等待条件必须看**本用例接下来要读的那个量**（`recentCloses`），不能看 `decided()`。
        //   它们不是同一个东西的两个名字：`decided()` 是 5 个计数器的**派生和**，而
        //   `OrderTimeoutCloseService#record` 是**最后**才把报告放进 `recent` 的 ——
        //   本用例这一单走的是"已支付 → 放弃"那条分支，中间的写序是
        //   `skippedAlreadyPaid.incrementAndGet()` → `log.info(...)` → `record(...)`：
        //   计数先翻，隔着一句**日志 I/O**（这就够把窗口拉到可被观测的量级）才落进 `recent`。
        //   在"正常关单"那条分支上窗口更大 —— 中间隔着 `releaseStock` / `releaseCoupon`
        //   两次仓储调用。所以"计数已 +1、而 `recentCloses()` 还是空"是真实存在的窗口。
        //
        //   原来的写法（`decided() >= 1` 然后取最后一个元素）就是在那个窗口上赌：
        //   结算下来它偶发地报 `IndexOutOfBounds: Index -1 out of bounds for length 0`，
        //   在历次全量日志里出现过 2 次（见 §1.35.5 / §3.37）—— 一个"看起来像产品坏了、
        //   实际是断言等错了条件"的红。修法不是加睡眠，而是**等对条件**。
        assertThat(awaitUntil(() -> !closeService.recentCloses().isEmpty(), 3000))
                .as("关单裁决必须留下痕迹（这才是本用例要读的东西）").isTrue();

        var latest = closeService.recentCloses().get(closeService.recentCloses().size() - 1);
        assertThat(latest.outcome())
                .as("订单已支付 → 关单必须放弃").isEqualTo(OrderTimeoutCloseService.CloseOutcome.SKIPPED_ALREADY_PAID);

        assertThat(closeService.stats().closed()).isZero();
        assertThat(orderRepository.find(orderId).orElseThrow().status())
                .as("已支付订单不能被关掉").isEqualTo(OrderStatus.PAID);
        assertThat(stockRepository.find(SKU).orElseThrow().reserved())
                .as("给已支付订单还库存就是超卖").isEqualTo(QTY);
        assertThat(couponHoldRepository.find(orderId).orElseThrow().state())
                .isEqualTo(CouponHold.State.HELD);
    }

    @Test
    @DisplayName("重复投递：第二条被状态机挡住，且这件事在计数上可见")
    void duplicateDeliveryIsIdempotentAndObservable() {
        OrderPlacementService placement = placement(DelayLevel.SECONDS_10);

        PlaceOrderResult result = placement.place(USER, SKU, QTY, AMOUNT);
        String orderId = result.orderId();
        assertThat(awaitUntil(() -> promoConsumer.grantedCount() == 1, 3000)).isTrue();

        // at-least-once：同一条业务消息投两次（真 broker 上这是常态，不是异常）
        assertThat(deliverTimeoutManually(orderId)).isTrue();
        assertThat(deliverTimeoutManually(orderId)).isTrue();

        assertThat(awaitUntil(() -> closeService.stats().decided() >= 2, 4000))
                .as("两条消息都必须得到裁决 —— 若用了一层内存去重表把第二条静默吃掉，这里就永远等不到 2")
                .isTrue();

        var stats = closeService.stats();
        assertThat(stats.closed())
                .as("只有一条能真正关单").isEqualTo(1);
        assertThat(stats.couponReleased())
                .as("券只能释放一次 —— 重复释放就是资损").isEqualTo(1);
        assertThat(stats.stockReleased()).isEqualTo(1);
        assertThat(stats.stockReleaseFailures())
                .as("重复归还没有把 reserved 减成负数").isZero();

        assertThat(stockRepository.find(SKU).orElseThrow().reserved()).isZero();
        assertThat(couponHoldRepository.find(orderId).orElseThrow().state())
                .isEqualTo(CouponHold.State.RELEASED);
    }

    @Test
    @DisplayName("读不懂的消息体：走重投并最终进死信，绝不当成'关单成功'")
    void unparsableBodyIsRedeliveredNotSilentlyAcked() {
        OrderPlacementService placement = placement(DelayLevel.SECONDS_10);
        PlaceOrderResult result = placement.place(USER, SKU, QTY, AMOUNT);
        String orderId = result.orderId();
        assertThat(awaitUntil(() -> promoConsumer.grantedCount() == 1, 3000)).isTrue();

        // 故意发一条读不懂的：缺少 orderId 字段
        bus.send(TradeTopics.ORDER_TIMEOUT, orderId, "{\"oops\":true}");

        assertThat(awaitUntil(() -> timeoutConsumer.unparsableCount() >= 1, 3000))
                .as("契约对不上必须被记下来").isTrue();
        assertThat(awaitUntil(() -> bus.stats().deadLettered() >= 1, 4000))
                .as("重投上限用尽后进死信 —— 死信是有观众的，静默丢弃没有")
                .isTrue();

        assertThat(closeService.stats().decided())
                .as("读不懂的消息不能产生任何业务裁决").isZero();
        assertThat(orderRepository.find(orderId).orElseThrow().status())
                .isEqualTo(OrderStatus.CREATED);
        assertThat(stockRepository.find(SKU).orElseThrow().reserved()).isEqualTo(QTY);
    }

    // ------------------------------------------------------------------

    /** 手工投一条合法的超时关单消息（模拟延迟到期），返回是否已进入总线。 */
    private boolean deliverTimeoutManually(String orderId) {
        try {
            String body = MAPPER.writeValueAsString(new OrderTimeoutMessage(orderId));
            bus.send(TradeTopics.ORDER_TIMEOUT, orderId, body);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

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
