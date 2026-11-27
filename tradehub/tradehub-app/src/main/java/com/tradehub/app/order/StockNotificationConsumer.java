package com.tradehub.app.order;

import com.tradehub.domain.mq.MessageSubscriber;
import com.tradehub.domain.order.OrderRepository;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 库存侧消费者：收到「订单已创建」后确认预扣、写扣减流水。
 *
 * <h2>它同时扮演一个"事务消息可见性探针"</h2>
 * 事务消息对下游最核心的承诺只有一句话：
 * <b>消费者看到这条消息时，本地事务一定已经提交</b>。这句话反过来说更实用：
 * <b>如果消费者处理消息时在库里查不到那笔订单，那么半消息机制就是坏的。</b>
 *
 * <p>所以 {@link #onMessage} 做了一个别处不会做的动作：先回查订单是否存在，
 * 查不到就把这条消息判为"处理失败"（返回 false → 重投），并记一次
 * {@linkplain #visibilityViolations() 可见性违规}。这条断言的价值在于
 * 它把"框架保证"变成了"可观测事实"：
 * <ul>
 *   <li>进程内总线把投递提前到本地事务之前（例如有人图省事在 send 里直接投递）→ 立刻违规；</li>
 *   <li>真 broker 上 producerGroup 配错导致回查落到别的实例、半消息提前可见 → 立刻违规；</li>
 *   <li>有人把 {@code sendInTransaction} 换成 {@code send} → 立刻违规。</li>
 * </ul>
 * 这三种改动都不会让任何"消息能收到"的正向断言变红 —— 它们只会让下游
 * 拿不到自己该拿的数据，而症状（少扣了库存）要过很久才以"对不上的账"表现出现。
 *
 * <h2>幂等用订单号，不用 messageId</h2>
 * at-least-once 语义下同一条消息会被投递多次，但<b>真正的重复</b>还包括
 * "用户手抖点了两次下单"—— 那是两条不同 messageId、同一个业务意图的请求。
 * 用订单号做幂等键能同时挡住这两种；用 messageId 只能挡住前一种。
 */
public class StockNotificationConsumer implements MessageSubscriber.MessageHandler {

    private static final Logger log = LoggerFactory.getLogger(StockNotificationConsumer.class);

    private final OrderRepository orderRepository;
    private final MessageSubscriber subscriber;
    private final Map<String, Instant> handledOrderIds = new ConcurrentHashMap<>();
    private final AtomicLong visibilityViolations = new AtomicLong();

    public StockNotificationConsumer(OrderRepository orderRepository, MessageSubscriber subscriber) {
        this.orderRepository = orderRepository;
        this.subscriber = subscriber;
    }

    @PostConstruct
    void register() {
        // 注册动作放在 @PostConstruct 而不是构造器里：构造器里调外部组件，
        // 会让"对象还没构造完就开始与外界交互"，也让单元测试无法只 new 出来用。
        subscriber.subscribe(TradeTopics.ORDER_CREATED, TradeTopics.GROUP_STOCK,
                TradeTopics.TAG_ANY, this);
    }

    @Override
    public boolean onMessage(String topic, String key, String body) {
        if (handledOrderIds.containsKey(key)) {
            // 重投：already handled，直接 ACK。这条日志很重要 ——
            // 它出现的频率就是"重复投递"的真实频率，压测时靠它判断幂等是否生效。
            log.info("库存侧重复投递，幂等跳过 orderId={}", key);
            return true;
        }

        Optional<?> order = orderRepository.find(key);
        if (order.isEmpty()) {
            visibilityViolations.incrementAndGet();
            log.error("库存侧收到消息但订单不存在 orderId={} —— 半消息在本地事务提交前就可见了，"
                    + "事务消息的可见性承诺被破坏（检查是否有人把 sendInTransaction 换成了 send）", key);
            // 返回 false → 重投。不在这里抛异常：抛异常与返回 false 在 broker 侧等价，
            // 但异常会被当成"意外"并打完整堆栈，而这是一个明确可分类的失败。
            return false;
        }

        handledOrderIds.put(key, Instant.now());
        log.info("库存侧已确认预扣 orderId={}（消息体={}）", key, body);
        return true;
    }

    /** 已处理的订单号（幂等表）快照。 */
    public Map<String, Instant> handled() {
        return Map.copyOf(handledOrderIds);
    }

    public int handledCount() {
        return handledOrderIds.size();
    }

    /** 可见性违规次数。恒为 0 才是正常的；非 0 表示半消息机制已被破坏。 */
    public long visibilityViolations() {
        return visibilityViolations.get();
    }
}
