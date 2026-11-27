package com.tradehub.app.config;

import com.tradehub.app.cache.CacheProperties;
import com.tradehub.app.cache.CachingProductRepository;
import com.tradehub.app.cache.CaffeineProductCache;
import com.tradehub.app.cache.InMemoryProductCache;
import com.tradehub.app.cache.InProcessLockRegistry;
import com.tradehub.app.cache.RedisProductCache;
import com.tradehub.app.cache.RedissonDistributedLock;
import com.tradehub.domain.cache.DistributedLock;
import com.tradehub.domain.product.ProductLocalCache;
import com.tradehub.domain.product.ProductRemoteCache;
import com.tradehub.domain.product.ProductRepository;
import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import org.redisson.config.SingleServerConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Clock;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.random.RandomGenerator;

/**
 * 商品读路径的多级缓存装配。
 *
 * <h2>两个开关，四种组合，而只有三种是有意义的</h2>
 * <pre>
 *   cache.enabled=false                       读路径直连数据库（对照臂，无任何缓存 Bean）
 *   cache.enabled=true  + redis-enabled=false  L1 Caffeine + L2 进程内替身 + 进程内单飞锁（离线可跑）
 *   cache.enabled=true  + redis-enabled=true   L1 Caffeine + L2 Redis      + Redisson 单飞锁（多实例）
 * </pre>
 * 后两种的<b>读路径语义完全一致</b>，差别只在"这份共享状态放在哪里"。
 * 这正是本工程一贯的切分（与 {@code agenthub.redis.enabled}、{@code agenthub.pgvector.enabled} 同构）：
 * 开关切的是<b>存储</b>，不是<b>功能</b>。
 *
 * <h2>为什么整个类带 {@code cache.enabled=true} 条件，而 Redis/进程内之争在方法上</h2>
 * 两者作用域不同：前者是"这条读路径有没有缓存"（整个配置类要么全在、要么全不在），
 * 后者是"共享状态放哪"（在缓存存在的前提下二选一）。
 * 把后者提到类级别会需要"两个条件同时成立"的写法，而 {@code @ConditionalOnProperty}
 * 的多个 name 之间是 AND —— 表达不了"cache.enabled=true 且 redis-enabled 为任意值"这个前提。
 *
 * <h2>⚠️ 为什么用 {@code org.redisson:redisson} 而不是 {@code redisson-spring-boot-starter}</h2>
 * 父 pom 里管理的是 starter 的版本，但本模块刻意<b>不</b>引它：
 * starter 会在<b>启动期</b>就建好并连接 Redisson 客户端，于是"Redis 没起"
 * 会从"某个功能不可用"升级成"整个应用起不来"，直接违反本工程的硬约束
 * —— 没有中间件也要能起进程、能跑测试（同一条理由见 {@code pom.xml} 里
 * 关于 rocketmq-spring-boot-starter 的那段注释）。
 *
 * <p>这里用核心包 + {@link #tradeRedissonClient} 在 {@code redis-enabled=true} 时显式创建。
 * 这与"打开开关 = 我确认它可用；不可用就当场失败"这条主张一致：
 * 关着开关时，Redisson 连解析都不会发生，网络上一个包都不发。
 */
@Configuration
@ConditionalOnProperty(name = "tradehub.cache.enabled", havingValue = "true")
@EnableConfigurationProperties(CacheProperties.class)
public class ProductCacheConfiguration {

    private static final Logger log = LoggerFactory.getLogger(ProductCacheConfiguration.class);

    /**
     * L1：本地缓存（Caffeine）。
     *
     * <p>它<b>不需要任何中间件</b>，所以两种 L2 装配下都在 —— 这也是"热点隔离"最便宜的那一半：
     * 热点 SKU 的本地命中连 Redis 往返都省掉了。
     */
    @Bean
    public ProductLocalCache productLocalCache(CacheProperties properties, Clock tradeClock) {
        log.info("商品读路径 L1：Caffeine 本地缓存（上限 {} 条，逻辑过期 {}，物理 TTL {}）",
                properties.l1MaxSize(), properties.l1LogicalTtl(), properties.l1PhysicalTtl());
        return new CaffeineProductCache(tradeClock, properties.l1MaxSize(), properties.l1PhysicalTtl());
    }

