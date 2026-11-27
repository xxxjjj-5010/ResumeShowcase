package com.tradehub.app.order;

/**
 * 交易域用到的消息主题。
 *
 * <h2>为什么主题名要集中成常量，而不是散在各处写字符串</h2>
 * 主题名是<b>服务之间的契约</b>：发送方和消费方在两个不同进程、两个不同仓库里，
 * 唯一的关联就是这一串字符。写成裸字符串时，拼错不会有任何编译错误 ——
 * 表现为"消息发出去了，但消费者一直没动静"，而 broker 那边一切正常。
 *
 * <p>消费组名同理。这里把它们放在一起，是为了让"这个主题有几个消费组"
 * 一眼可见 —— 这个信息决定了扩容时该加消费者还是该加消费组：
 * 同一组内加实例是<b>分摊</b>消息，加一个新组是<b>复制</b>消息。
 */
public final class TradeTopics {

    private TradeTopics() {
    }

    /**
     * 订单已创建（事务消息）。
     *
     * <p>只有"下单成功"这一个时刻会发它。两个下游各自用独立消费组订阅：
     * <pre>
     *   库存：把预扣确认下来（写扣减流水）
     *   营销：发券 / 记录优惠占用
     * </pre>
     * 用事务消息而不是普通消息，是因为"订单落库"与"下游收到通知"必须同生共死：
     * 订单没创建成功却通知了库存，库存就会为一个不存在的订单扣货。
     */
    public static final String ORDER_CREATED = "TRADE_ORDER_CREATED";

    /**
     * 订单超时关单（延迟消息）。
     *
     * <p>下单成功时按 {@code DelayLevel.MINUTES_30} 排定一条延迟消息；30 分钟后它才被投递，
     * 消费方据此判断"这一单还停在待支付吗"，是则关单并归还库存与优惠占用。
     *
     * <h2>为什么用延迟消息，而不是定时扫表</h2>
     * 扫表方案（每分钟 {@code SELECT ... WHERE status='CREATED' AND created_at < now() - 30m}）
     * 有两个天然缺陷：① 关单时刻的精度受扫描周期限制，且表越大越慢；
     * ② 它在数据库上叠加了一条<b>随订单量线性增长</b>的周期性全表压力，
     * 而这条压力与"这一分钟到底有没有订单要关"无关。
     *
     * <p>延迟消息把"这一单 30 分钟后要做什么"变成一条<b>与订单量同阶一次</b>的写入，
     * broker 按档位批量投递，压力与"到期量"成正比而不是与"总量"成正比。
     *
     * <p>⚠️ 代价是：延迟消息与本地事务无法原子，所以"订单已创建但关单消息没排上"是一个
     * 真实可能的中间态。它由本地消息表（#25-5）兜住 —— 关单消息与订单在<b>同一个本地事务</b>里
     * 落成一条 {@code INIT} 记录（见 {@code OrderTimeoutSchedule} 与 {@code OrderTransactionExecutor}），
     * 投递交给中继重投。所以本主题的消息<b>不允许</b>被业务代码直接 {@code sendDelay}
     * 发出去，唯一出口是那条记录。
     *
     * <p>为什么不用"延迟 + 事务消息"一步到位：RocketMQ 4.9.x 不支持两者叠加 ——
     * 延迟机制要先把消息改写投递时间再投进定时主题，与半消息的可见性控制相互矛盾。
     * 这正是本地消息表在这个场景里不可替代的原因（不是"顺手也写一个"）。
     */
    public static final String ORDER_TIMEOUT = "TRADE_ORDER_TIMEOUT";

    /** 消费组：库存侧。 */
    public static final String GROUP_STOCK = "tradehub-stock-consumer";

    /** 消费组：营销侧。 */
    public static final String GROUP_PROMO = "tradehub-promo-consumer";

    /**
     * 消费组：超时关单侧。
     *
     * <p>它<b>独占</b>一个消费组，而不是和库存/营销共用一个组：
     * 关单是一个"必须有人执行，且执行一次就够"的动作。若与别的组共用，
     * 消息会被分摊出去 —— 表现为"一部分订单永远不会被关单"，而另一部分被关两次。
     * 两种症状都会出现，且随流量分布随机，属于最难查的一类。
     */
    public static final String GROUP_TIMEOUT = "tradehub-timeout-consumer";

    /** 标签：下单成功后即时下发（非延迟）。预留 tag 过滤能力，当前消费方全量订阅。 */
    public static final String TAG_ORDER_CREATED = "CREATED";

    /** 标签：超时关单（延迟投递）。 */
    public static final String TAG_TIMEOUT = "TIMEOUT";

    /** 通配标签。 */
    public static final String TAG_ANY = "*";
}
