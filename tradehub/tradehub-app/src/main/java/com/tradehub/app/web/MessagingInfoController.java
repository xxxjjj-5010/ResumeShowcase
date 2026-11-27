package com.tradehub.app.web;

import com.tradehub.app.mq.inprocess.InProcessMessageBus;
import com.tradehub.domain.mq.MessageSubscriber;
import com.tradehub.domain.mq.MessagePublisher;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 消息装配的自检端点。
 *
 * <h2>它为什么值得存在</h2>
 * "我明明把开关打开了，但走的是替身"是本工程最危险的静默故障 ——
 * 接口全部 200、日志没有任何异常，只有当你去查"消息到底有没有真的过 broker"时才会发现。
 * 一个把<b>当前生效的实现类名</b>直接打出来的端点，让这件事在 3 秒内可查，
 * 而不需要去翻 Bean 定义或加断点。
 *
 * <p>连同一个"总开关当前取值"一起返回：开关是 false 而实现是 RocketMQ，
 * 或开关是 true 而实现是进程内，都属于装配错误，一眼可见。
 */
@RestController
@RequestMapping("/api/mq")
public class MessagingInfoController {

    private final MessagePublisher publisher;
    private final MessageSubscriber subscriber;
    private final boolean enabled;
    private final String namesrv;
    private final String producerGroup;

    public MessagingInfoController(MessagePublisher publisher,
                                   MessageSubscriber subscriber,
                                   @org.springframework.beans.factory.annotation.Value("${tradehub.mq.enabled:false}")
                                   boolean enabled,
                                   @org.springframework.beans.factory.annotation.Value("${tradehub.mq.namesrv:}")
                                   String namesrv,
                                   @org.springframework.beans.factory.annotation.Value("${tradehub.mq.producer-group:}")
                                   String producerGroup) {
        this.publisher = publisher;
        this.subscriber = subscriber;
        this.enabled = enabled;
        this.namesrv = namesrv;
        this.producerGroup = producerGroup;
    }

    @GetMapping("/info")
    public Map<String, Object> info() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("mqEnabled", enabled);
        body.put("publisherImpl", publisher.getClass().getSimpleName());
        body.put("subscriberImpl", subscriber.getClass().getSimpleName());
        body.put("namesrv", namesrv);
        body.put("producerGroup", producerGroup);
        // 进程内总线额外把投递统计打出来：联调时"消息发了但没被消费"
        // 与"压根没发出去"是两件事，这里的计数能直接区分。
        if (publisher instanceof InProcessMessageBus bus) {
            body.put("inProcessStats", bus.stats());
        }
        return body;
    }
}
