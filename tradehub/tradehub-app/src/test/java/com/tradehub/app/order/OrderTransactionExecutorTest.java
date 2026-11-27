package com.tradehub.app.order;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tradehub.app.storage.InMemoryLocalMessageStore;
import com.tradehub.app.storage.InMemoryLocalTransactionLog;
import com.tradehub.app.storage.InMemoryOrderRepository;
import com.tradehub.app.storage.InMemoryStockJournal;
import com.tradehub.app.storage.InMemoryStockRepository;
import com.tradehub.app.tx.InMemoryUnitOfWork;
import com.tradehub.domain.mq.DelayLevel;
import com.tradehub.domain.mq.LocalMessage;
import com.tradehub.domain.mq.LocalMessageState;
import com.tradehub.domain.mq.LocalTransactionLog;
import com.tradehub.domain.mq.LocalTransactionLog.RollbackCause;
import com.tradehub.domain.mq.LocalTransactionState;
import com.tradehub.domain.order.OrderRecord;
import com.tradehub.domain.order.OrderRepository;
import com.tradehub.domain.order.OrderStatus;
import com.tradehub.domain.order.PlaceOrderCommand;
import com.tradehub.domain.stock.StockDomainService.SkuStock;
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
 * 本地事务执行器的语义测试。
 *
 * <h2>这个类在测什么</h2>
 * 事务消息真正难的不是"发出去"，而是<b>三个裁决分支各自都必须做对一整套副作用</b>：
 * <pre>
 *   COMMIT   → 订单在库里、库存在账上、关单消息在表里（#25-5 新增）、日志记 COMMITTED
 *   ROLLBACK → 订单不在、库存原样、消息表里没有这条（#25-5 新增）、日志记 ROLLED_BACK（且带原因）
 *   UNKNOWN  → 由 check() 去读日志；查不到必须返回 UNKNOWN 而不是猜一个
 * </pre>
 * 这三行里任何一行的副作用写漏了，症状都不会立刻出现，而是变成
 * "库存对不上"或"下游永远收不到消息"。所以它们必须被钉死在测试里。
 *
 * <h2>为什么全部用真实现（内存版）而不是 Mockito</h2>
 * 这里的断言几乎都是"状态变成了什么"（库存的 reserved 是多少、日志里记了什么、
 * 消息表里那条记录是什么状态）。用 mock 时，这些断言会退化成"某个方法被调用过" ——
 * 而"save 被调用过"与"save 的是正确的快照"是两件事。内存实现能给出<b>可读的最终状态</b>，
 * 断言也就从"验证交互"变成了"验证结果"，这正是这些规则该被测的方式。
 *
 * <h2>#25-5 新增的断言针对的是什么</h2>
 * "关单消息与订单在同一条本地事务里"这句话，在内存实现里唯一可观测的形式就是
 * <b>两个方向的一致性</b>：提交 ⇒ 表里有这条记录；回滚 ⇒ 表里没有这条记录。
 * 前者保证缺口被补上，后者保证补的方式没有过头（凭空多出关单消息同样是错的）。
 */
class OrderTransactionExecutorTest {

    private static final String SKU = "SKU-TEST-1";
    private static final String USER = "U-1001";

    /** 固定时钟：订单的创建时间在断言里要可控、可复现。 */
    private static final Clock FIXED =
            Clock.fixed(Instant.parse("2026-09-24T08:00:00Z"), ZoneOffset.UTC);

    private InMemoryOrderRepository orderRepository;
    private InMemoryStockRepository stockRepository;
    private InMemoryLocalTransactionLog transactionLog;
    private InMemoryLocalMessageStore messageStore;
    private InMemoryStockJournal stockJournal;
    private OrderTimeoutSchedule timeoutSchedule;
    private OrderTransactionExecutor executor;

    @BeforeEach
    void setUp() {
        orderRepository = new InMemoryOrderRepository();
        stockRepository = new InMemoryStockRepository();
        transactionLog = new InMemoryLocalTransactionLog(FIXED);
        stockRepository.seed(SKU, 10, 0);
        stockJournal = new InMemoryStockJournal();

        messageStore = new InMemoryLocalMessageStore(FIXED);
        timeoutSchedule = new OrderTimeoutSchedule(new ObjectMapper(),
                DelayLevel.MINUTES_30, 5, messageStore);

        executor = new OrderTransactionExecutor(orderRepository, stockRepository,
                transactionLog, stockJournal, new InMemoryUnitOfWork(), FIXED, timeoutSchedule);
    }