    /**
     * 逻辑过期之后的异步刷新执行器。
     *
     * <p>用<b>虚拟线程</b>而不是固定大小平台线程池：一次刷新 = 一次短查询 + 两次缓存写，
     * 而"同时有多少个热点 key 正在刷新"完全是外部负载决定的（可能几十，也可能上千）。
     * 用平台线程池就等于给这个数配一个硬上限，超出的刷新会被排队 ——
     * 于是"逻辑过期已经触发、但刷新在排队"变成一个新的、没人设计过的状态。
     * 虚拟线程让它退化成"有多少就起多少"，而每个刷新只占一个很短的栈。
     *
     * <p>{@code destroyMethod="shutdown"} 而不是 {@code close()}：{@code close()} 会
     * 等待任务结束（最长一天），而应用停机时不该为一个可丢弃的后台优化动作卡住。
     */
    @Bean(destroyMethod = "shutdown")
    public ExecutorService productRefreshExecutor() {
        return Executors.newVirtualThreadPerTaskExecutor();
    }

    // ------------------------------------------------------------------
    // L2 与单飞锁：Redis 真实现 / 进程内替身，两侧条件恰好反向
    // ------------------------------------------------------------------

    /**
     * Redisson 客户端（仅 {@code redis-enabled=true}）。
     *
     * <p>地址刻意复用 {@code spring.data.redis.*}：Lettuce（L2 用）与 Redisson（锁用）
     * 必须指向<b>同一台</b> Redis。各配一处的话，一次手滑就会得到
     * "L2 在 A 实例上、锁在 B 实例上"这种谁也说不清的组合 ——
     * 而症状是"单飞偶尔失效"，既难复现也难归因。
     *
     * <p>{@code Redisson.create} 会在这一步真的连上 Redis。这是刻意的：
     * 开关打开 = 我确认它可用；连不上就启动失败，而不是把一次部署失败换成一次线上事故。
     */
    @Bean(destroyMethod = "shutdown")
    @ConditionalOnProperty(name = "tradehub.cache.redis-enabled", havingValue = "true")
    public RedissonClient tradeRedissonClient(
            @Value("${spring.data.redis.host:127.0.0.1}") String host,
            @Value("${spring.data.redis.port:6379}") int port,
            @Value("${spring.data.redis.password:}") String password,
            @Value("${spring.data.redis.database:0}") int database) {
        Config config = new Config();
        SingleServerConfig server = config.useSingleServer()
                .setAddress("redis://" + host + ":" + port)
                .setDatabase(database)
                // 单飞锁的等待是"最多 200ms"，所以连接超时必须小于它 ——
                // 否则"等连接"会变成实际上的等待上限，而那个数字在配置里根本看不到。
                .setConnectTimeout(1000)
                .setTimeout(1000)
                .setConnectionMinimumIdleSize(2)
                .setConnectionPoolSize(8);
        if (password != null && !password.isBlank()) {
            server.setPassword(password);
        }
        log.info("商品读路径单飞锁：Redisson（{}:{}/db{}）", host, port, database);
        return Redisson.create(config);
    }

    /**
     * L2 的 Redis 实现。
     *
     * <p>注入 {@code StringRedisTemplate}（由 Spring Boot 的 {@code RedisAutoConfiguration}
     * 提供）。它是 Lettuce 实现的，也就是<b>懒连接</b>：服务端不在只会让"真正用到 Redis 的那次
     * 读"失败（而读路径对此的处置是退化成直连数据库，见 {@code RedisProductCache}），
     * 不会让应用启动不起来。这正是选 Lettuce 而不选 Redisson starter 的第二条理由。
     */
    @Bean
    @ConditionalOnProperty(name = "tradehub.cache.redis-enabled", havingValue = "true")
    public ProductRemoteCache redisProductCache(StringRedisTemplate redisTemplate, CacheProperties properties) {
        log.info("商品读路径 L2：Redis（键前缀 {}）—— 多实例共享一份，回源只穿透一次",
                properties.redisKeyPrefix());
        return new RedisProductCache(redisTemplate, properties.redisKeyPrefix());
    }

    @Bean
    @ConditionalOnProperty(name = "tradehub.cache.redis-enabled", havingValue = "true")
    public DistributedLock redissonDistributedLock(RedissonClient tradeRedissonClient) {
        return new RedissonDistributedLock(tradeRedissonClient);
    }

