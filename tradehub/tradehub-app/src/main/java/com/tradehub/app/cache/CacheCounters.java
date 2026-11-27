package com.tradehub.app.cache;

import com.tradehub.domain.cache.CacheStats;

import java.util.concurrent.atomic.LongAdder;

/**
 * 一层缓存的计数器（可累加，读时取快照）。
 *
 * <h2>为什么用 {@code LongAdder} 而不是 {@code AtomicLong}</h2>
 * 读路径上的每一次缓存访问都会打一次计数。{@code AtomicLong} 在并发下是一次 CAS 自旋，
 * 高并发时它会变成一个新的热点行 —— 也就是"为了观测缓存而给缓存加了一个争用点"。
 * {@code LongAdder} 把写分散到多个 cell，代价是读到的快照是<b>近似一致</b>
 * （某个 cell 的增量可能落在下一次读里）。对计数器来说这是完全可以接受的取舍：
 * 缓存命中率本来就是一个统计量，不是账目。
 */
public final class CacheCounters {

    private final LongAdder lookups = new LongAdder();
    private final LongAdder hits = new LongAdder();
    private final LongAdder misses = new LongAdder();
    private final LongAdder staleServed = new LongAdder();
    private final LongAdder evictions = new LongAdder();
    private final LongAdder errors = new LongAdder();

    /** 一次查询（无论命中与否）。 */
    public void lookup() {
        lookups.increment();
    }

    public void hit() {
        hits.increment();
    }

    public void miss() {
        misses.increment();
    }

    /**
     * 交出了一条<b>逻辑过期</b>的记录（旧值）。
     *
     * <p>它与 {@link #hit()} 会同时加一，这是刻意的：这条记录既是一次命中（用户拿到了数据），
     * 又是一条旧数据（需要有人去刷新）。只记命中会掩盖"我们的响应其实在变旧"这件事。
     */
    public void staleServed() {
        staleServed.increment();
    }

    public void evicted() {
        evictions.increment();
    }

    public void error() {
        errors.increment();
    }

    public CacheStats snapshot(long entries) {
        return new CacheStats(lookups.sum(), hits.sum(), misses.sum(),
                staleServed.sum(), evictions.sum(), errors.sum(), entries);
    }
}
