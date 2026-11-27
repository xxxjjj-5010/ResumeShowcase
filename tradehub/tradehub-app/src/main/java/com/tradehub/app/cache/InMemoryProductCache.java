package com.tradehub.app.cache;

import com.tradehub.domain.cache.CacheStats;
import com.tradehub.domain.product.ProductCacheEntry;
import com.tradehub.domain.product.ProductRemoteCache;

import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * L2 的<b>进程内替身</b>：带 TTL 的本地表。
 *
 * <h2>它为什么必须存在，而不是"没 Redis 就别用 L2"</h2>
 * 有这个替身，整套多级缓存的逻辑（命中、回源、回填、逻辑过期、单飞、空值缓存）
 * 都能在<b>没有中间件</b>的环境下被单测钉死 —— 这与本工程"没有中间件也要能起进程、能跑测试"
 * 的硬约束是同一件事。真实现（{@link RedisProductCache}）要负责的只是
 * "把这份数据放到网络上"，读路径的语义两边完全一致。
 *
 * <h2>⚠️ 它不提供任何跨实例语义，所以启用它时启动日志必须留痕</h2>
 * 每个实例各存一份 ⇒ 缓存收益随实例数衰减，且"失效"只能失效自己那一份。
 * 这与 {@code RedisSemanticCache} 那条 WARN 是同一条纪律：
 * 一个静默降级的替身，会让人把"多实例下命中率掉了一半"当成缓存算法的问题。
 *
 * <h2>过期是"读时发现"，不做后台清理</h2>
 * 惰性过期足以保证语义（读到的永远不过期），代价是已过期但没被读到的条目会占着内存。
 * 用一个定时清扫换这点内存，代价是多一个线程与一个"清扫停了怎么办"的问题 ——
 * 而单机演示里条目上限就是商品总数，不值得。
 */
public class InMemoryProductCache implements ProductRemoteCache {

    private final ConcurrentHashMap<String, Stored> table = new ConcurrentHashMap<>();
    private final Clock clock;
    private final CacheCounters counters = new CacheCounters();

    private record Stored(ProductCacheEntry entry, long expiresAtMillis) {
    }

    public InMemoryProductCache(Clock clock) {
        if (clock == null) {
            throw new IllegalArgumentException("clock must not be null");
        }
        this.clock = clock;
    }

    @Override
    public Optional<ProductCacheEntry> get(String skuId) {
        counters.lookup();
        Stored stored = table.get(skuId);
        if (stored == null) {
            counters.miss();
            return Optional.empty();
        }
        if (clock.millis() >= stored.expiresAtMillis()) {
            // 惰性过期：读到才发现。remove(key, value) 是两参形式 ——
            // 单参 remove 会把"刚刚被另一个线程换成新值的条目"也删掉。
            table.remove(skuId, stored);
            counters.evicted();
            counters.miss();
            return Optional.empty();
        }
        counters.hit();
        return Optional.of(stored.entry());
    }

    @Override
    public void put(String skuId, ProductCacheEntry entry, Duration ttl) {
        table.put(skuId, new Stored(entry, clock.millis() + ttl.toMillis()));
    }

    @Override
    public void invalidate(String skuId) {
        table.remove(skuId);
    }

    @Override
    public CacheStats stats() {
        // 进程内表问得到条目数，所以这里给真值（Redis 那边只能给"不适用"）。
        return counters.snapshot(table.size());
    }
}
