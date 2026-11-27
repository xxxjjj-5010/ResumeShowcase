package com.tradehub.app.mq.rocketmq;

import com.tradehub.domain.mq.MessageSubscriber;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.client.exception.MQClientException;
import org.apache.rocketmq.common.consumer.ConsumeFromWhere;
import org.apache.rocketmq.common.message.MessageExt;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * {@link MessageSubscriber} 的 <b>RocketMQ 真实现</b>。
 *
 * <h2>一个订阅一个 consumer</h2>
 * 这里<b>不</b>复用 consumer 实例：RocketMQ 的 push consumer 在
 * {@code subscribe(topic, tag)} 时就把这个 topic 挂上了，同一个 consumer 订阅多个
 * 主题/多个 tag 表达式时必须共享一套消费线程与 offset 管理，
 * 而本工程的消费场景（订单流转、超时关单、补偿）彼此独立，
 * 混在一个 consumer 里会让"某个主题积压"变成"拖垮全部主题"。
 * 每个订阅一个 consumer 的代价是多几个长连接，在开发机上完全可以接受。
 *
 * <h2>offset 起点：CONSUME_FROM_FIRST_OFFSET</h2>
 * ⚠️ 这是个必须想清楚的地方，因为选错了会静默丢消息：
 * <ul>
 *   <li>新消费组默认是 {@code CONSUME_FROM_LAST_OFFSET}（只消费启动之后的消息）；</li>
 *   <li>而"超时关单"这类场景里，消息是在<b>下单那一刻</b>发出去的，
 *       延迟 30 分钟才可见 —— 如果 broker 或消费者在中途重启，
 *       用 LAST_OFFSET 会跳过这些已经可见的延迟消息，表现为
 *       "订单永远停在待支付"，且没有任何报错。</li>
 * </ul>
 * 所以这里显式用 FIRST_OFFSET（消费组第一次上线时从头消费，之后按 offset 续）。
 * 代价是重复投递更多，而消费端本来就必须幂等，这个代价是可以用幂等换掉的；
 * 反过来"丢消息"换不掉。
 */
public class RocketMqMessageSubscriber implements MessageSubscriber, DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(RocketMqMessageSubscriber.class);

    private final String namesrvAddr;
    private final List<DefaultMQPushConsumer> consumers = new CopyOnWriteArrayList<>();

    public RocketMqMessageSubscriber(String namesrvAddr) {
        this.namesrvAddr = namesrvAddr;
    }

    @Override
    public void subscribe(String topic, String consumerGroup, String tagFilter, MessageHandler handler) {
        DefaultMQPushConsumer consumer = new DefaultMQPushConsumer(consumerGroup);
        consumer.setNamesrvAddr(namesrvAddr);
        consumer.setConsumeFromWhere(ConsumeFromWhere.CONSUME_FROM_FIRST_OFFSET);
        try {
            consumer.subscribe(topic, tagFilter == null || tagFilter.isBlank() ? "*" : tagFilter);
            consumer.registerMessageListener((MessageListenerConcurrently) (msgs, context) ->
                    onMessages(topic, consumerGroup, handler, msgs));
            consumer.start();
        } catch (MQClientException e) {
            // 订阅失败必须让应用起不来：开关已显式打开表示"我确认 broker 可用"，
            // 此时订阅不上属于配置/环境错误。静默降级成"能起进程但没有消费者"
            // 会让一个完全没有消费能力的实例对外提供下单接口。
            throw new IllegalStateException("RocketMQ 消费者启动失败 topic=" + topic
                    + " group=" + consumerGroup + " namesrv=" + namesrvAddr, e);
        }
        consumers.add(consumer);
        log.info("RocketMQ 消费者已启动 topic={} group={} tag={}", topic, consumerGroup, tagFilter);
    }

    /**
     * 并发消费回调。
     *
     * <p>批量里的每一条<b>独立</b>决定 ACK/重投：只要有一条失败就整批重投，
     * 会让已经成功的那几条被重复消费（幂等能兜住，但白白放大下游压力）。
     * 这里的做法是"全部成功才 ACK"，与 {@link MessageHandler#onMessage} 的
     * 单条语义结合后，失败的那条会被重投、成功的那些也一起重投 ——
     * 这是 push consumer 的固有代价，所以消费端幂等是硬要求。
     */
    private ConsumeConcurrentlyStatus onMessages(String topic, String consumerGroup,
                                                 MessageHandler handler, List<MessageExt> msgs) {
        boolean allOk = true;
        for (MessageExt msg : msgs) {
            String body = new String(msg.getBody(), StandardCharsets.UTF_8);
            String key = msg.getKeys();
            try {
                if (!handler.onMessage(topic, key, body)) {
                    log.warn("消费返回 false，本批稍后重投 topic={} key={} group={} reconsumeTimes={}",
                            topic, key, consumerGroup, msg.getReconsumeTimes());
                    allOk = false;
                }
            } catch (RuntimeException e) {
                log.warn("消费抛异常，本批稍后重投 topic={} key={} group={} reconsumeTimes={} err={}",
                        topic, key, consumerGroup, msg.getReconsumeTimes(), e.toString());
                allOk = false;
            }
        }
        return allOk ? ConsumeConcurrentlyStatus.CONSUME_SUCCESS
                : ConsumeConcurrentlyStatus.RECONSUME_LATER;
    }

    /** 已启动的消费者数量（供 health 接口）。 */
    public int consumerCount() {
        return consumers.size();
    }

    @Override
    public void destroy() {
        for (DefaultMQPushConsumer consumer : consumers) {
            consumer.shutdown();
        }
        consumers.clear();
        log.info("RocketMQ 消费者已全部关闭");
    }
}
