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
import com.tradehub.common.exception.TradeErrorCode;
import com.tradehub.domain.mq.DelayLevel;
import com.tradehub.domain.mq.LocalTransactionExecutor;
import com.tradehub.domain.mq.LocalTransactionLog.RollbackCause;
import com.tradehub.domain.mq.LocalTransactionState;
import com.tradehub.domain.mq.RetryPolicy;
import com.tradehub.domain.order.OrderNoGenerator;
import com.tradehub.domain.order.OrderStatus;
import com.tradehub.domain.promo.CouponHold;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 下单 → 半消息 → 本地事务 → 投递 的端到端链路测试（零中间件）。
 *
 * <h2>为什么这条链路必须每次构建都跑一遍</h2>
 * 这是本工程里<b>唯一</b>一条"业务动作与消息投递跨系统对齐"的路径。
 * 如果只在起真 broker 的那次联调里跑，那么这段编排代码在两次联调之间
 * 是完全没人执行过的 —— 首次运行就出错是这类项目最常见的失败形态。
 *
 * <p>用的虽然是进程内总线，但被验证的东西是真实的：
 * <ul>
 *   <li>订单号生成 → 命令组装 → 消息体序列化 → {@code sendInTransaction} 的完整调用链；</li>
 *   <li>执行器里的三分支（COMMIT / ROLLBACK / UNKNOWN→回查）与它们各自的副作用；</li>
 *   <li>两个下游消费组的幂等处理与<b>可见性断言</b>（消费时订单必须已在库）。</li>
 * </ul>
 * 替身与真 broker 之间的差异被压缩到"网络与持久化"这一小块，那部分由联调报告覆盖。
 *
 * <h2>反向断言为什么要等一小段固定时间</h2>
 * "消息没有被投递"是一个<b>关于未来的断言</b>：即使现在没有，它也可能 10ms 后才发生。
 * 这类断言的正确写法是"等一个明显超过调度延迟的时长，再确认仍然没有"——
 * 与"至少等 N 毫秒"是同一种下界语义，不会因为机器变快而假绿。
 * 反过来，正向断言一律走轮询（见 {@link #awaitUntil}），
 * 因为它们依赖的是"最终会成立"，不该假设机器有多快。
 */
class OrderPlacementTransactionTest {

    private static final String SKU = "SKU-LINK-1";
    private static final String USER = "U-2001";

    /** 反向断言的观察窗口：远大于 20ms 的回查退避与投递线程调度延迟。 */
    private static final long NEGATIVE_WINDOW_MILLIS = 300L;

    private InMemoryOrderRepository orderRepository;
    private InMemoryStockRepository stockRepository;
    private InMemoryLocalTransactionLog transactionLog;
    private InMemoryCouponHoldRepository couponHoldRepository;
    /** #25-6：库存流水。执行器每次预扣/归还都会在它上面留一条，对账据此验余额。 */
    private InMemoryStockJournal stockJournal;

    /** #25-5：本地消息表。关单消息在同一本地事务里写进它，再由中继投出去。 */
    private InMemoryLocalMessageStore messageStore;
    private OrderTimeoutSchedule timeoutSchedule;

    private OrderTransactionExecutor executor;
    private InProcessMessageBus bus;
    private StockNotificationConsumer stockConsumer;
    private CouponNotificationConsumer promoConsumer;
    private OrderPlacementService service;

    @BeforeEach
    void setUp() {
        orderRepository = new InMemoryOrderRepository();
        stockRepository = new InMemoryStockRepository();
        stockRepository.seed(SKU, 5, 0);
        transactionLog = new InMemoryLocalTransactionLog();
        couponHoldRepository = new InMemoryCouponHoldRepository();
        stockJournal = new InMemoryStockJournal();

        // 执行器必须拿到 schedule：关单消息的入表是本地事务的一部分，
        // 缺了它这一单就没有任何被自动关掉的可能（构造器会直接拒绝 null）。
        messageStore = new InMemoryLocalMessageStore(Clock.systemUTC());
        timeoutSchedule = new OrderTimeoutSchedule(new ObjectMapper(), DelayLevel.MINUTES_30, 5, messageStore);
        executor = new OrderTransactionExecutor(orderRepository, stockRepository, transactionLog,
                stockJournal, new InMemoryUnitOfWork(), null, timeoutSchedule);

        // 回查退避取 20ms：测试要观察"回查后才投递"，但不能真的等 broker 的默认间隔。
        bus = new InProcessMessageBus(executor, 3, 20L, 3);
        stockConsumer = new StockNotificationConsumer(orderRepository, bus);
        promoConsumer = new CouponNotificationConsumer(orderRepository, couponHoldRepository, bus);
        stockConsumer.register();
        promoConsumer.register();
        service = newService(bus, transactionLog, orderRepository);
    }

    @AfterEach
    void tearDown() {
        bus.destroy();
    }

    /**
     * 拼一个下单服务。
     *
     * <p>中继每条总线一个（它持有 bus 作为 publisher），而本地消息表与 schedule 是整个测试共享的 ——
     * 因为 {@code unknownAnswerStillDeliversAfterCheckback} 里换了 bus，但本地事务执行器是同一个，
     * 落表的还是同一条消息表。若每个服务各持一份表，"表里有几条"这件事就有了两个答案。
     */
    private OrderPlacementService newService(InProcessMessageBus bus,
                                            InMemoryLocalTransactionLog log,
                                            InMemoryOrderRepository orders) {
        return new OrderPlacementService(bus,
                OrderNoGenerator.forSingleInstance(new OrderNoGenerator.ShardSpec(2, 2)),
                orders, log, new ObjectMapper(), timeoutSchedule,
                new LocalMessageRelay(messageStore, bus, RetryPolicy.defaults(), Clock.systemUTC(), 200));
    }

    // ------------------------------------------------------------------

    @Test
    @DisplayName("下单成功：订单落库、库存预扣、两个消费组都收到消息且订单在消费时已可见")
    void happyPath() {
        PlaceOrderResult result = service.place(USER, SKU, 2, 19900L);

        assertThat(result.accepted()).isTrue();
        assertThat(result.orderId())
                .as("订单号应当符合基因法定义的定长格式")
                .hasSize(OrderNoGenerator.LENGTH);
        assertThat(result.detail()).contains("本地事务已提交");

        assertThat(awaitUntil(() -> stockConsumer.handledCount() == 1, 3000))
                .as("库存侧应当收到消息").isTrue();
        assertThat(awaitUntil(() -> promoConsumer.grantedCount() == 1, 3000))
                .as("营销侧是<b>另一个消费组</b>，必须同样收到（该复制时写成分摊会随机丢一半）")
                .isTrue();

        // 本次链路最重要的一条断言：两个消费者都是"先查到订单、再处理"的，
        // 违规次数为 0 说明半消息的可见性承诺真的成立（投递发生在本地事务提交之后）。
        assertThat(stockConsumer.visibilityViolations())
                .as("消费时订单必须已经可见；非 0 表示半消息在本地事务前就投递了").isZero();

        var order = orderRepository.find(result.orderId()).orElseThrow();
        assertThat(order.status()).isEqualTo(OrderStatus.CREATED);
        assertThat(order.quantity()).isEqualTo(2);

        var hold = couponHoldRepository.find(result.orderId()).orElseThrow();
        assertThat(hold.state())
                .as("营销侧必须把占用<b>写成一条记录</b>而不是只打日志 —— "
                        + "否则超时关单那一刻没有任何地方能查到该还多少")
                .isEqualTo(CouponHold.State.HELD);
        assertThat(hold.amountCents()).isEqualTo(19900L);

        var stock = stockRepository.find(SKU).orElseThrow();
        assertThat(stock.reserved()).isEqualTo(2);
        assertThat(stock.total()).isEqualTo(5);

        assertThat(bus.stats().txnCommitted()).isEqualTo(1);
        assertThat(bus.stats().txnRolledBack()).isZero();

        // #25-5：关单消息不再"提交之后再发"，而是在同一个本地事务里写进消息表，
        // 提交后由中继踢一脚。所以此刻它应当<b>已经在表里</b>——这条断言正是本轮要闭的那个缺口：
        // 若它不在表里，一旦进程死在提交与发消息之间，这一单就永远不会被自动关单。
        assertThat(messageStore.findByBizKey(TradeTopics.ORDER_TIMEOUT, result.orderId()))
                .as("关单消息必须与订单落在同一张本地消息表里（#25-5），"
                        + "否则「订单已创建但超时关单消息没排上」会重新变成一个查不出来的缺口")
                .isPresent();
        assertThat(service.scheduleStats().timeoutScheduled())
                .as("下单成功必须排一条延迟关单消息").isEqualTo(1);
        assertThat(service.scheduleStats().timeoutScheduleFailures())
                .as("排单失败数为 0 —— 非 0 就存在永远不会被自动关单的订单，库存被永久占用").isZero();
        assertThat(service.timeoutDelayLevel()).isEqualTo(DelayLevel.MINUTES_30);
    }

    @Test
    @DisplayName("库存不足：接口拿到可直译的 A 段错误码，且半消息被丢弃、下游一无所知")
    void insufficientStockNeverReachesDownstream() throws InterruptedException {
        PlaceOrderResult result = service.place(USER, SKU, 6, 19900L);   // 只有 5 件

        assertThat(result.accepted()).isFalse();
        assertThat(result.cause()).isEqualTo(RollbackCause.STOCK_NOT_ENOUGH);
        assertThat(result.errorCode())
                .as("库存不足是业务拒绝：应当映射成 A 段错误码让用户改数量，"
                        + "而不是 B 段的'稍后重试'——后者会让用户对着同一个库存反复点击")
                .isEqualTo(TradeErrorCode.STOCK_NOT_ENOUGH);
        assertThat(result.detail()).contains("仅剩 5 件");

        // 反向断言：等一个明显超过投递调度延迟的窗口，确认下游始终没收到任何东西。
        Thread.sleep(NEGATIVE_WINDOW_MILLIS);
        assertThat(stockConsumer.handledCount()).isZero();
        assertThat(promoConsumer.grantedCount()).isZero();
        assertThat(bus.stats().delivered())
                .as("回滚的半消息必须被 broker 丢弃，消费者永远看不到它").isZero();

        assertThat(orderRepository.find(result.orderId())).isEmpty();
        assertThat(stockRepository.find(SKU).orElseThrow().reserved())
                .as("被拒绝的下单不能留下任何库存占用").isZero();
        assertThat(service.scheduleStats().timeoutScheduled())
                .as("被回滚的订单根本不存在，不该给它排延迟关单消息"
                        + "（排了只会让消费方读到'订单不存在'，纯属噪音）").isZero();
    }

    @Test
    @DisplayName("本地事务已提交但应答丢失（UNKNOWN）：回查读到日志后仍然把消息投出去")
    void unknownAnswerStillDeliversAfterCheckback() {
        // 这个替身模拟的是真实世界里最常见的一种故障：本地事务其实成功了，
        // 但"成功"这个应答在回程丢了（连接被重置、producer 恰好重启）。
        // 此时 executor 里的事情已经做完——订单落库、日志写下——返回值却是 UNKNOWN。
        LocalTransactionExecutor lossyAnswer = new LocalTransactionExecutor() {
            @Override
            public LocalTransactionState execute(Object arg) {
                LocalTransactionState real = executor.execute(arg);
                assertThat(real)
                        .as("本地事务本身是成功的，只是应答丢了")
                        .isEqualTo(LocalTransactionState.COMMIT);
                return LocalTransactionState.UNKNOWN;
            }

            @Override
            public LocalTransactionState check(String bizKey) {
                return executor.check(bizKey);
            }
        };

        InProcessMessageBus lossyBus = new InProcessMessageBus(lossyAnswer, 3, 20L, 3);
        StockNotificationConsumer consumer = new StockNotificationConsumer(orderRepository, lossyBus);
        consumer.register();
        try {
            OrderPlacementService lossyService = newService(lossyBus, transactionLog, orderRepository);
            PlaceOrderResult result = lossyService.place(USER, SKU, 1, 19900L);

            assertThat(result.accepted())
                    .as("状态未知不是失败：半消息既没被投递也没被丢弃，在一次成功的裁决里等回查")
                    .isTrue();
            assertThat(result.detail()).contains("回查");

            assertThat(awaitUntil(() -> consumer.handledCount() == 1, 5000))
                    .as("回查读到 COMMITTED 之后必须投递 —— 否则'订单存在但下游永远收不到通知'")
                    .isTrue();
            assertThat(consumer.visibilityViolations())
                    .as("回查路径上的可见性同样必须成立").isZero();
            assertThat(executor.stats().checks())
                    .as("回查确实发生过一次，而不是恰好第一次就成功了")
                    .isEqualTo(1);
        } finally {
            lossyBus.destroy();
        }
    }

    @Test
    @DisplayName("重复投递（at-least-once）由消费方按订单号幂等，不会重复处理")
    void duplicateDeliveryIsIdempotent() {
        PlaceOrderResult first = service.place(USER, SKU, 1, 19900L);
        assertThat(first.accepted()).isTrue();
        assertThat(awaitUntil(() -> stockConsumer.handledCount() == 1, 3000)).isTrue();

        // 用同一个 key 再投一次，模拟 broker 的重投（同一个 messageId、同一条业务消息）。
        // 注意不能靠"再下一单"来模拟：那会生成新的订单号，去重逻辑根本不会被触发。
        bus.send(TradeTopics.ORDER_CREATED, first.orderId(), "{\"replay\":true}");

        assertThat(awaitUntil(() -> stockConsumer.handledCount() == 1, 3000)).isTrue();
        assertThat(stockConsumer.handledCount())
                .as("重投必须被幂等表挡住：同一条消息处理两次会让库存被扣两次")
                .isEqualTo(1);
        assertThat(stockRepository.find(SKU).orElseThrow().reserved()).isEqualTo(1);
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
