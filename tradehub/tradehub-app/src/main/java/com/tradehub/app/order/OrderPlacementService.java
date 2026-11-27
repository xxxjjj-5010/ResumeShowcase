package com.tradehub.app.order;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tradehub.app.mq.local.LocalMessageRelay;
import com.tradehub.common.exception.BizException;
import com.tradehub.common.exception.TradeErrorCode;
import com.tradehub.domain.mq.DelayLevel;
import com.tradehub.domain.mq.LocalTransactionLog;
import com.tradehub.domain.mq.LocalTransactionState;
import com.tradehub.domain.mq.MessagePublisher;
import com.tradehub.domain.mq.SendReceipt;
import com.tradehub.domain.order.OrderNoGenerator;
import com.tradehub.domain.order.OrderRecord;
import com.tradehub.domain.order.OrderRepository;
import com.tradehub.domain.order.PlaceOrderCommand;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Optional;

/**
 * 下单用例（应用服务）。
 *
 * <h2>它做的事情少得可疑，这正是对的</h2>
 * <pre>
 *   1. 生成订单号
 *   2. 组装消息体
 *   3. 调 sendInTransaction（一个方法，把"半消息 + 本地事务 + 回查"整条链交给 MQ 端口）
 *   4. 把回执翻译成结果
 *   5. 提交之后，把关单消息踢一脚（#25-5）
 * </pre>
 * 没有"先查库存再下单"、没有"先写订单再发消息"。这两件事看起来更直观，
 * 但它们都会把一个本来由框架解决的问题（本地事务与消息投递的原子性）
 * 变成一段需要靠代码注释维持的默契。这里刻意什么都不做，
 * 是因为<b>正确的顺序不是一个顺序，而是一个机制</b>。
 *
 * <h2>为什么它不自己写订单/扣库存</h2>
 * 那些动作在 {@link OrderTransactionExecutor} 里 —— 它们必须发生在
 * <b>broker 已经收下半消息之后、裁决之前</b>这个窗口里。
 * 如果在这里写订单，那么"订单写成功但半消息没发出去"就会变成一个真实可能的中间态，
 * 而它只能靠补偿任务兜底。让执行器去写，这个窗口由 broker 保证。
 *
 * <h2>它额外负责一件事：把关单消息踢出去（注意：不再是"发出去"）</h2>
 * 下单成功之后（<b>且只有成功之后</b>）它调用 {@link LocalMessageRelay#deliverOne(String)}，
 * 让中继把那条<b>已经在同一事务里落表的</b> {@code INIT} 关单消息立刻投一次。
 *
 * <h3>#25-4 的缺口在这里被闭合（这段是本轮最该读的一段）</h3>
 * 第 #25-4 轮由本类直接 {@code publisher.sendDelay(...)}，而那次发送发生在本地事务
 * <b>提交之后</b>。于是存在一个真实窗口：进程恰好死在"提交成功"与"消息发出去"之间 ——
 * 订单永远不会被自动关单，库存被永久占用，而且<b>没有任何记录能证明这条消息本该存在</b>。
 *
 * <p>现在这条消息由 {@link OrderTransactionExecutor} 在本地事务里写成 {@code INIT} 记录，
 * 所以"这一单该被关"与"这一单存在"共享同一个原子性。本类剩下的动作只是<b>催一下</b>：
 * 投得出去 → 用户在下单响应的瞬间就能在自检端点上看到"超时关单已排定"（#25-4 的
 * 43 条断言正是看这一点）；投不出去 → 记录还躺在表里，定时扫描会重投，<b>不会丢</b>。
 *
 * <h3>为什么 {@code sendInTransaction} 仍然直接调 publisher，而关单消息不能</h3>
 * 两种消息用两种不同的原子性机制，不是双标：
 * <ul>
 *   <li><b>下单通知</b>（{@code ORDER_CREATED}）是即时消息，RocketMQ 的事务消息
 *       恰好提供"半消息 + 本地事务 + 回查"这套原子性，用它就是最合适的；</li>
 *   <li><b>关单通知</b>是延迟消息，而 RocketMQ 4.9.x <b>不支持"延迟 + 事务"叠加</b> ——
 *       延迟机制本身要先把消息改写投递时间再进定时主题，与半消息的可见性控制相互矛盾。
 *       所以它只能用本地消息表来获得原子性，落表之后由中继统一投递。</li>
 * </ul>
 * 结论：{@code ORDER_CREATED} 直接交给 MQ 端口，{@code ORDER_TIMEOUT} 一律走本地消息表。
 * 业务代码里<b>不允许</b>再出现 {@code sendDelay} 调用 —— 一旦允许，就会有人写下
 * "先提交订单、再发延迟消息"，缺口原样回来。
 */
public class OrderPlacementService {

    private static final Logger log = LoggerFactory.getLogger(OrderPlacementService.class);

