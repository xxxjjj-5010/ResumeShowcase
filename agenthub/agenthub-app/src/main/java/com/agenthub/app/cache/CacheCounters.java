package com.agenthub.app.cache;

import java.util.concurrent.atomic.LongAdder;

/**
 * 语义缓存的计数器。两个实现共用一份，避免"内存版能报命中率、Redis 版不能"。
 *
 * <p>用 {@link LongAdder} 而不是 {@code AtomicLong}：缓存路径是每次对话都要走的高频路径，
 * 而 {@code LongAdder} 在高并发累加下没有 CAS 自旋 —— 这里丢掉的精度（读到的不是
 * 严格一致的一瞬间）对"命中率"这个统计量毫无影响。
 */
final class CacheCounters {

    final LongAdder lookups = new LongAdder();
    final LongAdder hits = new LongAdder();
    final LongAdder guardRejections = new LongAdder();
    final LongAdder similarityRejections = new LongAdder();
    final LongAdder stores = new LongAdder();
    final LongAdder expired = new LongAdder();
    final LongAdder evicted = new LongAdder();

    SemanticCache.Stats snapshot() {
        return new SemanticCache.Stats(
                lookups.sum(), hits.sum(), guardRejections.sum(), similarityRejections.sum(),
                stores.sum(), expired.sum(), evicted.sum());
    }

    void reset() {
        lookups.reset();
        hits.reset();
        guardRejections.reset();
        similarityRejections.reset();
        stores.reset();
        expired.reset();
        evicted.reset();
    }
}
