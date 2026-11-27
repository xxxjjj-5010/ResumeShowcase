package com.tradehub.domain.mq;

/**
 * 消息投递的<b>窄端口</b>。
 *
 * <p>三个方法覆盖了本项目用到的全部 MQ 能力，一个有多的：
 * <ul>
 *   <li>{@link #send} —— 普通消息（下单成功后通知下游）；</li>
 *   <li>{@link #sendDelay} —— 延迟消息（超时关单）；</li>
 *   <li>{@link #sendInTransaction} —— 事务消息（下单 → 扣库存 → 发券 的跨服务最终一致）。</li>
 * </ul>
 *
 * <h2>为什么延迟时间用 {@code delayLevel} 而不是毫秒</h2>
 * 本机 broker 是 <b>RocketMQ 4.9.7</b>，它只支持<b>内置的 18 个延迟档位</b>
 * （1s 5s 10s 30s 1m 2m 3m 4m 5m 6m 7m 8m 9m 10m 20m 30m 1h 2h），
 * 不接受任意毫秒 —— 那是 5.x 的定时消息（{@code deliverTimeMs}）才有的能力。
 *
 * <p>把档位号直接暴露成端口参数（而不是在这里假装支持"任意延迟"再在实现里悄悄取整），
 * 是为了让这个限制<b>显式地出现在业务代码的调用点上</b>：
 * 写 {@code sendDelay(topic, key, body, DelayLevel.MINUTES_30)} 的人一眼就知道
 * "我只能选这 18 个值"，而不是写 {@code sendDelay(..., 45_000L)} 之后
 * 在联调时才发现 45 秒被投递成了 1 分钟。
 *
 * <p>换成 5.x 时，这个端口的方法签名需要一起改 —— 这是一次<b>有意的</b>破坏性变更：
 * 它强迫所有调用点重新确认自己的延迟语义，而不是让一个静默的取整逻辑留在实现里。
 */
public interface MessagePublisher {

    /**
     * 发送普通消息。
     *
     * @param topic 主题
     * @param key   业务主键（同时是消费端幂等键）
     * @param body  消息体
     */
    SendReceipt send(String topic, String key, String body);

    /**
     * 发送延迟消息。
     *
     * @param delayLevel 延迟档位，取值 1..18（见 {@link DelayLevel}），越界由实现拒绝
     */
    SendReceipt sendDelay(String topic, String key, String body, int delayLevel);

    /**
     * 发送事务消息。
     *
     * <p>半消息先落 broker，再执行本地事务；本地事务的结果决定它是否对消费者可见。
     * 本地事务结果不确定时 broker 会回调 {@link LocalTransactionExecutor#check(String)} 回查。
     *
     * @param arg 传给本地事务执行器的业务参数（回查时拿不到，见 {@link LocalTransactionExecutor}）
     */
    SendReceipt sendInTransaction(String topic, String key, String body, Object arg);
}
