package com.tradehub.app.config;

import com.tradehub.app.stock.RedisLuaStockGate;
import com.tradehub.app.stock.StockGateWarmer;
import com.tradehub.domain.stock.StockGate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;

/**
 * 库存准入闸门的装配 —— 「Redis Lua 原子预扣」这一层的开关。
 *
 * <h2>默认<b>关</b>，这是刻意的</h2>
 * 本工程的硬约束是"没有中间件也要能起进程、能跑测试"（同一条约束见
 * {@code ProductCacheConfiguration} 与父 pom 里关于 rocketmq starter 的注释）。
 * 闸门是<b>优化层</b>：它在时挡下大部分超卖请求，它不在时数据库行锁照样不超卖。
 * 所以默认把它关掉，让"刚 clone 下来 {@code mvn spring-boot:run} 就能下单"这件事成立；
 * 需要演示双层扣减时用一行配置打开（{@code docker compose} 里就是这么做的）。
 *
 * <h2>打开开关 = 我确认它可用；不可用就当场失败</h2>
 * 与 {@code tradeRedissonClient} 同一条主张：{@link #verify} 在启动期发一次 {@code PING}。
 * 连不上就让应用起不来，而不是"先起来，等第一次下单时再发现"——
 * 后者的症状是"第一次下单莫名其妙慢了 2 秒"（连接超时），而排查方向会从 Redis 开始错。
 *
 * <p>运行期 Redis 挂掉则是另一回事：那时闸门<b>自动旁路</b>（见
 * {@code RedisLuaStockGate#reserve} 的异常分支），下单改由数据库兜底，功能不受影响。
 * 启动期严格、运行期宽松，两者并不矛盾：前者是"部署配置错了"，后者是"依赖抖了一下"。
 *
 * <h2>为什么标记键 TTL 默认 2 小时</h2>
 * 它必须<b>长于订单的最长存活期</b>（超时关单 30 分钟 + 重试余量），否则一条迟到的
 * 重试会看到标记已过期，于是<b>再预扣一次</b> —— 那正好是幂等想挡的情况。
 * 也不能无限长：标记键与订单同生命周期，订单本身在 30 分钟后就关闭了，
 * 留 2 小时已有 4 倍余量，再长只是白占内存。
 */
@Configuration
public class StockGateConfiguration {

    private static final Logger log = LoggerFactory.getLogger(StockGateConfiguration.class);

    /** 压测/联调时的键前缀，避免与共用 Redis 的其它应用互相踩。 */
    private static final String DEFAULT_KEY_PREFIX = "tradehub:";

    @Bean
    @ConditionalOnProperty(name = "tradehub.stock.gate-enabled", havingValue = "true")
    public StockGate redisStockGate(StringRedisTemplate redisTemplate,
                                    @Value("${tradehub.stock.gate-key-prefix:" + DEFAULT_KEY_PREFIX + "}")
                                    String keyPrefix,
                                    @Value("${tradehub.stock.gate-marker-ttl:PT2H}") Duration markerTtl) {
        // 启动期连通性校验：只在"显式打开"时做，默认关的时候网络上一个包都不发。
        verify(redisTemplate);

        log.info("库存闸门：Redis Lua 原子预扣已启用（键前缀 {}，幂等标记 TTL {}）—— "
                        + "数据库行锁仍然是权威兜底，闸门只负责把超卖请求挡在数据库之前",
                keyPrefix, markerTtl);
        return new RedisLuaStockGate(redisTemplate, keyPrefix, markerTtl);
    }

    /**
     * 闸门关闭时的装配：一个恒旁路的空实现。
     *
     * <p>刻意仍然注册一个 {@link StockGate} Bean（而不是让注入点写 {@code null} 或
     * {@code ObjectProvider}）：下单执行器与关单服务都无条件调用它，
     * "有没有闸门"这件事只应该在装配层被回答一次。让业务代码里出现
     * {@code if (gate != null)}，那三处判断里迟早会有一处写成 {@code if (gate == null)} 之后忘记对应分支。
     *
     * <p>WARN 是必须留的（与进程内缓存替身同一条纪律）：一个静默旁路的闸门，
     * 会让人把"压测没跑到预期 QPS"归因到数据库，而不是"闸门根本没开"。
     */
    @Bean
    @ConditionalOnProperty(name = "tradehub.stock.gate-enabled", havingValue = "false", matchIfMissing = true)
    public StockGate noopStockGate() {
        log.warn("库存闸门：未启用（tradehub.stock.gate-enabled=false）—— "
                + "下单走纯数据库行锁，防超卖仍然成立，但没有\"Lua 预扣\"这一层，"
                + "高并发下每个请求都会占用一条数据库连接");
        return StockGate.noop();
    }

    /**
     * 启动期预热。它无条件装配（闸门关着时自己一行都不做，见 {@code StockGateWarmer#warmUp}）——
     * 让它跟着开关条件化会让"闸门开了却没预热"变成一种可能的组合，而那种组合的症状
     * 是"闸门统计里 bypassed 一路涨"，看起来像 Redis 坏了。
     */
    @Bean
    public StockGateWarmer stockGateWarmer(StockGate stockGate, StockSeedProperties seedProperties) {
        return new StockGateWarmer(stockGate, seedProperties);
    }

    /**
     * 启动期连通性校验。
     *
     * <p>抛 {@link IllegalStateException} 而不是只打日志：开关被显式打开，
     * 说明部署者认为"这一层必须在"。让它在启动期失败，比让它在第一次大促时
     * 悄悄旁路要便宜得多 —— 旁路不会报错，只会表现为"闸门统计里 bypassed 一路涨"，
     * 而那个指标通常没人看。
     */
    private void verify(StringRedisTemplate redisTemplate) {
        try {
            String pong = redisTemplate.execute((org.springframework.data.redis.core.RedisCallback<String>) connection ->
                    connection.ping());
            if (pong == null) {
                throw new IllegalStateException("Redis PING 返回空");
            }
            log.info("库存闸门启动自检：Redis PING -> {}", pong);
        } catch (RuntimeException e) {
            throw new IllegalStateException("tradehub.stock.gate-enabled=true 但 Redis 不可用："
                    + "闸门被显式打开时不允许静默降级，请确认 Redis 已启动或把该开关关掉。原因：" + e.getMessage(), e);
        }
    }
}
