package com.tradehub.domain.mq;

/**
 * 消息订阅的<b>窄端口</b>（消费侧）。
 *
 * <h2>为什么 handler 返回 boolean 而不是抛异常</h2>
 * RocketMQ 的消费语义是"要么 ACK、要么稍后重试"，没有第三种。
 * 用异常表达"这条我不想重试"（比如消息体格式非法、属于脏数据）时，
 * 只能靠抛出 {@code MQClientException} 之类的取巧写法，或者干脆消费成功但什么都不做 ——
 * 后者会让消息静默消失，且 offset 已经推进，永远查不回来。
 *
 * <p>所以这里把语义显式化：
 * <pre>
 *   true  → 消费成功，ACK，offset 推进
 *   false → 消费失败，稍后重投（由 broker 的重试策略决定间隔与上限，
 *           到达上限后进死信队列 %DLQ%&lt;group&gt;）
 * </pre>
 * 于是"能不能重试"变成调用点的显式选择，而不是由实现方猜测。
 *
 * <h2>幂等是消费方的责任，端口不代劳</h2>
 * RocketMQ 保证 at-least-once：网络抖动、消费者重启、重试都会导致<b>同一条消息被投递多次</b>。
 * 端口层<b>不做</b>去重（那会需要一个所有消费者共享的去重表，把窄端口变成一个有状态组件）；
 * 去重必须由每个消费者按自己的业务主键做 —— 订单号、流水号，而不是 messageId
 * （重投的是同一个 messageId，用它去重会让"真正的重复业务请求"被漏掉）。
 */
public interface MessageSubscriber {

    /**
     * 订阅一个主题。
     *
     * @param topic         主题
     * @param consumerGroup 消费组（同一组内竞争消费，不同组各自全量消费）
     * @param tagFilter     标签过滤表达式，{@code "*"} 表示全部
     * @param handler       消息处理器
     */
    void subscribe(String topic, String consumerGroup, String tagFilter, MessageHandler handler);

    /** 消息处理器。实现必须是线程安全的 —— broker 会用多个线程并发投递。 */
    @FunctionalInterface
    interface MessageHandler {

        /**
         * @param topic 主题
         * @param key   消息 key（业务主键）
         * @param body  消息体；可能是由已提交的事务消息投递而来，也可能是重投
         * @return true 表示消费成功（ACK），false 表示失败、需要重投
         */
        boolean onMessage(String topic, String key, String body);
    }
}
