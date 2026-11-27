package com.tradehub.domain.cache;

/**
 * 某一层缓存的计数快照（不可变）。
 *
 * <h2>{@code entries = -1} 的含义是"问不到"，不是"0 条"</h2>
 * 共享缓存（Redis）报不出"一共有多少 key" —— 这不是实现偷懒：Redis 里安全枚举 key 的手段
 * （{@code SCAN}）在大库上代价可观，而"缓存里有多少条"是个排障问题、不是一个业务问题。
 * 用 {@code -1} 明确表示"不适用"，比报 {@code 0} 好得多：<b>报 0 会被读成"缓存是空的"</b>，
 * 而那是一个完全不同、而且会把人引向错误方向的结论。
 *
 * <h2>{@code errors} 必须单独计数，不能并进 {@code misses}</h2>
 * "没命中"与"Redis 连不上"在命中率上是同一个结果，在处置上完全相反：
 * 前者调容量/TTL，后者去修链路。并进 misses 之后，一次 Redis 抖动会表现为
 * "命中率突然掉下来"，于是所有人都在调缓存参数，而真正的问题在别处。
 */
public record CacheStats(long lookups,
                         long hits,
                         long misses,
                         long staleServed,
                         long evictions,
                         long errors,
                         long entries) {

    /** 不适用（问不到条目数）。 */
    public static final long ENTRIES_NOT_AVAILABLE = -1;

    public static CacheStats empty() {
        return new CacheStats(0, 0, 0, 0, 0, 0, ENTRIES_NOT_AVAILABLE);
    }

    public double hitRate() {
        return lookups == 0 ? 0.0 : (double) hits / lookups;
    }
}
