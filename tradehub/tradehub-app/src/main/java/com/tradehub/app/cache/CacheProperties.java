package com.tradehub.app.cache;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * 商品读路径的多级缓存配置（{@code tradehub.cache.*}）。
 *
 * <h2>为什么"缓存开关"与"缓存后端开关"是两个开关</h2>
 * 它们回答的是两个不同的问题，混在一起就没法做对照实验：
 * <pre>
 *   enabled       这条读路径<b>用不用</b>缓存 —— 关掉它就是"直连数据库"那一臂
 *   redis-enabled 缓存里 L2 与互斥锁用<b>真 Redis/Redisson</b> 还是进程内替身
 * </pre>
 * 把两者合成一个之后，"量一下缓存带来了多少收益"就必须改代码（去掉缓存那一层），
 * 而改过代码的两臂量出来的差值里混着代码路径差异，说不清是缓存的功劳。
 * 现在它是同一个程序、同一个镜像，只有一个配置位不同 —— 这才是可比的对照。
 *
 * <h2>为什么 {@code enabled} 是包装类型 {@link Boolean}</h2>
 * 与 {@code TradeStorageProperties} 同一条理由：{@code record} 没有默认值，
 * 缺配置时 {@code boolean} 会静默拿到 {@code false}，于是「没配」与「显式关掉」
 * 变得不可分辨 —— 而这两件事的排障方向相反（前者是漏写配置，后者是有人故意关了它）。
 *
 * <h2>参数在访问器里校验，非法值让启动失败</h2>
 * 与 {@code OrderTimeoutProperties} 同一主张：这类参数出错时的表现是
 * "缓存行为诡异但日志正常"（例如物理 TTL 短于逻辑 TTL，于是逻辑过期永远等不到 ——
 * 热点隔离静默失效）。把一次线上异常换成一次部署失败。
 *
 * @param enabled     是否给读路径装配多级缓存。{@code false} = 直连数据库（对照臂）
 * @param redisEnabled L2 与互斥锁是否走真 Redis + Redisson。{@code false} = 进程内替身
 * @param l1          本地缓存（Caffeine）参数
 * @param l2          共享缓存参数
 * @param singleFlight 单飞回源参数
 * @param redis       Redis 键前缀等
 */
