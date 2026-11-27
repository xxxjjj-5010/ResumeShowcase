package com.tradehub.app;

import com.tradehub.app.mq.inprocess.InProcessMessageBus;
import com.tradehub.app.mq.rocketmq.RocketMqMessagePublisher;
import com.tradehub.domain.mq.MessagePublisher;
import com.tradehub.domain.mq.MessageSubscriber;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 装配红线测试：<b>没有任何中间件时，应用上下文必须能起来</b>。
 *
 * <h2>为什么这条要用测试钉住，而不是"我手动起过一次"</h2>
 * 本工程的硬约束是"没装 RocketMQ / PostgreSQL 的机器 checkout 下来照样能跑绿"。
 * 这条约束最容易被后续改动破坏的方式，是某天有人为了图方便：
 * <ul>
 *   <li>把 {@code rocketmq-spring-boot-starter} 加回依赖（它的自动配置会在启动期
 *       创建并 start 一个 producer，broker 不在时上下文直接崩）；</li>
 *   <li>把 {@code tradehub.mq.enabled} 的默认值改成 true；</li>
 *   <li>给某个 {@code @ConditionalOnProperty} 加上 {@code matchIfMissing = true}。</li>
 * </ul>
 * 这三种改动都不会让任何一个业务测试变红 —— 它们只在"一台没有中间件的机器上首次启动"时
 * 爆炸，而这恰恰是最难复现、最容易在别人机器上发生的场景。
 *
 * <p>所以这里断言的不是"能起"这么弱的东西，而是<b>装配结果本身</b>：
 * 端口拿到的是进程内实现，且容器里根本不存在 RocketMQ 的 Bean。
 * 后面这条比前面那条更硬 —— 它同时排除了"起了两个实现"这种情形。
 */
@SpringBootTest
class TradeHubApplicationBootTest {

    @Autowired
    private ApplicationContext context;

    @Test
    @DisplayName("默认开关下上下文可启动，且消息端口拿到的是进程内实现")
    void startsWithNoMiddleware() {
        MessagePublisher publisher = context.getBean(MessagePublisher.class);

        assertThat(publisher)
                .as("默认 tradehub.mq.enabled=false 时必须装配进程内总线")
                .isInstanceOf(InProcessMessageBus.class);
    }

    @Test
    @DisplayName("发布与订阅拿到的是同一个总线实例（共享订阅表，否则消息投不出去）")
    void publisherAndSubscriberShareOneBus() {
        MessagePublisher publisher = context.getBean(MessagePublisher.class);
        MessageSubscriber subscriber = context.getBean(MessageSubscriber.class);

        assertThat(subscriber)
                .as("两个端口必须指向同一个对象：分开实例会各持一份订阅表，"
                        + "发布时找不到订阅者，表现为'消息发了但没人收到'")
                .isSameAs(publisher);
    }

    @Test
    @DisplayName("容器里不存在 RocketMQ 真实现的 Bean（中间件未被触碰过）")
    void noRocketMqBeansPresent() {
        assertThat(context.getBeanNamesForType(RocketMqMessagePublisher.class))
                .as("开关关着时 RocketMQ 的 Bean 连定义都不该存在："
                        + "存在即意味着某处 Class 条件或开关条件被改坏了")
                .isEmpty();
    }
}
