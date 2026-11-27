package com.tradehub.app.order;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tradehub.app.config.OrderTimeoutProperties;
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
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Clock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 超时关单的<b>契约与配置边界</b>测试。
 *
 * <h2>为什么这些"边角"值得单独一个测试类</h2>
 * 本轮的五个缺陷里有两个是把参数一路透传到 <b>broker</b> 才会暴露的
 * （越界档位被当成 1 秒、{@code @Bean} 返回类型决定了 Bean 类型）。
 * 它们的共同点是：<b>编译器管不到，运行时又安静</b>。
 *
 * <p>越是这种地方，越需要把"错的时候应当发生什么"写成断言。所以这里覆盖三件事：
 * <ol>
 *   <li>{@link DelayLevelTable} —— 档位表是<b>协议的一部分</b>，不是配置；</li>
 *   <li>{@link ConfigurationGuards} —— 非法档位必须<b>在装配期失败</b>，
 *       因为静默兜底出来的结果是错的（1 秒关单）；</li>
 *   <li>{@link MessageContract} —— 消息体的向后兼容与"读不懂就重投"的分界。</li>
 * </ol>
 */
class OrderTimeoutContractTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    // ------------------------------------------------------------------

    @Nested
    @DisplayName("延迟档位表：它是 broker 协议的一部分，不是配置")
    class DelayLevelTable {

        @Test
        @DisplayName("生产档位 16 对应 30 分钟，且日志文案是 '30m' 而不是裸数字")
        void productionLevelIsThirtyMinutes() {
            assertThat(DelayLevel.MINUTES_30).isEqualTo(16);
            assertThat(DelayLevel.describe(DelayLevel.MINUTES_30)).isEqualTo("30m");
            assertThat(DelayLevel.millisOf(DelayLevel.MINUTES_30)).contains(30 * 60 * 1000L);
        }

        @Test
        @DisplayName("合法区间是 1..18，越界既不加也不减")
        void validityWindowIsInclusive() {
            assertThat(DelayLevel.isValid(0)).isFalse();
            assertThat(DelayLevel.isValid(1)).isTrue();
            assertThat(DelayLevel.isValid(18)).isTrue();
            assertThat(DelayLevel.isValid(19)).isFalse();
            assertThat(DelayLevel.isValid(-1)).isFalse();
        }

        @Test
        @DisplayName("越界的文案必须点出 broker 会静默按 1 秒处理 —— 这是排障时唯一的线索")
        void rangeErrorExplainsTheSilentDowngrade() {
            String message = DelayLevel.rangeError(19);
            assertThat(message).contains("1").contains("18").contains("19");
            assertThat(message)
                    .as("若这句话丢了，下次有人配了 19 就只会看到'档位非法'，"
                            + "完全想不到线上症状是'下单 1 秒后订单被取消'")
                    .contains("静默");
        }

        @Test
        @DisplayName("未定义的档位在日志里降级成 unknown(N)，而不是抛异常")
        void unknownLevelDoesNotBreakLogging() {
            assertThat(DelayLevel.describe(99)).isEqualTo("unknown(99)");
            assertThat(DelayLevel.millisOf(99)).isEmpty();
        }
    }

    // ------------------------------------------------------------------

    @Nested
    @DisplayName("配置守卫：非法档位必须在装配期炸掉，不许兜底")
    class ConfigurationGuards {

        @Test
        @DisplayName("未配置时用默认档位 30m")
        void missingConfigFallsBackToThirtyMinutes() {
            assertThat(new OrderTimeoutProperties(null).requireValidDelayLevel())
                    .isEqualTo(DelayLevel.MINUTES_30);
        }

        @Test
        @DisplayName("显式配置的合法档位被原样采纳")
        void explicitValidLevelWins() {
            assertThat(new OrderTimeoutProperties(DelayLevel.SECONDS_1).requireValidDelayLevel())
                    .isEqualTo(DelayLevel.SECONDS_1);
        }

        @Test
        @DisplayName("配成 0：报错信息要点出'这通常意味着没有配置源'，而不是只说'必须在 1..18'")
        void zeroIsReportedAsMissingConfigNotAsBadValue() {
            assertThatThrownBy(() -> new OrderTimeoutProperties(0).requireValidDelayLevel())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("0")
                    .hasMessageContaining("没有配置源");
        }

        @Test
        @DisplayName("越界（19 / -1）同样拒绝启动")
        void outOfRangeIsRejected() {
            assertThatThrownBy(() -> new OrderTimeoutProperties(19).requireValidDelayLevel())
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> new OrderTimeoutProperties(-1).requireValidDelayLevel())
                    .isInstanceOf(IllegalStateException.class);
        }

        @Test
        @DisplayName("下单链路自己的对象也把非法档位挡住（不能只靠配置层）")
        void timeoutScheduleGuardsTheLevelToo() {
            // #25-5 之后档位的落点变了：它不再是"下单服务发消息时用的参数"，
            // 而是 OrderTimeoutSchedule 的属性 —— 关单消息在本地事务里落表，
            // 落表发生在执行器里，业务代码已不允许出现 sendDelay。
            // 所以守卫也必须跟着落到这个对象上，否则"配置层挡住了"就只是最后一道防线。
            InMemoryLocalMessageStore store = new InMemoryLocalMessageStore(Clock.systemUTC());
            assertThatThrownBy(() -> new OrderTimeoutSchedule(MAPPER, 19, 5, store))
                    .as("配置层被绕过时（测试里直接 new、将来多一个调用方）这里必须还是拦住；"
                            + "19 会被 broker 静默按 1 秒处理 → 用户刚下完单订单就被取消")
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("18");
            assertThatThrownBy(() -> new OrderTimeoutSchedule(MAPPER, 0, 5, store))
                    .as("0 不是合法档位（可直译成'没有配置源'）").isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new OrderTimeoutSchedule(MAPPER, DelayLevel.MINUTES_30, 0, store))
                    .as("maxAttempts=0 会造出一条永远不会被投递的消息").isInstanceOf(IllegalArgumentException.class);

            // 合法构造必须通过，且下单服务把它原样透传出来 —— 否则上面"挡住了非法档位"
            // 可能只是因为构造函数拒绝了所有输入（那种守卫是假的）。
            OrderTimeoutSchedule schedule = new OrderTimeoutSchedule(MAPPER, DelayLevel.SECONDS_1, 5, store);
            InProcessMessageBus bus = newBus();
            try {
                OrderPlacementService service = new OrderPlacementService(bus,
                        OrderNoGenerator.forSingleInstance(new OrderNoGenerator.ShardSpec(2, 2)),
                        new InMemoryOrderRepository(), new InMemoryLocalTransactionLog(), MAPPER,
                        schedule, new LocalMessageRelay(store, bus, RetryPolicy.defaults(),
                        Clock.systemUTC(), 200));
                assertThat(service.timeoutDelayLevel())
                        .as("自检端点上看到的档位必须就是消息真正落表时用的那个档位")
                        .isEqualTo(DelayLevel.SECONDS_1);
            } finally {
                bus.destroy();
            }
        }
    }

    // ------------------------------------------------------------------

    @Nested
    @DisplayName("消息体契约：向后兼容，但读不懂不装懂")
    class MessageContract {

        @Test
        @DisplayName("发送方多加了字段，消费方照常解析（跨版本升级不能整条链路失败）")
        void unknownFieldsAreIgnored() throws JsonProcessingException {
            OrderTimeoutMessage parsed = MAPPER.readValue(
                    "{\"orderId\":\"O-1\",\"traceId\":\"t-9\",\"retryHint\":3}",
                    OrderTimeoutMessage.class);
            assertThat(parsed.orderId()).isEqualTo("O-1");
        }

        @Test
        @DisplayName("缺少 orderId 的消息体必须解析失败，而不是解析成一个 orderId=null 的'合法'消息")
        void missingOrderIdFailsToParse() {
            // 接受两种形态：Jackson 通常把 Creator 抛出的异常包成 JsonProcessingException，
            // 个别版本会原样抛出。两者都表示"解析失败"，消费方的 catch 也都覆盖（见 OrderTimeoutCloseConsumer）。
            assertThatThrownBy(() -> MAPPER.readValue("{\"oops\":true}", OrderTimeoutMessage.class))
                    .as("解析成 null 会让下游去查一个 null 订单号（内存实现直接抛 NPE），"
                            + "而真正的问题是'发送方与消费方契约对不上'")
                    .isInstanceOfAny(JsonProcessingException.class, IllegalArgumentException.class);
        }

        @Test
        @DisplayName("空白的 orderId 在构造期就被拒绝")
        void blankOrderIdIsRejectedAtConstruction() {
            assertThatThrownBy(() -> new OrderTimeoutMessage("  "))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new OrderTimeoutMessage(null))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("消费方的 ACK 边界：业务结局一律 ACK，只有读不懂才重投")
        void ackBoundaryIsBusinessOutcomeVsUnreadableBody() {
            InProcessMessageBus bus = newBus();
            try {
                InMemoryOrderRepository orders = new InMemoryOrderRepository();
                OrderTimeoutCloseService closeService = new OrderTimeoutCloseService(orders,
                        new InMemoryStockRepository(), new InMemoryCouponHoldRepository(),
                        new InMemoryStockJournal(), new InMemoryUnitOfWork(), null);
                OrderTimeoutCloseConsumer consumer = new OrderTimeoutCloseConsumer(closeService, bus, MAPPER);

                assertThat(consumer.onMessage("T", "O-NOPE", "{\"orderId\":\"O-NOPE\"}"))
                        .as("订单不存在是<b>一次被正确处理完的业务结局</b>，不是处理失败 —— "
                                + "重投一万次结果也一样，只会把 broker 的重试额度烧掉")
                        .isTrue();
                assertThat(closeService.stats().orderMissing()).isEqualTo(1);

                assertThat(consumer.onMessage("T", "O-BAD", "not-json-at-all"))
                        .as("读不懂才重投：它不是'处理失败'，而是'这条消息我读不懂'，"
                                + "让它走完重试进死信比静默丢弃更容易被人发现")
                        .isFalse();
                assertThat(consumer.unparsableCount()).isEqualTo(1);
                assertThat(consumer.receivedCount()).isEqualTo(2);
            } finally {
                bus.destroy();
            }
        }
    }

    // ------------------------------------------------------------------

    private InProcessMessageBus newBus() {
        // 执行器需要一个 schedule（#25-5：关单消息在本地事务里入表）。
        // 本方法建的总线在本测试里只被当作"一个可投递的对象"用，不会真的走下单事务，
        // 所以这里的档位取默认 30m 即可。
        InMemoryLocalMessageStore store = new InMemoryLocalMessageStore(Clock.systemUTC());
        OrderTimeoutSchedule schedule = new OrderTimeoutSchedule(MAPPER, DelayLevel.MINUTES_30, 5, store);
        return new InProcessMessageBus(
                new OrderTransactionExecutor(new InMemoryOrderRepository(),
                        new InMemoryStockRepository(), new InMemoryLocalTransactionLog(),
                        new InMemoryStockJournal(), new InMemoryUnitOfWork(), null, schedule),
                3, 20L, 3);
    }
}