@ConfigurationProperties(prefix = "tradehub.cache")
public record CacheProperties(Boolean enabled,
                              Boolean redisEnabled,
                              L1 l1,
                              L2 l2,
                              SingleFlight singleFlight,
                              Redis redis) {

    /** 本地缓存的条目上限：热点 SKU 通常只有几十个，这个值给的是"不会被冷数据挤掉热点"的余量。 */
    public static final int DEFAULT_L1_MAX_SIZE = 1000;

    /** 逻辑过期时长：过了它就先返回旧值 + 异步刷新（抗热点击穿）。 */
    public static final Duration DEFAULT_L1_LOGICAL_TTL = Duration.ofSeconds(30);

    /** 共享缓存 TTL：它才是"这份数据最多旧多久"的真正答案。 */
    public static final Duration DEFAULT_L2_TTL = Duration.ofMinutes(5);

    /** TTL 抖动上限（防雪崩）：让到期时刻散开，避免同一秒集体回源。 */
    public static final Duration DEFAULT_L2_TTL_JITTER = Duration.ofSeconds(30);

    /** 空值 TTL（防穿透）：必须明显短于正常 TTL，否则"刚上架"会被判成"不存在"。 */
    public static final Duration DEFAULT_L2_NEGATIVE_TTL = Duration.ofSeconds(30);

    /** 单飞等锁上限。超过它就退化成"直接回源"，而不是继续等。 */
    public static final Duration DEFAULT_SINGLE_FLIGHT_WAIT = Duration.ofMillis(200);

    /** 没抢到锁时的短等时长：持锁者通常刚好在这个窗口内填好。 */
    public static final Duration DEFAULT_SINGLE_FLIGHT_RETRY_BACKOFF = Duration.ofMillis(20);

    /** 默认键前缀。两个工程共用一个 Redis 实例，前缀是它们之间唯一的隔离手段。 */
    public static final String DEFAULT_REDIS_KEY_PREFIX = "hub:tradehub:pc:";

    /** 本地缓存参数。 */
    public record L1(Integer maxSize, Duration logicalTtl, Duration physicalTtl) {
    }

    /** 共享缓存参数。 */
    public record L2(Duration ttl, Duration ttlJitter, Duration negativeTtl) {
    }

    /**
     * 单飞参数。
     *
     * <p>⚠️ 组件名刻意<b>不</b>叫 {@code wait}：{@code record} 的组件会生成同名访问器，
     * 而 {@code wait} 与 {@link Object#wait()} 撞名 —— 编译器会报"记录组件名称 wait 非法"，
     * 就算绕过它，调用点 {@code singleFlight.wait()} 也会被解析成那个返回 {@code void} 的
     * 无参方法，于是"等锁上限"变成"永远等不到"，而现象只是"单飞偶尔不生效"。
     * 配置键因此是 {@code tradehub.cache.single-flight.lock-wait}。
     */
    public record SingleFlight(Duration lockWait, Duration retryBackoff) {
    }

    /** Redis 参数。 */
    public record Redis(String keyPrefix) {
    }

    public boolean isEnabled() {
        return Boolean.TRUE.equals(enabled);
    }

    public boolean isRedisEnabled() {
        return Boolean.TRUE.equals(redisEnabled);
    }

    public int l1MaxSize() {
        int value = l1 == null || l1.maxSize() == null ? DEFAULT_L1_MAX_SIZE : l1.maxSize();
        if (value < 1) {
            throw new IllegalStateException("tradehub.cache.l1.max-size 必须 >= 1，实际 " + value);
        }
        return value;
    }

    public Duration l1LogicalTtl() {
        return positive(l1 == null ? null : l1.logicalTtl(), DEFAULT_L1_LOGICAL_TTL,
                "tradehub.cache.l1.logical-ttl");
    }

    /**
     * Caffeine 的物理 TTL。
     *
     * <p>⚠️ 它<b>必须明显大于</b>逻辑过期时长，这不是"两个差不多的值"：
     * 逻辑过期要靠"过期后条目还在"才能返回旧值，物理 TTL 一旦贴近逻辑 TTL，
     * 条目会先被 Caffeine 淘汰掉 —— 于是走了未命中路径，热点隔离整套静默失效，
     * 而现象只是"命中率比预期低一点"，很难联想到是这两个参数的关系。
     * 所以这里把这条关系做成启动期校验，而不是写进注释靠人记。
     */
    public Duration l1PhysicalTtl() {
        Duration physical = positive(l1 == null ? null : l1.physicalTtl(), Duration.ofMinutes(5),
                "tradehub.cache.l1.physical-ttl");
        Duration logical = l1LogicalTtl();
        if (physical.compareTo(logical) <= 0) {
            throw new IllegalStateException("tradehub.cache.l1.physical-ttl 必须大于 logical-ttl"
                    + "（否则条目会先被物理淘汰，逻辑过期机制失效）：physical=" + physical
                    + " logical=" + logical);
        }
        return physical;
    }

    public Duration l2Ttl() {
        return positive(l2 == null ? null : l2.ttl(), DEFAULT_L2_TTL, "tradehub.cache.l2.ttl");
    }

    public Duration l2TtlJitter() {
        Duration value = l2 == null ? null : l2.ttlJitter();
        if (value == null) {
            return DEFAULT_L2_TTL_JITTER;
        }
        if (value.isNegative()) {
            throw new IllegalStateException("tradehub.cache.l2.ttl-jitter 不能为负，实际 " + value);
        }
        return value;
    }

    public Duration l2NegativeTtl() {
        return positive(l2 == null ? null : l2.negativeTtl(), DEFAULT_L2_NEGATIVE_TTL,
                "tradehub.cache.l2.negative-ttl");
    }

    public Duration singleFlightWait() {
        Duration value = singleFlight == null ? null : singleFlight.lockWait();
        if (value == null) {
            return DEFAULT_SINGLE_FLIGHT_WAIT;
        }
        if (value.isNegative()) {
            throw new IllegalStateException("tradehub.cache.single-flight.lock-wait 不能为负，实际 " + value);
        }
        return value;
    }

    public Duration singleFlightRetryBackoff() {
        Duration value = singleFlight == null ? null : singleFlight.retryBackoff();
        if (value == null) {
            return DEFAULT_SINGLE_FLIGHT_RETRY_BACKOFF;
        }
        if (value.isNegative()) {
            throw new IllegalStateException("tradehub.cache.single-flight.retry-backoff 不能为负，实际 " + value);
        }
        return value;
    }

    public String redisKeyPrefix() {
        String value = redis == null ? null : redis.keyPrefix();
        return value == null || value.isBlank() ? DEFAULT_REDIS_KEY_PREFIX : value.trim();
    }

    private static Duration positive(Duration candidate, Duration fallback, String key) {
        Duration value = candidate == null ? fallback : candidate;
        if (value.isZero() || value.isNegative()) {
            throw new IllegalStateException(key + " 必须为正，实际 " + value);
        }
        return value;
    }
}
