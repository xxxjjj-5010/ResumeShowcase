package com.agenthub.app.config;

import com.agenthub.app.memory.ExtractiveSummarizer;
import com.agenthub.app.memory.InMemoryMemoryStore;
import com.agenthub.app.memory.MemoryProperties;
import com.agenthub.app.memory.MemoryStore;
import com.agenthub.app.memory.RedisMemoryStore;
import com.agenthub.app.memory.SessionMemoryManager;
import com.agenthub.core.memory.Summarizer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * 会话记忆的装配。开关同样共用 {@code agenthub.redis.enabled}。
 *
 * <h2>这里替换 {@code Summarizer} 是"把记忆接上真模型"的唯一开关点</h2>
 * 当前用的是 {@link ExtractiveSummarizer}（抽取式离线替身）。
 * 生产环境要把它换成一次模型调用 —— 但<b>只换这一个 Bean</b>：
 * 折叠时机、失败重试、预算分配这些都是 {@code ConversationMemory} 的职责，
 * 与摘要器是哪个实现无关。这也是"摘要器做成接口"的全部意义。
 */
@Configuration
@EnableConfigurationProperties(MemoryProperties.class)
public class MemoryConfiguration {

    private static final Logger log = LoggerFactory.getLogger(MemoryConfiguration.class);

    @Value("${agenthub.redis.key-prefix:hub:}")
    private String keyPrefix;

    /**
     * 摘要器。
     *
     * <p>这个方法名刻意不叫 {@code summarizer}，而是 {@code conversationSummarizer}：
     * Bean 名与方法名相关，而"摘要器"这个词在未来的多模态、文档摘要场景里会被复用。
     * 一个语义过宽的 Bean 名，迟早会被别人抢注。
     */
    @Bean
    public Summarizer conversationSummarizer(MemoryProperties properties) {
        log.info("会话摘要器：抽取式离线替身（上限 {} 字）—— "
                + "它不做改写、压缩率低于真模型；生产环境请把这里换成模型摘要",
                properties.summaryMaxChars());
        return new ExtractiveSummarizer(properties.summaryMaxChars());
    }

    @Bean
    @ConditionalOnProperty(name = "agenthub.redis.enabled", havingValue = "true")
    public MemoryStore redisMemoryStore(StringRedisTemplate redisTemplate, MemoryProperties properties) {
        log.info("会话记忆存储：Redis（key 前缀 {}mem:，TTL {}）—— 重启不失忆、多实例共享",
                keyPrefix, properties.ttl());
        return new RedisMemoryStore(redisTemplate, keyPrefix, properties.ttl());
    }

    @Bean
    @ConditionalOnMissingBean(MemoryStore.class)
    public MemoryStore inMemoryMemoryStore(MemoryProperties properties) {
        log.warn("会话记忆存储：进程内（未开启 agenthub.redis.enabled）—— "
                + "重启即失忆，且多实例下各存各的；表现为「聊着聊着突然忘了上一句」");
        return new InMemoryMemoryStore(properties.ttl());
    }

    @Bean
    public SessionMemoryManager sessionMemoryManager(MemoryStore store,
                                                     MemoryProperties properties,
                                                     Summarizer summarizer) {
        return new SessionMemoryManager(store, properties, summarizer);
    }
}