    /**
     * 进程内 L2 替身。
     *
     * <p>条件与上面两侧恰好反向（{@code havingValue="false", matchIfMissing=true}）——
     * 这是本工程的固定写法：宁可写两遍相反的显式条件，也不要用 {@code @ConditionalOnMissingBean}
     * 那种"依赖 Bean 定义顺序"的写法。后者的失效方式是"两个都装上"或"一个都没装上"，
     * 而症状要到注入点才暴露。
     *
     * <p>WARN 是必须留的（与 {@code agenthub} 侧的语义缓存替身同一条纪律）：
     * 一个静默降级的替身，会让人把"多实例下缓存收益减半"当成缓存算法的问题。
     */
    @Bean
    @ConditionalOnProperty(name = "tradehub.cache.redis-enabled", havingValue = "false", matchIfMissing = true)
    public ProductRemoteCache inMemoryProductCache(Clock tradeClock) {
        log.warn("商品读路径 L2：进程内替身（未开启 tradehub.cache.redis-enabled）—— "
                + "每个实例各存一份，多实例部署时缓存收益随实例数衰减，且失效只影响本实例");
        return new InMemoryProductCache(tradeClock);
    }

    @Bean
    @ConditionalOnProperty(name = "tradehub.cache.redis-enabled", havingValue = "false", matchIfMissing = true)
    public DistributedLock inProcessLockRegistry() {
        log.warn("商品读路径单飞锁：进程内替身（未开启 tradehub.cache.redis-enabled）—— "
                + "多实例部署时每个实例各穿透一次数据库，单飞收益从 1 次退化为 N 次（N = 实例数）");
        return new InProcessLockRegistry();
    }

    // ------------------------------------------------------------------

    /**
     * 缓存装饰器，注册为 {@code ProductRepository} 的主实现。
     *
     * <p>⚠️ 参数上必须有 {@code @Qualifier("productRepository")}：容器里有<b>两个</b>
     * {@code ProductRepository}（底下那个真仓储 + 这个装饰器），不加限定符会变成
     * 自己注入自己（{@code StackOverflowError} 或循环依赖），而不是"注入被包装者"。
     * 这个 {@code @Qualifier} 是本类里最容易漏、也最容易查错的一处。
     *
     * <p>用 {@code @Primary} 而不是把裸仓储标记成非候选：装饰器是"默认应当被拿到的那一个"，
     * 而裸仓储仍然要能被显式注入（诊断端点、集成测试都需要"绕过缓存直接读库"的能力 ——
     * 那正是验证"缓存有没有骗人"的唯一手段）。
     */
    @Bean
    @Primary
    public ProductRepository cachedProductRepository(@Qualifier("productRepository") ProductRepository delegate,
                                                     ProductLocalCache productLocalCache,
                                                     ProductRemoteCache productRemoteCache,
                                                     DistributedLock productSingleFlightLock,
                                                     CacheProperties properties,
                                                     Clock tradeClock,
                                                     ExecutorService productRefreshExecutor) {
        log.info("商品读路径：多级缓存已装配（L1 = Caffeine，L2 = {}）"
                        + "；A/B 对照臂 = tradehub.cache.enabled",
                properties.isRedisEnabled() ? "Redis" : "进程内替身");
        // ⚠️ 这里刻意【不】用 RandomGenerator.getDefault()，理由是一次真部署踩出来的：
        //   getDefault() 解析出的默认算法是 L32X64MixRandom，它由**可选模块 jdk.random** 提供。
        //   jlink 出来的精简运行时里没有这个模块 —— eclipse-temurin:21-jre 实测只有 49 个模块
        //   （available factories 只剩 Random / SecureRandom / SplittableRandom 三个 Legacy 实现），
        //   于是容器启动期直接抛：
        //     IllegalArgumentException: No implementation of the random number generator
        //     algorithm "L32X64MixRandom" is available
        //   而同一个 jar 在完整 JDK 上跑得好好的（宿主机一直如此），所以这是一个
        //   **只在"打包成精简运行时"时才现形的隐藏模块依赖** —— 编译期与单测都不会报。
        //   RandomGenerator.of("Random") 落在 java.base 自带的那一组里，两种运行时都在，
        //   返回的 java.util.Random 又是线程安全的（这个字段是跨线程共享的抖动来源）。
        return new CachingProductRepository(delegate, productLocalCache, productRemoteCache,
                productSingleFlightLock, properties, tradeClock, productRefreshExecutor,
                RandomGenerator.of("Random"));
    }
}
