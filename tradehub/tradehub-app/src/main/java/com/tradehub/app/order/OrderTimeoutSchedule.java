package com.tradehub.app.order;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tradehub.domain.mq.DelayLevel;
import com.tradehub.domain.mq.LocalMessage;
import com.tradehub.domain.mq.LocalMessageState;
import com.tradehub.domain.mq.LocalMessageStore;

import java.time.Instant;
import java.util.Optional;

/**
 * 「超时关单」这条消息的<b>唯一入口</b>：规格、落表、观测。
 *
 * <h2>为什么 #25-4 的 {@code publisher.sendDelay(...)} 必须搬走</h2>
 * 第 #25-4 轮的下单链路是这样的：
 * <pre>
 *   本地事务提交（订单落库、库存预扣）
 *        ↓   ← 进程若死在这个箭头里，这一单永远不会被关单，且没有任何记录证明它本该被关
 *   scheduleTimeoutClose(orderId) → publisher.sendDelay(...)
 * </pre>
 * 治法不是"把发消息挪进事务"（跨网络调用不可能与本地事务原子），而是把<b>"该发这条消息"
 * 这件事本身写进同一条本地事务</b>：
 * <pre>
 *   本地事务（订单 + 库存 + 一条 state=INIT 的关单消息）
 *        ↓
 *   中继（{@link com.tradehub.app.mq.local.LocalMessageRelay}）扫描 INIT → 投递 → 推进状态
 * </pre>
 * 于是"消息该不该发"与"订单在不在"共享同一个原子性，缺口消失。
 * 剩下的只有"投递失败了怎么办"，而那是可重试、可观测的。
 *
 * <h2>它把三件容易漂移的东西收在一处</h2>
 * <ol>
 *   <li><b>消息 ID 方案</b>：{@link #messageIdOf(String)} 由 {@code (topic, orderId)} 唯一确定。
 *       这不是为了好看 —— 下单事务里"落表"与提交后"立刻踢一脚"是<b>两个不同的调用点</b>，
 *       若两边各自拼 ID，拼法一旦不一致，症状是"消息在表里躺着、踢的那一脚踢空了"，
 *       而且不会报任何错（中继返回 {@code NOT_FOUND} 而已）。定死在一处，这种漂移不可能发生。</li>
 *   <li><b>消息体</b>：在事务内序列化完成（{@link LocalMessage} 的构造不变量要求如此）。
 *       带着一个未序列化的对象进消息表，等于把"序列化可能失败"挪到了事务之外。</li>
 *   <li><b>投递预算</b>：{@code maxAttempts} 固化进每一条消息里，与中继用的
 *       {@code RetryPolicy} 来自<b>同一个对象</b>（见装配），不可能一边说 5 一边按 3 判死。</li>
 * </ol>
 *
 * <h2>为什么"排单统计"要从消息表里读，而不是记两个计数器</h2>
 * #25-4 用的是两个 {@code AtomicLong}（成功几次 / 失败几次）。有了消息表之后它会骗人：
 * 一次"没投出去"会被记成失败，可中继随后把它投出去了 —— 计数器<b>不会自己变回来</b>，
 * 于是自检端点上永远留着一个不再成立的失败。从表里读则天然自愈：
 * 它回答的是"此刻有几个订单已经排上自动关单"，而不是"历史上失败过几次"。
 * 一个排障端点应当反映现状，不是历史。
 */
public class OrderTimeoutSchedule {

    private final ObjectMapper objectMapper;
    private final LocalMessageStore store;

    /** 超时关单的延迟档位（RocketMQ 4.9.x 内置 18 档之一，见 {@link DelayLevel}）。 */
    private final int delayLevel;

    /** 同一个订单的关单消息最多投递几次（固化进消息，改配置不影响在途消息）。 */
    private final int maxAttempts;

