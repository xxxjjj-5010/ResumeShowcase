package com.agenthub.app.config;

import com.agenthub.app.quota.InMemoryRateLimiter;
import com.agenthub.app.quota.InMemoryTokenQuota;
import com.agenthub.app.quota.QuotaProperties;
import com.agenthub.app.quota.RateLimiter;
import com.agenthub.app.quota.RedisRateLimiter;
import com.agenthub.app.quota.RedisTokenQuota;
import com.agenthub.app.quota.TokenQuota;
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
 * 限流与配额的装配：一个开关决定走 Redis 还是走进程内。
 *
 * <h2>为什么默认是"进程内"而不是"Redis"</h2>
 * 这是本工程一以贯之的取舍：<b>没有中间件也必须能起进程、能跑测试</b>。
 * 如果默认要求 Redis，那么"clone 下来跑一下看看"这件事就变成了
 * "先装 Docker、拉镜像、起容器" —— 而绝大多数人只是想看看代码。
 *
 * <p>所以默认值必须是能自足的实现，真实现靠一个开关打开。
 * 这个顺序很关键：反过来做（默认真实现、用开关关掉）会让每个新环境都先撞一次墙。
 *
 * <h2>两个实现的行为差异，必须写在启动日志里</h2>
 * 进程内实现是<b>单实例</b>语义：多实例部署时每个实例各持一份桶，
 * 实际放行量会被放大到实例数倍。这个差异不会以任何形式报错 ——
 * 它只会让线上限流"看起来没生效"。所以切到进程内实现时<b>主动打一条 WARN</b>，
 * 让"我用的是假的"这件事在日志里留下痕迹，而不是靠人记得。
 *
 * <h2>为什么用 {@code @ConditionalOnMissingBean} 做兜底</h2>
 * 声明顺序是有意的：先声明 Redis 版（带开关），再声明进程内版（"没有别的就用我"）。
 * 这样即使以后有人加了第三种实现，也只需要把自己的 Bean 声明在中间，
 * 而不必回来改这个文件里的任何一行。
 */
@Configuration
@EnableConfigurationProperties(QuotaProperties.class)
public class QuotaConfiguration {

    private static final Logger log = LoggerFactory.getLogger(QuotaConfiguration.class);

    /** Redis key 前缀。与其它使用者（缓存、会话）共用，避免和别的应用抢 key。 */
    @Value("${agenthub.redis.key-prefix:hub:}")
    private String keyPrefix;

    // ---------------- 限流 ----------------

    @Bean
    @ConditionalOnProperty(name = "agenthub.redis.enabled", havingValue = "true")
    public RateLimiter redisRateLimiter(StringRedisTemplate redisTemplate) {
        log.info("限流实现：Redis（Lua 令牌桶，key 前缀 {}rl:）—— 多实例共享同一份桶状态", keyPrefix);
        return new RedisRateLimiter(redisTemplate, keyPrefix);
    }

    @Bean
    @ConditionalOnMissingBean(RateLimiter.class)
    public RateLimiter inMemoryRateLimiter() {
        log.warn("限流实现：进程内（未开启 agenthub.redis.enabled）—— "
                + "仅适用于单实例/开发环境；多实例部署请开启 Redis，否则实际放行量会放大到实例数倍");
        return new InMemoryRateLimiter();
    }

    // ---------------- 配额 ----------------

    @Bean
    @ConditionalOnProperty(name = "agenthub.redis.enabled", havingValue = "true")
    public TokenQuota redisTokenQuota(StringRedisTemplate redisTemplate) {
        log.info("配额实现：Redis（key 前缀 {}quota:）", keyPrefix);
        return new RedisTokenQuota(redisTemplate, keyPrefix);
    }

    @Bean
    @ConditionalOnMissingBean(TokenQuota.class)
    public TokenQuota inMemoryTokenQuota() {
        log.warn("配额实现：进程内（未开启 agenthub.redis.enabled）—— 多实例下各算各的，配额会被放大");
        return new InMemoryTokenQuota();
    }
}