    private static PlaceOrderCommand cmd(String orderId, int quantity) {
        return new PlaceOrderCommand(orderId, USER, SKU, quantity, 19900L);
    }

    private SkuStock stock() {
        return stockRepository.find(SKU).orElseThrow();
    }

    // ------------------------------------------------------------------

    @Nested
    @DisplayName("COMMIT 分支")
    class Committed {

        @Test
        @DisplayName("库存充足时：订单落库 + 库存预扣 + 日志记 COMMITTED")
        void commitsEverything() {
            LocalTransactionState state = executor.execute(cmd("ORD-OK-1", 3));

            assertThat(state).isEqualTo(LocalTransactionState.COMMIT);

            OrderRecord order = orderRepository.find("ORD-OK-1").orElseThrow();
            assertThat(order.status()).isEqualTo(OrderStatus.CREATED);
            assertThat(order.quantity()).isEqualTo(3);
            assertThat(order.skuId()).isEqualTo(SKU);

            // 预扣而不是实扣：total 不变、reserved 增加。写错成实扣会让"未支付"的订单
            // 提前消耗掉总量，月底盘库时表现为"账上比仓库少一批货"。
            assertThat(stock().total()).isEqualTo(10);
            assertThat(stock().reserved()).isEqualTo(3);
            assertThat(stock().available()).isEqualTo(7);

            LocalTransactionLog.Entry entry = transactionLog.find("ORD-OK-1").orElseThrow();
            assertThat(entry.state()).isEqualTo(LocalTransactionState.COMMIT);
            assertThat(entry.cause()).isEqualTo(RollbackCause.NONE);
            assertThat(entry.committed()).isTrue();

            assertThat(executor.stats().committed()).isEqualTo(1);
            assertThat(executor.stats().rolledBack()).isZero();
        }

        @Test
        @DisplayName("关单消息在同一条本地事务里落表：INIT、档位与投递预算都写进了记录")
        void enqueuesTimeoutCloseInTheSameLocalTransaction() {
            assertThat(executor.execute(cmd("ORD-WITH-TIMEOUT", 2)))
                    .isEqualTo(LocalTransactionState.COMMIT);

            // 说明：断言与取值分开写。AssertJ 对 Optional 的 .as() 只在 assertThat(...) 之后可用，
            // 直接链在 Optional 上编译不过（找不到符号 as）—— 这是本文件上一版踩过的坑。
            assertThat(timeoutSchedule.findFor("ORD-WITH-TIMEOUT"))
                    .as("下单提交成功就必须有这条记录 —— 它就是「这一单该被自动关掉」的凭据。"
                            + "#25-4 的缺口之所以是缺口，正是因为这份凭据当时不存在")
                    .isPresent();
            LocalMessage message = timeoutSchedule.findFor("ORD-WITH-TIMEOUT").orElseThrow();

            assertThat(message.state())
                    .as("刚入表必须是待投递态：投递由中继做，执行器不碰 broker")
                    .isEqualTo(LocalMessageState.INIT);
            assertThat(message.topic()).isEqualTo(TradeTopics.ORDER_TIMEOUT);
            assertThat(message.bizKey())
                    .as("业务键就是订单号 —— 它同时是消费端幂等键与关单裁决的入参")
                    .isEqualTo("ORD-WITH-TIMEOUT");
            assertThat(message.delayLevel())
                    .as("业务延迟写在消息里、由 broker 执行。写成 0（普通消息）会让关单立刻发生，"
                            + "而现象是「用户刚下单就被取消」，且所有正向断言照样全绿")
                    .isEqualTo(DelayLevel.MINUTES_30);
            assertThat(message.maxAttempts())
                    .as("投递预算固化进消息：改配置不该追溯地判死在途消息")
                    .isEqualTo(5);
            assertThat(message.attempts()).isZero();
            assertThat(message.nextAttemptAt())
                    .as("入表即待投递 —— 这里不叠加业务延迟：业务延迟由 broker 执行，"
                            + "本地消息表上的时间只控制「什么时候重试投递动作」")
                    .isEqualTo(FIXED.instant());
        }

