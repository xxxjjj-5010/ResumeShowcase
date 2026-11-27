package com.tradehub.app.order;

import com.tradehub.domain.mq.MessageSubscriber;
import com.tradehub.domain.order.OrderRecord;
import com.tradehub.domain.order.OrderRepository;
import com.tradehub.domain.promo.CouponHold;
import com.tradehub.domain.promo.CouponHoldRepository;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 营销侧消费者：收到「订单已创建」后登记优惠占用 / 下发权益券。
 *
 * <h2>它与库存侧是"不同消费组"，不是"同一个组的第二个实例"</h2>
 * <pre>
 *   同一个消费组 → 消息被<b>分摊</b>（库存收到就没有营销，反之亦然）
 *   不同消费组   → 消息被<b>复制</b>（两边各自收到完整一份）
 * </pre>
 * 这两行是消息队列里最容易搞错、后果又最不对称的一处配置：
 * 该复制时写成了分摊，症状是"一半订单没发券"，而且它随流量分布随机出现，
 * 极难复现。所以两个消费组名写在 {@link TradeTopics} 里并列摆着，
 * 改的人至少得先看一眼另一个是什么。
 *
 * <h2>这里为什么也要读订单</h2>
 * 券的面额依赖订单实付金额，所以读订单是业务必需，不是为了做探针。
 * 但读不到时同样是一次可见性违规 —— 顺手记下来，多一个免费的哨兵。
 * 当"需要订单数据"和"需要验证可见性"恰好是同一个动作时，
 * 这个验证就是零成本的，没有理由不做。
 *
 * <h2>本轮的改动：占用必须<b>落成一条可查询的记录</b>，而不只是一条日志</h2>
 * #25-3 时这里做的是 {@code grantedOrderIds.put(key, Instant.now())} 加一行"已登记优惠占用"的日志 ——
 * 而那条日志是<b>写给</b>人看的，不是给程序读的。到了超时关单那一刻要回答
 * "这一单到底占了多少、还该不该还"，日志是答不上来的：它没有主键、没有状态、没法查。
 *
 * <p>所以这里多了一次 {@link CouponHoldRepository#save}：占用被写成一份
 * {@link CouponHold}（{@code HELD} → 可被关单改为 {@code RELEASED}）。
 * 幂等表 {@code grantedOrderIds} 仍然保留，但职责变了 —— 它不再"代表"占用，
 * 只负责挡住重复投递。这两件事分开之后，"重复投递"与"重复释放"就是两个独立的可观测事实。
 *
 * <p>⚠️ 时序上仍是"下单在前、占券在后"：消费者是事务消息的下游，
 * 它看到消息时订单必定已落库。所以关单读到的占用状态与订单状态是自洽的 ——
 * 不会出现"订单还没建、券已经占住"从而永远还不掉的情况（那才是真正的资损）。
 */
public class CouponNotificationConsumer implements MessageSubscriber.MessageHandler {

    private static final Logger log = LoggerFactory.getLogger(CouponNotificationConsumer.class);

    private final OrderRepository orderRepository;
    private final CouponHoldRepository couponHoldRepository;
    private final MessageSubscriber subscriber;
    private final Map<String, Instant> grantedOrderIds = new ConcurrentHashMap<>();

    public CouponNotificationConsumer(OrderRepository orderRepository,
                                      CouponHoldRepository couponHoldRepository,
                                      MessageSubscriber subscriber) {
        this.orderRepository = orderRepository;
        this.couponHoldRepository = couponHoldRepository;
        this.subscriber = subscriber;
    }

    @PostConstruct
    void register() {
        subscriber.subscribe(TradeTopics.ORDER_CREATED, TradeTopics.GROUP_PROMO,
                TradeTopics.TAG_ANY, this);
    }

    @Override
    public boolean onMessage(String topic, String key, String body) {
        if (grantedOrderIds.containsKey(key)) {
            log.info("营销侧重复投递，幂等跳过 orderId={}", key);
            return true;
        }

        Optional<OrderRecord> order = orderRepository.find(key);
        if (order.isEmpty()) {
            log.error("营销侧收到消息但订单不存在 orderId={} —— 可见性承诺被破坏，判为处理失败并重投", key);
            return false;
        }

        long amountCents = order.get().amountCents();

        // 写占用记录。金额取订单实付金额（返券按实付计算），状态固定 HELD。
        // 这一步是"占券"这件事的唯一落点：关单侧能不能把券还回去，
        // 完全取决于这里有没有写成功 —— 所以它不能只是日志。
        couponHoldRepository.save(CouponHold.held(key, amountCents));

        grantedOrderIds.put(key, Instant.now());
        log.info("营销侧已登记优惠占用 orderId={} amountCents={} state=HELD（返券按实付金额计算，"
                + "该占用可被超时关单释放）", key, amountCents);
        return true;
    }

    public int grantedCount() {
        return grantedOrderIds.size();
    }

    public List<String> grantedOrderIds() {
        return grantedOrderIds.keySet().stream().sorted().toList();
    }
}