    private final MessagePublisher publisher;
    private final OrderNoGenerator orderNoGenerator;
    private final OrderRepository orderRepository;
    private final LocalTransactionLog transactionLog;
    private final ObjectMapper objectMapper;

    /** 关单消息的规格与观测入口（延迟档位、消息 ID 方案、排单统计都收在这里）。 */
    private final OrderTimeoutSchedule timeoutSchedule;

    /** 本地消息表的中继：唯一会调用 publisher 发关单消息的地方。 */
    private final LocalMessageRelay timeoutRelay;

    public OrderPlacementService(MessagePublisher publisher,
                                 OrderNoGenerator orderNoGenerator,
                                 OrderRepository orderRepository,
                                 LocalTransactionLog transactionLog,
                                 ObjectMapper objectMapper,
                                 OrderTimeoutSchedule timeoutSchedule,
                                 LocalMessageRelay timeoutRelay) {
        this.publisher = publisher;
        this.orderNoGenerator = orderNoGenerator;
        this.orderRepository = orderRepository;
        this.transactionLog = transactionLog;
        this.objectMapper = objectMapper;
        this.timeoutSchedule = timeoutSchedule;
        this.timeoutRelay = timeoutRelay;
    }

    /**
     * 下单。
     *
     * <p>返回 {@link PlaceOrderResult} 而不是抛异常：因为"半消息被回滚丢弃"
     * 是一次<b>成功的裁决</b>，不是异常 —— 它带着明确的订单号与原因。
     * 把结果和异常都用来表达失败，会让调用方必须写两套处理逻辑，
     * 而通常只有一套会被真正写好。业务错误码由 {@link PlaceOrderResult#errorCode()} 给出，
     * Web 层据此决定 HTTP 状态。
     */
    public PlaceOrderResult place(String userId, String skuId, int quantity, long amountCents) {
        String orderId = orderNoGenerator.next(userId);
        PlaceOrderCommand command = new PlaceOrderCommand(orderId, userId, skuId, quantity, amountCents);
        String body = serialize(new OrderCreatedMessage(orderId, userId, skuId, quantity,
                amountCents, "CREATED"));

        log.info("受理下单 orderId={} user={} sku={} qty={} amountCents={}",
                orderId, userId, skuId, quantity, amountCents);

        SendReceipt receipt = publisher.sendInTransaction(
                TradeTopics.ORDER_CREATED, orderId, body, command);

        if (receipt.accepted()) {
            // 只在这一支催关单消息：被回滚的订单根本不存在，而它的事务里也就没有落那条消息
            // （执行器在回滚路径上根本不会走到入表那一步），所以这里"催"不到任何东西。
            kickTimeoutClose(orderId);
            return new PlaceOrderResult(orderId, true, receipt.messageId(), receipt.detail(), null);
        }

        // 未被受理时，原因有两种，必须区分开：
        //   a) 本地事务回滚了（业务拒绝）→ 原因在本地事务日志里，可以精确到"仅剩 N 件"
        //   b) 半消息压根没到 broker（网络问题）→ 日志里没有记录，回执里才有说明
        // 只有先查日志、查不到才回落到回执，才能保证 (a) 的语义不被 (b) 的兜底文案覆盖。
        //
        // ⚠️ 但"查得到"还不等于"这条记录讲的是我"。日志按订单号索引，而同一订单号
        //    可能被并发执行两次：订单号撞号时赢家记下 COMMIT，输家那条 ROLLBACK 会被
        //    JdbcLocalTransactionLog 拒绝覆盖（"同一订单号出现两次不同的本地事务裁决"），
        //    于是日志里留下的是<b>别人的成功原因</b>。直接沿用会拼出一条自相矛盾的报文 ——
        //    2026-09-28 压测真实抓到过：
        //      {"code":2,"message":"系统繁忙，请稍后重试: 订单已创建，库存已预扣 1 件（sku=…）"}
        //    用户被告知"稍后重试"却同时看到"订单已创建"，排障方向也被彻底带偏。
        //    所以只有日志确实写着 ROLLBACK 时，才把它的 cause/reason 当成这一次的失败原因；
        //    否则一律以回执里的说明为准（它讲的才是"这一次为什么没成"）。
        Optional<LocalTransactionLog.Entry> decided = transactionLog.find(orderId)
                .filter(e -> e.state() == LocalTransactionState.ROLLBACK);
        String detail = decided.map(LocalTransactionLog.Entry::reason).orElse(receipt.detail());
        return new PlaceOrderResult(orderId, false, null, detail,
                decided.map(LocalTransactionLog.Entry::cause).orElse(null));
    }

    /** 查订单。找不到不算异常路径（页面上就是"订单不存在"），所以返回 Optional。 */
    public Optional<OrderRecord> find(String orderId) {
        return orderRepository.find(orderId);
    }