        @Test
        @DisplayName("同一订单被重复执行（重试/回查重放）不会重复扣库存，也不会多出一条关单消息")
        void idempotent() {
            PlaceOrderCommand command = cmd("ORD-IDEMPOTENT", 3);

            assertThat(executor.execute(command)).isEqualTo(LocalTransactionState.COMMIT);
            // 第二次：模拟 producer 重试或半消息被重放
            assertThat(executor.execute(command)).isEqualTo(LocalTransactionState.COMMIT);

            assertThat(stock().reserved())
                    .as("重复执行必须被本地事务日志拦住，否则库存会被扣两次 —— "
                            + "这类 bug 只在网络重试时出现，本地手工点一次永远测不出来")
                    .isEqualTo(3);
            assertThat(orderRepository.size()).isEqualTo(1);
            assertThat(messageStore.size())
                    .as("第二次执行在入口就返回了既有裁决，根本没走到入表那一步")
                    .isEqualTo(1);
            assertThat(executor.stats().committed())
                    .as("沿用已有裁决不算一次新的提交")
                    .isEqualTo(1);
        }
    }

    @Nested
    @DisplayName("ROLLBACK 分支")
    class RolledBack {

        @Test
        @DisplayName("库存不足：不写订单、不动库存、表里没有关单消息、日志带 STOCK_NOT_ENOUGH")
        void insufficientStock() {
            LocalTransactionState state = executor.execute(cmd("ORD-NO-STOCK", 11));

            assertThat(state).isEqualTo(LocalTransactionState.ROLLBACK);
            assertThat(orderRepository.find("ORD-NO-STOCK")).isEmpty();

            assertThat(stock().reserved())
                    .as("回滚后库存必须原样，差的这一件会让可售量凭空多出来")
                    .isZero();

            assertThat(messageStore.size())
                    .as("「同一条本地事务」的反向断言：订单没成立，关单消息就不该存在。"
                            + "少了这一条，入表动作被挪到事务之外（回到 #25-4 的写法）也测不出来")
                    .isZero();

            LocalTransactionLog.Entry entry = transactionLog.find("ORD-NO-STOCK").orElseThrow();
            assertThat(entry.state()).isEqualTo(LocalTransactionState.ROLLBACK);
            assertThat(entry.cause()).isEqualTo(RollbackCause.STOCK_NOT_ENOUGH);
            assertThat(entry.reason())
                    .as("回滚原因要能直接告诉用户'只剩几件'")
                    .contains("仅剩 10 件");
        }

        @Test
        @DisplayName("SKU 不存在：回滚并记 SKU_NOT_FOUND")
        void unknownSku() {
            LocalTransactionState state = executor.execute(
                    new PlaceOrderCommand("ORD-NO-SKU", USER, "SKU-NOT-EXIST", 1, 100L));

            assertThat(state).isEqualTo(LocalTransactionState.ROLLBACK);
            assertThat(orderRepository.find("ORD-NO-SKU")).isEmpty();
            assertThat(timeoutSchedule.findFor("ORD-NO-SKU")).isEmpty();
            assertThat(transactionLog.find("ORD-NO-SKU").orElseThrow().cause())
                    .isEqualTo(RollbackCause.SKU_NOT_FOUND);
        }

        @Test
        @DisplayName("入参不是下单命令：回滚且不产生任何数据")
        void badArgument() {
            LocalTransactionState state = executor.execute("这不是一个下单命令");

            assertThat(state).isEqualTo(LocalTransactionState.ROLLBACK);
            assertThat(orderRepository.size()).isZero();
            assertThat(stock().reserved()).isZero();
            assertThat(messageStore.size()).isZero();
        }
    }

    @Nested
    @DisplayName("写订单失败时的补偿")
    class Compensation {

        /** 模拟"订单表唯一键冲突/DB 拒绝"：库存已经预扣，订单写不进去。 */
        private static class FailingOrderRepository implements OrderRepository {
            @Override
            public void insert(OrderRecord order) {
                throw new IllegalStateException("模拟 duplicate key: " + order.orderId());
            }

            @Override
            public Optional<OrderRecord> find(String orderId) {
                return Optional.empty();
            }

