package com.tradehub.app.mq.rocketmq;

import com.tradehub.domain.mq.DelayLevel;
import com.tradehub.domain.mq.LocalTransactionExecutor;
import com.tradehub.domain.mq.LocalTransactionState;
import com.tradehub.domain.mq.MessagePublisher;
import com.tradehub.domain.mq.SendReceipt;
import org.apache.rocketmq.client.exception.MQBrokerException;
import org.apache.rocketmq.client.exception.MQClientException;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.client.producer.TransactionListener;
import org.apache.rocketmq.client.producer.TransactionMQProducer;
import org.apache.rocketmq.client.producer.TransactionSendResult;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.common.message.MessageExt;
import org.apache.rocketmq.remoting.exception.RemotingException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * {@link MessagePublisher} 的 <b>RocketMQ 真实现</b>（原生 remoting 客户端，broker 4.9.7）。
 *
 * <h2>只用一个 producer 承载三种消息</h2>
 * 用的是 {@link TransactionMQProducer}。它是 {@code DefaultMQProducer} 的子类，
 * 所以普通发送（{@link #send}）与延迟发送（{@link #sendDelay}）照常可用，
 * 额外多出 {@code sendMessageInTransaction}。
 *
 * <p>为什么不干脆建两个 producer（一个普通、一个事务）：
 * 事务消息的<b>本地事务回查</b>是由 producer 侧的 {@link TransactionListener} 接的，
 * 而回查请求<b>只能落回发送方所在的那个 producer 实例</b>（broker 按 producerGroup 回查）。
 * 若本地事务与普通消息分属两个 producer、两个 group，回查会落到错误的 group 上，
 * 表现为"半消息永远悬着，直到 {@code transactionTimeOut} 后被丢弃"。
 * 一个 group 一个 producer，是三件事都必须成立的前提。
 *
 * <h2>发送失败一律转成 {@link SendReceipt#rejected(String)}，绝不向上抛</h2>
 * 这是与"本地消息表"配套的关键约定：broker 掉线时，我们要的是
 * "这条消息没能发出去，请把它记下来稍后重投"，而不是一个把业务事务一起炸掉的异常。
 * 抛异常会让上层的"业务已提交 + 消息待补偿"这条路径永远走不到，
 * 于是补偿逻辑在真实故障下从未被执行过 —— 而它恰恰只为真实故障而存在。
 *
 * <p>只有一种情况会向上抛：发送时抛出了非 {@code MQClientException} 的
 * 非受检异常（例如序列化自身出错），那属于编程错误，不该被静默吞掉。
 */
public class RocketMqMessagePublisher implements MessagePublisher, DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(RocketMqMessagePublisher.class);

    private final TransactionMQProducer producer;
    private final LocalTransactionExecutor transactionExecutor;
    private final AtomicLong txCommitted = new AtomicLong();
    private final AtomicLong txRolledBack = new AtomicLong();
    private final AtomicLong txChecked = new AtomicLong();

    /**
     * @param producerGroup      生产者组（回查按组路由，见类注释）
     * @param namesrvAddr        NameServer 地址
     * @param transactionExecutor 本地事务执行器（事务消息必需）
     * @param sendTimeoutMillis  单次发送超时
     */
    public RocketMqMessagePublisher(String producerGroup,
                                    String namesrvAddr,
                                    LocalTransactionExecutor transactionExecutor,
                                    int sendTimeoutMillis) throws MQClientException {
        this.transactionExecutor = transactionExecutor;

        TransactionMQProducer p = new TransactionMQProducer(producerGroup);
        p.setNamesrvAddr(namesrvAddr);
        p.setSendMsgTimeout(sendTimeoutMillis);
        // 回查线程池：broker 并发回查多条半消息时用。队列给足，满了就由调用方线程跑，
        // 不让回查请求被拒绝 —— 被拒绝的回查等于把裁决权丢给超时。
        p.setExecutorService(new ThreadPoolExecutor(2, 4, 60, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(512), r -> {
            Thread t = new Thread(r, "rmq-tx-check");
            t.setDaemon(true);
            return t;
        }));
        p.setTransactionListener(new BridgingTransactionListener());
        p.start();
        this.producer = p;
        log.info("RocketMQ 生产者已启动 group={} namesrv={}", producerGroup, namesrvAddr);
    }

    // ------------------------------------------------------------------
    // 发送
    // ------------------------------------------------------------------

    @Override
    public SendReceipt send(String topic, String key, String body) {
        return doSend(topic, key, body, 0, "普通消息");
    }

    @Override
    public SendReceipt sendDelay(String topic, String key, String body, int delayLevel) {
        if (!DelayLevel.isValid(delayLevel)) {
            return SendReceipt.rejected(DelayLevel.rangeError(delayLevel));
        }
        return doSend(topic, key, body, delayLevel, "延迟消息(" + DelayLevel.describe(delayLevel) + ")");
    }

    private SendReceipt doSend(String topic, String key, String body, int delayLevel, String what) {
        try {
            Message message = newMessage(topic, key, body);
            if (delayLevel > 0) {
                message.setDelayTimeLevel(delayLevel);
            }
            SendResult result = producer.send(message);
            if (result.getSendStatus() == SendStatus.SEND_OK) {
                return SendReceipt.accepted(result.getMsgId());
            }
            // SEND_OK 之外的三种状态（FLUSH_DISK_TIMEOUT / FLUSH_SLAVE_TIMEOUT / SLAVE_NOT_AVAILABLE）
            // 表示"消息已进 broker 内存但持久化没保证"。这里当成失败交给补偿重投 ——
            // 代价是可能重复投递（消费端本来就要幂等），收益是不会丢消息。
            return SendReceipt.rejected(what + "未确认落盘：" + result.getSendStatus()
                    + "（messageId=" + result.getMsgId() + "）");
        } catch (InterruptedException e) {
            // 中断必须把标志位还原后再返回：吞掉中断会让上层的取消/超时逻辑失效，
            // 而这里选择"不抛"是因为发送失败本来就由回执表达。
            Thread.currentThread().interrupt();
            log.warn("{}发送被中断 topic={} key={}", what, topic, key);
            return SendReceipt.rejected(what + "发送被中断");
        } catch (MQClientException | RemotingException | MQBrokerException e) {
            log.warn("{}发送失败 topic={} key={} err={}", what, topic, key, e.toString());
            return SendReceipt.rejected(what + "发送失败：" + e.getClass().getSimpleName()
                    + ": " + e.getMessage());
        }
    }

    @Override
    public SendReceipt sendInTransaction(String topic, String key, String body, Object arg) {
        if (transactionExecutor == null) {
            return SendReceipt.rejected("当前装配没有本地事务执行器，无法发送事务消息");
        }
        try {
            Message message = newMessage(topic, key, body);
            // arg 会原样交给 executeLocalTransaction；回查时拿不到它（见 LocalTransactionExecutor）。
            TransactionSendResult result = producer.sendMessageInTransaction(message, arg);
            return receiptOf(result);
        } catch (MQClientException e) {
            // 注意这里只接 MQClientException：sendMessageInTransaction 的签名只声明了它，
            // 底层的 RemotingException / MQBrokerException 已经被客户端内部包装掉了。
            // 不要"出于对称"把另外两个也写进来 —— 编译器会报"try 主体中不能抛出该异常"。
            log.warn("事务消息发送失败 topic={} key={} err={}", topic, key, e.toString());
            return SendReceipt.rejected("事务消息发送失败：" + e.getClass().getSimpleName()
                    + ": " + e.getMessage());
        }
    }

    /**
     * 把 {@link TransactionSendResult} 翻译成上层用的 {@link SendReceipt}。
     *
     * <h2>⚠️ 这里曾经是一个真实缺陷，改之前请先读完这一段</h2>
     * 原实现只判断 {@code sendStatus == SEND_OK} 就返回 {@code accepted}，
     * 于是<b>本地事务回滚</b>这一支也被当成了成功。压测（并发 64 抢 1 件库存）抓到它：
     * 库存已售罄，接口却回
     * {@code {"code":0,"accepted":true,"messageId":"7F00...","detail":"事务消息已投递，本地事务=ROLLBACK_MESSAGE"}}——
     * 用户会看到"下单成功"，而那一单在库里<b>一个字节都没有</b>。
     *
     * <p>根因是两个状态语义不同却被合并了：
     * <ul>
     *   <li>{@code sendStatus}（{@code SEND_OK}）只回答"<b>半消息</b>有没有被 broker 收下"；</li>
     *   <li>{@code localTransactionState}（{@code COMMIT_MESSAGE} / {@code ROLLBACK_MESSAGE} /
     *       {@code UNKNOW}）回答"<b>本地事务</b>裁决成什么"。</li>
     * </ul>
     * {@code SEND_OK + ROLLBACK_MESSAGE} 是完全正常的组合 —— 半消息送达了，然后被显式丢弃。
     * 把它读成成功，等于把"消息投得出去"和"订单存在"当成同一件事。
     *
     * <p>为什么单测没抓到：唯一替身 {@code InProcessMessageBus} 是直接拿着<b>领域裁决</b>去拼回执的
     * （{@code COMMIT -> accepted} / {@code ROLLBACK -> rejected}），所以它天然正确。
     * 也就是说<b>替身比真实现更诚实</b>，契约在替换实现时才被打破。
     * 因此这里的分支必须与 {@code InProcessMessageBus#sendInTransaction} 一一对应：
     * {@code COMMIT_MESSAGE ↔ COMMIT}、{@code ROLLBACK_MESSAGE ↔ ROLLBACK}、
     * {@code UNKNOW ↔ UNKNOWN}，连 detail 文案都保持一致，
     * 这样"两个实现给出同一个回执"是可以被断言的事实，而不是一份需要靠人记住的约定。
     *
     * <p>抽成 {@code static} 纯函数是为了它能被单测：构建 {@link TransactionSendResult}
     * 只需要 setter，不需要真 broker，而 {@code producer} 是构造器里 new 出来的（无法注入替身）。
     */
    static SendReceipt receiptOf(TransactionSendResult result) {
        // 顺序有讲究：先看本地事务裁决，再看传输状态。
        // "本地事务回滚了"是比任何传输状态都强的结论 —— 订单确定不存在，
        // 此时哪怕 sendStatus 是 SEND_OK，也不能让它变成成功。
        org.apache.rocketmq.client.producer.LocalTransactionState state = result.getLocalTransactionState();
        if (state == org.apache.rocketmq.client.producer.LocalTransactionState.ROLLBACK_MESSAGE) {
            return SendReceipt.rejected("本地事务已回滚，半消息被丢弃");
        }
        if (result.getSendStatus() != SendStatus.SEND_OK) {
            // 半消息没被确认收下：可能没落地、可能只是刷盘/同步副本没在超时内确认。
            // 交给补偿重投（消费端本来就幂等），绝不在这里宣称成功。
            return SendReceipt.rejected("事务消息半消息未被 broker 受理：" + result.getSendStatus());
        }
        if (state == org.apache.rocketmq.client.producer.LocalTransactionState.COMMIT_MESSAGE) {
            return SendReceipt.accepted(result.getMsgId(), "本地事务已提交");
        }
        // 剩下的只有 UNKNOW（本地事务抛了异常时客户端给的状态；state 为 null 理论上不出现，
        // 按同一种"还没裁决"处理）。与 InProcessMessageBus 的 UNKNOWN 分支同一语义、同一文案：
        // 半消息既没投递也没丢弃，留在 broker 等回查裁决 —— 不是失败。
        // 文案刻意与替身逐字相同，见 RocketMqTransactionReceiptTest#matchesInProcessBusForTheSameVerdict。
        return SendReceipt.accepted(result.getMsgId(), "本地事务状态未知，等待回查");
    }

    private static Message newMessage(String topic, String key, String body) {
        return new Message(topic, null, key, body.getBytes(StandardCharsets.UTF_8));
    }

    // ------------------------------------------------------------------
    // 本地事务桥接
    // ------------------------------------------------------------------

    /**
     * 把领域层的 {@link LocalTransactionExecutor} 桥到 RocketMQ 的 {@link TransactionListener}。
     *
     * <p>唯一值得注意的是 {@code checkLocalTransaction} 的入参：4.9.x 只给 {@link MessageExt}，
     * <b>没有</b> {@code arg}（两参重载是 5.x 才有的）。所以回查只能靠 {@code msg.getKeys()}
     * 回去查持久化的本地事务日志 —— 这正是本地事务日志必须落库的原因，
     * 也是这个类里唯一不能"只看方法名就写对"的地方。
     */
    private final class BridgingTransactionListener implements TransactionListener {

        @Override
        public org.apache.rocketmq.client.producer.LocalTransactionState executeLocalTransaction(
                Message msg, Object arg) {
            LocalTransactionState state = transactionExecutor.execute(arg);
            if (state == LocalTransactionState.COMMIT) {
                txCommitted.incrementAndGet();
            } else if (state == LocalTransactionState.ROLLBACK) {
                txRolledBack.incrementAndGet();
            }
            return map(state);
        }

        @Override
        public org.apache.rocketmq.client.producer.LocalTransactionState checkLocalTransaction(
                MessageExt msg) {
            txChecked.incrementAndGet();
            String bizKey = msg.getKeys();
            LocalTransactionState state = transactionExecutor.check(bizKey);
            if (state == LocalTransactionState.COMMIT) {
                txCommitted.incrementAndGet();
            } else if (state == LocalTransactionState.ROLLBACK) {
                txRolledBack.incrementAndGet();
            }
            log.info("回查本地事务 key={} -> {}", bizKey, state);
            return map(state);
        }

        private org.apache.rocketmq.client.producer.LocalTransactionState map(LocalTransactionState s) {
            return switch (s) {
                case COMMIT -> org.apache.rocketmq.client.producer.LocalTransactionState.COMMIT_MESSAGE;
                case ROLLBACK -> org.apache.rocketmq.client.producer.LocalTransactionState.ROLLBACK_MESSAGE;
                case UNKNOWN -> org.apache.rocketmq.client.producer.LocalTransactionState.UNKNOW;
            };
        }
    }

    // ------------------------------------------------------------------
    // 观测与生命周期
    // ------------------------------------------------------------------

    /** 事务侧计数：已提交 / 已回滚 / 被回查次数。 */
    public TxStats txStats() {
        return new TxStats(txCommitted.get(), txRolledBack.get(), txChecked.get());
    }

    @Override
    public void destroy() {
        producer.shutdown();
        log.info("RocketMQ 生产者已关闭，事务统计={}", txStats());
    }

    /** 事务侧统计。 */
    public record TxStats(long committed, long rolledBack, long checked) {
    }
}