    /**
     * 提交之后把这条关单消息立刻投一次。
     *
     * <p><b>刻意不抛异常、也不影响下单结果。</b>下单此刻已经成功（订单落库、库存预扣、
     * 下游已收到通知），因为"关单消息这一刻没投出去"就把整个下单判为失败，
     * 是在用一个次要故障去否定一个已经发生的事实。而且此时它<b>已经不是故障了</b>：
     * 记录在本地消息表里，定时扫描会重投 —— 这正是 #25-5 买来的东西。
     *
     * <p>所以这里的失败处置是"分级留痕"而不是"回滚"：
     * <pre>
     *   投出去（DELIVERED）   → INFO，用户可在自检端点看到"已排定"
     *   被拒/抛异常（RETRIED）→ ERROR，语义是"这一刻还没排上，但会被重投"
     *   预算耗尽（DEAD_LETTERED）→ ERROR，语义是"这条意图需要人工介入"（中继已同时打 ERROR）
     *   查不到那条记录（NOT_FOUND）→ WARN，这是"入表没发生却走到了这里"，属于要查的矛盾
     * </pre>
     * 之所以不把"投递结果"记成本类的计数器：{@link OrderTimeoutSchedule#stats()} 从消息表里读，
     * 那里能自愈（重投成功后失败数会归零），而计数器不会 —— 它会永远留着一次已经不再成立的失败。
     */
    private void kickTimeoutClose(String orderId) {
        LocalMessageRelay.Outcome outcome;
        try {
            outcome = timeoutRelay.deliverOne(timeoutSchedule.messageIdOf(orderId));
        } catch (RuntimeException e) {
            // 中继内部已经把单条失败隔离（批内失败不中断整批），这里再兜一层是为了
            // 保证"下单接口"绝不因为关单消息的投递问题而失败。
            log.error("关单消息即时投递抛异常 orderId={} —— 记录已在本地消息表里，将由定时扫描重投",
                    orderId, e);
            return;
        }

        switch (outcome) {
            case DELIVERED -> log.info("已排定超时关单 orderId={} 延迟档位={}({}) 消息={} 投递={}",
                    orderId, timeoutSchedule.delayLevel(),
                    DelayLevel.describe(timeoutSchedule.delayLevel()),
                    timeoutSchedule.messageIdOf(orderId), outcome);
            case RETRIED -> log.error("关单消息即时投递被拒 orderId={} —— 该单这一刻还没排上自动关单，"
                            + "但记录已在本地消息表里（状态 INIT），定时扫描会重投；"
                            + "请关注自检端点 orderTimeout.schedule 与 localMessage 的存量",
                    orderId);
            case DEAD_LETTERED -> log.error("关单消息即时投递已判死 orderId={} —— 投递预算耗尽，"
                            + "这一单永远不会被自动关单，需要人工介入："
                            + "查本地消息表里该记录（topic={} bizKey={}）并将其改回 INIT、清零 attempts",
                    orderId, TradeTopics.ORDER_TIMEOUT, orderId);
            case SKIPPED, NOT_DUE -> log.info("关单消息即时投递被跳过 orderId={} 结果={} —— "
                    + "通常意味着这条消息已被处理过（重复下单/并发中继），属于正常控制流", orderId, outcome);
            case NOT_FOUND -> log.warn("关单消息即时投递找不到记录 orderId={} 消息={} —— "
                            + "回执说本地事务已提交，表里却没有这条记录，是一个需要查的矛盾："
                            + "要么入表没执行，要么记录被外部删掉了",
                    orderId, timeoutSchedule.messageIdOf(orderId));
        }
    }

    /**
     * 排单统计（供自检端点）。
     *
     * <p>它直接读本地消息表，因此回答的是"<b>此刻</b>有几个订单已经排上自动关单"，
     * 而不是"历史上排成功过几次"。语义与 #25-4 的计数器不同，字段名保持不变
     * （自检端点是给联调脚本读的契约），细节见 {@link OrderTimeoutSchedule.ScheduleStats}。
     */
    public OrderTimeoutSchedule.ScheduleStats scheduleStats() {
        return timeoutSchedule.stats();
    }

    /** 当前生效的超时关单延迟档位（自检端点里与文案一起返回，避免只看到裸档位号）。 */
    public int timeoutDelayLevel() {
        return timeoutSchedule.delayLevel();
    }

    private String serialize(OrderCreatedMessage message) {
        try {
            return objectMapper.writeValueAsString(message);
        } catch (JsonProcessingException e) {
            // 序列化失败属于编程错误（字段不可序列化），但它的位置很尴尬：
            // 此刻半消息还没发出去，订单也没创建，所以直接失败是安全的。
            throw BizException.of(TradeErrorCode.SYSTEM_BUSY, "下单消息体序列化失败：" + e.getMessage());
        }
    }
}
