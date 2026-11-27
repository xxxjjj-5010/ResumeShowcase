package com.agenthub.app.config;

import com.agenthub.app.cache.CacheProperties;
import com.agenthub.app.cache.InMemorySemanticCache;
import com.agenthub.app.cache.RedisSemanticCache;
import com.agenthub.app.cache.SemanticCache;
import com.agenthub.core.rag.EmbeddingModel;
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
 * 语义缓存的装配。开关与限流/配额共用 {@code agenthub.redis.enabled}。
 *
 * <p>共用一个开关而不是各开一个：这三个组件的存储需求是同一件事
 * （"有没有可用的 Redis"），分开开关只会产生"限流走 Redis、缓存走内存"这种
 * 谁也说不清的中间状态，而它在多实例部署下的表现（限流准、缓存各存各的）
 * 比全走内存更难解释。
 *
 * <h2>两个实现的行为差异，同样要写进启动日志</h2>
 * 进程内缓存在多实例下每个实例各存一份，命中率会被摊薄到 1/N ——
 * 这个差异不会报错，只会让"缓存命中率 60%"这条写在文档里的数字
 * 在真实部署里变成 60%/N。所以切到进程内实现时打 WARN。
 */
@Configuration
@EnableConfigurationProperties(CacheProperties.class)
public class CacheConfiguration {

    private static final Logger log = LoggerFactory.getLogger(CacheConfiguration.class);

    @Value("${agenthub.redis.key-prefix:hub:}")
    private String keyPrefix;

    /**
     * Redis 实现。
     *
     * <p>注意第三段日志里的<b>向量模型</b>：它是缓存键命名空间的一部分
     * （见 {@code SemanticCache.Embedder#modelId}）。一次"命中率突然变化"
     * 如果是发生在切换向量模型的当天，原因就在这里 —— 旧模型写下的条目
     * 在新命名空间下天然读不到，缓存会从头预热一遍。这不是 bug，
     * 而是"两种向量不可比"这一事实的必然结果。
     */
    @Bean
    @ConditionalOnProperty(name = "agenthub.redis.enabled", havingValue = "true")
    public SemanticCache redisSemanticCache(StringRedisTemplate redisTemplate,
                                            CacheProperties properties,
                                            EmbeddingModel embeddingModel) {
        log.info("语义缓存实现：Redis（key 前缀 {}sc:<模型>:）—— 向量模型 {}，阈值 {}，scope 内上限 {} 条，TTL {}",
                keyPrefix, embeddingModel.modelId(), properties.similarityThreshold(),
                properties.maxEntriesPerScope(), properties.ttl());
        return new RedisSemanticCache(redisTemplate, keyPrefix, properties,
                SemanticCache.Embedder.of(embeddingModel));
    }

    @Bean
    @ConditionalOnMissingBean(SemanticCache.class)
    public SemanticCache inMemorySemanticCache(CacheProperties properties, EmbeddingModel embeddingModel) {
        log.warn("语义缓存实现：进程内（未开启 agenthub.redis.enabled）—— "
                + "多实例部署时每个实例各存一份，命中率会被摊薄到 1/实例数；"
                + "向量模型 {}，阈值 {}", embeddingModel.modelId(), properties.similarityThreshold());
        return new InMemorySemanticCache(properties, SemanticCache.Embedder.of(embeddingModel),
                System::currentTimeMillis);
    }
}
