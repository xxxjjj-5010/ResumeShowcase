package com.tradehub.app.cache;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.tradehub.domain.cache.CacheStats;
import com.tradehub.domain.product.ProductCacheEntry;
import com.tradehub.domain.product.ProductLocalCache;

import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.LongAdder;

/**
 * L1 —— Caffeine 本地缓存。
 *
 * <h2>这里只做"本地"，不做"共享"，两件事分开才有意义</h2>
 * Caffeine 是进程内缓存：每个实例各存一份。它在读路径上的价值<b>不是</b>"少查数据库"
 * （那是 L2 的活），而是"热点 SKU 的一次读取完全不碰网络" ——
 * 本地命中连 Redis 都不需要往返。所以它的命中率随实例数上升而下降
 * （N 个实例各存一份，单实例的命中率被摊薄到约 1/N），这是本地缓存的固有形状，
 * 不是缺陷；代价换来的是"击穿单个热点 key 的流量不需要 1/N 个 Redis 往返"。
 *
 * <h2>为什么命中/未命中用 Caffeine 自己的统计，而 {@code staleServed} 用本类自己的</h2>
 * 命中与淘汰数字如果能被库算出来，就不要自己再记一遍 —— 两份账迟早会不一致，
 * 而不一致的那一份你永远不知道是哪一个错了。但"交出一条逻辑过期的记录"这件事
 * Caffeine 不知道（对它来说那就是一次普通命中），所以只有这一个计数由本类维护。
 *
 * <h2>物理 TTL 由 Caffeine 管，逻辑过期由调用方判</h2>
 * 两层 TTL 的差别见 {@link ProductCacheEntry} 与 {@code CacheProperties#l1PhysicalTtl()}。
 * 这里不实现"过期即淘汰"：
 * {@link #get} 把条目原样交出去，调用方判 {@code logicallyExpiredAt} 再决定"返回旧值 + 异步刷新"。
 */
public class CaffeineProductCache implements ProductLocalCache {

    private final Cache<String, ProductCacheEntry> cache;
    private final Clock clock;

    /** 交出逻辑过期记录（旧值）的次数。见类注释：Caffeine 不认这件事，只有本类知道。 */
    private final LongAdder staleServed = new LongAdder();

    /** 出现在统计里的异常次数。本地缓存的实现在这里基本不会失败，留着是为了两侧口径一致。 */
    private final LongAdder errors = new LongAdder();

    /**
     * @param clock 判逻辑过期用的时钟。注入而不是 {@code System.currentTimeMillis()}：
     *              "逻辑过期"是本类唯一需要判时间的动作，而它必须能在单测里被拨动 ——
     *              否则测它只能靠 {@code Thread.sleep(逻辑TTL)}，既慢又会在负载高时随机变红。
     */
    public CaffeineProductCache(Clock clock, int maxSize, Duration physicalTtl) {
        if (clock == null) {
            throw new IllegalArgumentException("clock must not be null");
        }
        if (maxSize < 1) {
            throw new IllegalArgumentException("maxSize 必须 >= 1，实际 " + maxSize);
        }
        this.clock = clock;
        this.cache = Caffeine.newBuilder()
                .maximumSize(maxSize)
                .expireAfterWrite(physicalTtl)
                // recordStats() 打开统计。不开它，stats() 会把一切报成 0 —— 而"0 命中"
                // 与"没在统计"在端点上长得一模一样，会让人以为缓存整个没生效。
                .recordStats()
                .build();
    }

    @Override
    public Optional<ProductCacheEntry> get(String skuId) {
        try {
            ProductCacheEntry entry = cache.getIfPresent(skuId);
            if (entry == null) {
                return Optional.empty();
            }
            if (entry.logicallyExpiredAt(clock.millis())) {
                staleServed.increment();
            }
            return Optional.of(entry);
        } catch (RuntimeException e) {
            errors.increment();
            return Optional.empty();
        }
    }

    @Override
    public Optional<ProductCacheEntry> peek(String skuId) {
        // 与 get 的唯一差别：不记 staleServed。它读到的旧条目没有交给任何人
        // （见 ProductLocalCache#peek），把它算进"交出了旧值"会让那个指标失去意义。
        // 失败仍然计数：一次读失败就是一次失败，与它是谁发起的无关。
        try {
            return Optional.ofNullable(cache.getIfPresent(skuId));
        } catch (RuntimeException e) {
            errors.increment();
            return Optional.empty();
        }
    }

    @Override
    public void put(String skuId, ProductCacheEntry entry) {
        try {
            cache.put(skuId, entry);
        } catch (RuntimeException e) {
            errors.increment();
        }
    }

    @Override
    public void invalidate(String skuId) {
        try {
            cache.invalidate(skuId);
        } catch (RuntimeException e) {
            errors.increment();
        }
    }

    @Override
    public CacheStats stats() {
        com.github.benmanes.caffeine.cache.stats.CacheStats own = cache.stats();
        // 注意 requestCount() 而不是 hit+miss：Caffeine 的 requestCount 就是这两者之和，
        // 用它更不容易在我这里写错一个加法。
        return new CacheStats(own.requestCount(), own.hitCount(), own.missCount(),
                staleServed.sum(), own.evictionCount(), errors.sum(), cache.estimatedSize());
    }
}
