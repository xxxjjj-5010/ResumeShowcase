package com.tradehub.app.order;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tradehub.domain.mq.MessageSubscriber;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.atomic.AtomicLong;

/**
 * 超时关单消费者：收到延迟消息后交给 {@link OrderTimeoutCloseService} 裁决。
 *
 * <h2>它几乎什么都不做，这是对的</h2>
 * 解析消息体 → 调一个方法 → 决定 ACK 还是重投。所有业务判断都在 Service 里，
 * 因为那些判断必须能被单测直接驱动（不需要起总线、不需要造消息）。
 * 消费者如果自己也判断业务，就会出现"同一规则两处实现"，而它们注定会漂移。
 *
 * <h2>为什么<b>不</b>在这里做消费端幂等表</h2>
 * 库存侧与营销侧都有一张内存幂等表（它们是"登记型"动作，没有天然幂等键）。
 * 关单不一样：它的幂等键就是<b>订单状态本身</b> ——
 * 只要消息再次到达，Service 会读到 {@code CANCELLED} 并归入
 * {@link OrderTimeoutCloseService.CloseOutcome#SKIPPED_ALREADY_CLOSED}。
 *
 * <p>所以这里刻意<B>不加</B>内存去重表：
 * <ul>
 *   <li>去重表一重启就失效，它提供的"幂等"是假的，真正的保证来自状态机 CAS；</li>
 *   <li>加了它之后第二次投递会被静默吃掉，{@code skippedAlreadyClosed} 永远是 0 ——
 *       于是"重复投递确实被幂等挡住了"这件事<b>在证据上消失了</b>，
 *       而它恰恰是本轮要证明的东西。</li>
 * </ul>
 * 换句话说：这里少写一层，换来的是"幂等性是可观测的"。
 *
 * <h2>ACK 与重投的边界</h2>
 * <ul>
 *   <li>业务结局（关单/放弃/幂等跳过/订单不存在）一律 <b>ACK</b> —— 它们都是"这条消息已被正确处理完"，
 *       重投一万次结果也一样；</li>
 *   <li>只有<b>消息体无法解析</b>才返回重投。它不是"处理失败"，而是"这条消息我读不懂"，
 *       让它按重试策略走完并进死信，比在这里静默丢弃更容易被人发现（死信是有观众的）。</li>
 * </ul>
 */
public class OrderTimeoutCloseConsumer implements MessageSubscriber.MessageHandler {

    private static final Logger log = LoggerFactory.getLogger(OrderTimeoutCloseConsumer.class);

    private final OrderTimeoutCloseService closeService;
    private final MessageSubscriber subscriber;
    private final ObjectMapper objectMapper;

    private final AtomicLong received = new AtomicLong();
    private final AtomicLong unparsable = new AtomicLong();

    public OrderTimeoutCloseConsumer(OrderTimeoutCloseService closeService,
                                     MessageSubscriber subscriber,
                                     ObjectMapper objectMapper) {
        this.closeService = closeService;
        this.subscriber = subscriber;
        this.objectMapper = objectMapper;
    }

    @PostConstruct
    void register() {
        // 独立消费组：见 TradeTopics.GROUP_TIMEOUT 的注释（共用组会把关单动作"分摊"掉）。
        subscriber.subscribe(TradeTopics.ORDER_TIMEOUT, TradeTopics.GROUP_TIMEOUT,
                TradeTopics.TAG_ANY, this);
    }

    @Override
    public boolean onMessage(String topic, String key, String body) {
        received.incrementAndGet();

        OrderTimeoutMessage message;
        try {
            message = objectMapper.readValue(body, OrderTimeoutMessage.class);
        } catch (JsonProcessingException | IllegalArgumentException e) {
            unparsable.incrementAndGet();
            log.error("超时关单消息体无法解析，判为处理失败并重投（走完重试后进死信）key={} body={}", key, body, e);
            return false;
        }

        // 用消息体里的订单号而不是 key：两者此刻应当相同，但"应当相同"不是"一定相同"。
        // 若某次发送把 key 与 body 写岔了，用 key 会去关一张错误的订单 —— 而用 body
        // 至少和 Service 接下来的读是同一个订单号，不会出现"读了 A、关了 B"。
        // 消息体的订单号同时是 Service 侧的幂等键，所以这里的选择必须是它。
        OrderTimeoutCloseService.CloseReport report = closeService.closeIfTimedOut(message.orderId());
        log.info("超时关单裁决 orderId={} outcome={} 状态 {} -> {} —— 库存：{}；优惠：{}",
                report.orderId(), report.outcome(), report.statusBefore(), report.statusAfter(),
                report.stockDetail(), report.couponDetail());
        return true;
    }

    /** 收到的延迟消息条数（含重复投递）。 */
    public long receivedCount() {
        return received.get();
    }

    /** 无法解析的消息条数（>0 说明发送方与消费方的契约已经对不上）。 */
    public long unparsableCount() {
        return unparsable.get();
    }
}