            /**
             * 状态推进在下单链路里用不到（下单只 insert），但端口方法必须实现。
             *
             * <p>{@code #25-4} 给 {@link OrderRepository} 加上 {@code compareAndSetStatus} 时，
             * 这个类<b>立刻编译不过</b> —— 这正是"窄端口"的价值：接口一旦变宽，
             * 所有"自称实现了它"的东西都会当场暴露，而不是在某次真调用时才发现少了一段。
             * 这里直接抛异常而不是返回 false：本替身不该被用于状态推进，
             * 静默返回 false 会让"关单输给了谁"变成一个查不出的假象。
             */
            @Override
            public boolean compareAndSetStatus(String orderId, OrderStatus expected, OrderStatus target) {
                throw new UnsupportedOperationException(
                        "FailingOrderRepository 只用于模拟写订单失败，不支持状态推进");
            }
        }

        @Test
        @DisplayName("库存预扣成功但订单写失败：把预扣还回去，绝不留库存泄漏")
        void releasesReservationOnInsertFailure() {
            OrderTransactionExecutor failing = new OrderTransactionExecutor(
                    new FailingOrderRepository(), stockRepository, transactionLog, stockJournal,
                    new InMemoryUnitOfWork(), FIXED, timeoutSchedule);

            LocalTransactionState state = failing.execute(cmd("ORD-INSERT-FAIL", 4));

            assertThat(state).isEqualTo(LocalTransactionState.ROLLBACK);

            // 核心断言：预扣被归还。少了补偿这一行，这 4 件就会被一个不存在的订单永久占住 ——
            // 它在任何日志里都不会报错，只在盘点时表现为"库存少了 4 件"。
            assertThat(stock().reserved())
                    .as("订单没建成，预扣的 4 件必须原路返回")
                    .isZero();
            assertThat(stock().available()).isEqualTo(10);

            LocalTransactionLog.Entry entry = transactionLog.find("ORD-INSERT-FAIL").orElseThrow();
            assertThat(entry.cause()).isEqualTo(RollbackCause.ORDER_INSERT_FAILED);
            assertThat(entry.reason()).contains("duplicate key");

            assertThat(failing.stats().compensated()).isEqualTo(1);
        }

        @Test
        @DisplayName("订单写失败留下的孤儿关单消息：这是「宁可多、不可少」的代价，且方向安全")
        void orphanTimeoutCloseIsTheSafeDirection() {
            OrderTransactionExecutor failing = new OrderTransactionExecutor(
                    new FailingOrderRepository(), stockRepository, transactionLog, stockJournal,
                    new InMemoryUnitOfWork(), FIXED, timeoutSchedule);

            assertThat(failing.execute(cmd("ORD-ORPHAN", 4))).isEqualTo(LocalTransactionState.ROLLBACK);

            assertThat(timeoutSchedule.findFor("ORD-ORPHAN"))
                    .as("关单消息排在订单之前，所以订单写失败时它已经入表了 —— 内存实现没有回滚，"
                            + "留下的是一条孤儿。它是安全方向的失败：消费方读不到订单，"
                            + "会记为「订单不存在」并跳过（一条噪音记录）；"
                            + "反过来把消息排在订单之后，写失败就会重新打开 #25-4 的缺口"
                            + "（订单在、关单消息永远没有，库存被永久占用）。"
                            + "真 PG 同事务实现里这条分支不存在：两处写入要么都成、要么都不成")
                    .isPresent();
        }
    }

    @Nested
    @DisplayName("回查（check）")
    class Check {

        @Test
        @DisplayName("查不到记录时返回 UNKNOWN，绝不当成 ROLLBACK")
        void unknownWhenNoRecord() {
            assertThat(executor.check("ORD-NEVER-SEEN"))
                    .as("'查不到'与'确认失败'是两件事：前者要等下一次回查，后者才能丢弃半消息。"
                            + "把查不到当成 ROLLBACK，等于把暂时读不到的数据永久判死")
                    .isEqualTo(LocalTransactionState.UNKNOWN);
            assertThat(executor.stats().checks()).isEqualTo(1);
        }

        @Test
        @DisplayName("已提交的事务回查得到 COMMIT")
        void commitAfterExecute() {
            executor.execute(cmd("ORD-CHECK-OK", 1));

            assertThat(executor.check("ORD-CHECK-OK")).isEqualTo(LocalTransactionState.COMMIT);
        }

        @Test
        @DisplayName("已回滚的事务回查得到 ROLLBACK")
        void rollbackAfterExecute() {
            executor.execute(cmd("ORD-CHECK-NO", 99));

            assertThat(executor.check("ORD-CHECK-NO")).isEqualTo(LocalTransactionState.ROLLBACK);
        }
    }
}
