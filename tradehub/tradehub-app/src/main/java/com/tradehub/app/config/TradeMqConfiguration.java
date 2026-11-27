package com.tradehub.app.config;

import com.tradehub.app.mq.inprocess.InProcessMessageBus;
import com.tradehub.app.mq.rocketmq.RocketMqMessagePublisher;
import com.tradehub.app.mq.rocketmq.RocketMqMessageSubscriber;
import com.tradehub.domain.mq.LocalTransactionExecutor;
import com.tradehub.domain.mq.MessagePublisher;
import com.tradehub.domain.mq.MessageSubscriber;
import org.apache.rocketmq.client.exception.MQClientException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 消息侧的装配：<b>进程内实现 / RocketMQ 真实现，二选一</b>。
 *
 * <h2>为什么拆成两个配置类</h2>
 * 与 {@code agenthub} 的 Redis / PGvector 完全同一个套路：类上的
 * {@code @ConditionalOnProperty} 是<b>整类条件</b>。开关为 false 时，
 * {@link RocketMqMessagingConfiguration} 里的 {@code @Bean} 方法连解析都不会发生，
 * NameServer 不会被连接一次、producer 不会被创建 ——
 * 于是"没装 RocketMQ 的机器 checkout 下来照样能起进程、能跑测试"
 * 不靠任何 try/catch 维持，由装配层直接保证。
 *
 * <p>反过来，如果把两种实现写在同一个类里、只靠方法级条件区分，
 * 每次改动都要重新确认"两个条件是否仍然互斥"。一旦哪天有人加了
 * {@code matchIfMissing = true} 或改了 {@code havingValue}，
 * 症状是启动期 {@code NoUniqueBeanDefinitionException}，而它与本次改动毫无关系。
 *
 * <h2>注意进程内那侧的 Bean 数量是 1、RocketMQ 那侧是 2 —— 这不是笔误</h2>
 * {@link InProcessMessageBus} 同时实现了发布与订阅两个端口，而它<b>共享一份订阅表</b>
 * （发布时要知道往哪儿投）。所以它只能注册为<b>一个</b> Bean：
 * 如果为了"对称"再写两个 {@code @Bean} 方法把它分别暴露成
 * {@code MessagePublisher} 与 {@code MessageSubscriber}，容器里就会出现
 * 两个都可赋给 {@code MessagePublisher} 的 Bean，按类型注入立刻变成歧义。
 *
 * <p>只注册一个 Bean 时，按端口类型注入仍然唯一（全容器只有一个可赋值对象），
 * 所以业务代码照常注入 {@link MessagePublisher} / {@link MessageSubscriber}，
 * 两边写法一模一样。
 *
 * <h2>开关</h2>
 * <pre>
 *   tradehub.mq.enabled = false（默认）→ 进程内总线，零中间件依赖
 *   tradehub.mq.enabled = true          → 真 RocketMQ；此时 broker 不可达会让<b>应用起不来</b>
 * </pre>
 * 后者是刻意的：管理员显式把开关置为 true 就表示"我确认 broker 可用"，
 * 此时连不上属于配置错误，应当启动即失败，而不是静默退回进程内实现 ——
 * 后者会让"我明明开了 RocketMQ"与"实际走的是内存替身"同时成立且无人察觉。
 */
public final class TradeMqConfiguration {

    private TradeMqConfiguration() {
    }

    @Configuration
    @ConditionalOnProperty(name = "tradehub.mq.enabled", havingValue = "false", matchIfMissing = true)
    public static class InProcessMessagingConfiguration {

        /**
         * 进程内总线：同时是 {@link MessagePublisher} 与 {@link MessageSubscriber}。
         *
         * <p>本地事务执行器用 {@link ObjectProvider} 取：它是业务装配（订单事务）提供的，
         * 在没有订单链路的场景下不存在。拿不到时总线照常工作，
         * 只是事务消息会被显式拒绝（返回 rejected 回执）—— 而不是静默降级成普通消息。
         */
        @Bean
        public InProcessMessageBus inProcessMessageBus(
                ObjectProvider<LocalTransactionExecutor> txExecutor,
                @Value("${tradehub.mq.max-delivery-attempts:3}") int maxDeliveryAttempts,
                @Value("${tradehub.mq.tx-check-backoff-ms:200}") long txCheckBackoffMillis,
                @Value("${tradehub.mq.max-tx-checks:3}") int maxTxChecks) {
            return new InProcessMessageBus(txExecutor.getIfAvailable(), maxDeliveryAttempts,
                    txCheckBackoffMillis, maxTxChecks);
        }
    }

    @Configuration
    @ConditionalOnProperty(name = "tradehub.mq.enabled", havingValue = "true")
    public static class RocketMqMessagingConfiguration {

        @Bean(destroyMethod = "destroy")
        public RocketMqMessagePublisher rocketMqMessagePublisher(
                ObjectProvider<LocalTransactionExecutor> txExecutor,
                @Value("${tradehub.mq.producer-group:tradehub-producer}") String producerGroup,
                @Value("${tradehub.mq.namesrv:127.0.0.1:9876}") String namesrvAddr,
                @Value("${tradehub.mq.send-timeout-ms:3000}") int sendTimeoutMillis)
                throws MQClientException {
            return new RocketMqMessagePublisher(producerGroup, namesrvAddr,
                    txExecutor.getIfAvailable(), sendTimeoutMillis);
        }

        @Bean(destroyMethod = "destroy")
        public RocketMqMessageSubscriber rocketMqMessageSubscriber(
                @Value("${tradehub.mq.namesrv:127.0.0.1:9876}") String namesrvAddr) {
            return new RocketMqMessageSubscriber(namesrvAddr);
        }
    }
}