    public OrderTimeoutSchedule(ObjectMapper objectMapper, int delayLevel, int maxAttempts, LocalMessageStore store) {
        if (objectMapper == null) {
            throw new IllegalArgumentException("objectMapper must not be null");
        }
        if (!DelayLevel.isValid(delayLevel)) {
            // 越界档位会被 broker 静默按 1 秒处理 —— 那意味着"下单后 1 秒就自动关单"。
            // 与其让它变成一个静默的业务事故，不如在装配期就炸掉。
            // 这一条防线刻意留在业务对象里而不是只放在配置层：配置层被绕过时（测试里直接 new、
            // 将来多一个调用方）这里必须还是拦住。
            throw new IllegalArgumentException(DelayLevel.rangeError(delayLevel));
        }
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts 必须 >= 1，实际 " + maxAttempts
                    + "（语义是「最多尝试几次」，写 0 会造出一条永远不会被投递的消息）");
        }
        if (store == null) {
            throw new IllegalArgumentException("store must not be null");
        }
        this.objectMapper = objectMapper;
        this.delayLevel = delayLevel;
        this.maxAttempts = maxAttempts;
        this.store = store;
    }

    /** 当前生效的延迟档位（自检端点里与文案一起返回，避免只看到裸档位号）。 */
    public int delayLevel() {
        return delayLevel;
    }

    /** 每条关单消息固化下来的投递预算。 */
    public int maxAttempts() {
        return maxAttempts;
    }

    /**
     * 这条订单的关单消息在表里的 ID。
     *
     * <p>确定性（不是随机 UUID）是刻意的：它让"落表"与"踢一脚"两个调用点必然指向同一条记录，
     * 也让重复下单（用户双击 / 网关重放 → 同一个订单号）天然收敛到同一条消息上。
     */
    public String messageIdOf(String orderId) {
        if (orderId == null || orderId.isBlank()) {
            throw new IllegalArgumentException("orderId must not be blank");
        }
        return TradeTopics.ORDER_TIMEOUT + ':' + orderId;
    }

    /**
     * 备好并写入一条 {@code INIT} 关单消息。
     *
     * <p>⚠️ <b>本方法必须与订单的写入在同一个本地事务里被调用</b> —— 这是整个机制的地基。
     * 调用方（{@link OrderTransactionExecutor}）把它放在订单写入之前是有原因的，见那边的注释。
     *
     * <p>幂等：同一个订单号重复调用只会返回既有记录（{@link LocalMessageStore#enqueue} 的约定），
     * 所以重试的下单请求、回查重放都不会往表里塞第二条。
     *
     * @param now 入表时刻（等于业务事务的提交时刻）
     * @throws IllegalStateException 消息体序列化失败 —— 它是编程错误（字段不可序列化），
     *         不是运行时抖动。此处的取舍是<b>让整个本地事务回滚</b>：
     *         既然关单消息落不了地，就不该留下一张"没人负责关"的订单。
     */
    public LocalMessage enqueueFor(String orderId, Instant now) {
        if (now == null) {
            throw new IllegalArgumentException("now must not be null");
        }
        String body = serialize(orderId);
        LocalMessage pending = LocalMessage.initial(messageIdOf(orderId), TradeTopics.ORDER_TIMEOUT,
                orderId, body, delayLevel, maxAttempts, now);
        return store.enqueue(pending);
    }

    /** 按订单号查这条关单消息（消费端与测试用；中继只用消息 ID）。 */
    public Optional<LocalMessage> findFor(String orderId) {
        return store.findByBizKey(TradeTopics.ORDER_TIMEOUT, orderId);
    }

    /**
     * 排单统计（供 {@code /api/trade/diagnostics} 与测试断言）。
     *
     * @param timeoutScheduled        已被 broker 受理的关单消息条数 ——
     *                                <b>这个数就是"已经有几个订单排上了自动关单"</b>
     * @param timeoutScheduleFailures 尚未投出的条数（{@code INIT} 待重投 + {@code FAILED} 已判死）。
     *                                非 0 表示有订单的关单还没落地：其中 {@code INIT} 会被中继自己补上，
     *                                {@code FAILED} 不会 —— 后者才是需要人工介入的那部分
     * @param timeoutDeadLettered     {@code FAILED} 的条数，从上一个数里单独拆出来。
     *                                合在一起会让"过几秒自己就好"和"永远不会好"看起来一样
     */
    public record ScheduleStats(long timeoutScheduled, long timeoutScheduleFailures, long timeoutDeadLettered) {

        /** 是否存在"投递预算已耗尽、需要人工介入"的关单消息。 */
        public boolean needsHumanIntervention() {
            return timeoutDeadLettered > 0;
        }
    }

    /** 从消息表里算出**当前**的排单状态（而不是历史上成功/失败过几次）。 */
    public ScheduleStats stats() {
        String topic = TradeTopics.ORDER_TIMEOUT;
        long scheduled = store.countOf(topic, LocalMessageState.CONFIRMED)
                + store.countOf(topic, LocalMessageState.SENT);
        long dead = store.countOf(topic, LocalMessageState.FAILED);
        long pending = store.countOf(topic, LocalMessageState.INIT);
        return new ScheduleStats(scheduled, pending + dead, dead);
    }

    private String serialize(String orderId) {
        try {
            return objectMapper.writeValueAsString(new OrderTimeoutMessage(orderId));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("关单消息体序列化失败 orderId=" + orderId
                    + "：消息体是一个只含订单号的 record，序列化失败必然是编程/配置错误"
                    + "（例如 ObjectMapper 被换成了会拒绝未知类型或缺少必要模块的实例）；"
                    + "此处的取舍是让整个本地事务回滚，而不是留下一张没人负责关的订单", e);
        }
    }
}
