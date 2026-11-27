package com.agenthub.app.quota;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * 进程内 Token 配额 —— {@link RedisTokenQuota} 的<b>离线替身</b>，定位与
 * {@link InMemoryRateLimiter} 一致：把"窗口算术对不对"留在这里测，
 * 把"并发计数准不准"留给真 Redis 测。
 *
 * <h2>窗口切换为什么是懒的</h2>
 * 没有定时任务去"每天零点清空计数"，而是在每次读写时比对当前窗口起点：
 * 与记录不一致就视作 0。这样做的收益是<b>不需要任何调度基础设施</b> ——
 * 定时清理在单实例下简单，在多实例下立刻变成"谁负责清、清了别人的怎么办"的分布式问题，
 * 而懒切换天然是幂等、无状态的。
 *
 * <p>代价是过期数据会留在内存里。所以这里在切换窗口时顺手把该 key 的旧值覆盖掉，
 * 并保留 {@link #scopeCount()} 供观测；真实现那边则由 Redis 的 TTL 负责回收。
 */
public final class InMemoryTokenQuota implements TokenQuota {

    private final LongSupplier clock;
    private final Map<String, Counter> counters = new ConcurrentHashMap<>();

    public InMemoryTokenQuota() {
        this(System::currentTimeMillis);
    }

    public InMemoryTokenQuota(LongSupplier clock) {
        this.clock = clock;
    }

    @Override
    public Decision check(String scopeKey, Policy policy) {
        long now = clock.getAsLong();
        long windowStart = QuotaWindow.startOf(now, policy.window());
        Counter counter = counters.computeIfAbsent(scopeKey, key -> new Counter(windowStart));
        synchronized (counter) {
            counter.rollIfNeeded(windowStart);
            return Decision.of(counter.used, policy, QuotaWindow.resetAfterSeconds(now, policy.window()));
        }
    }

    @Override
    public long record(String scopeKey, long tokens, Policy policy) {
        if (tokens < 0) {
            throw new IllegalArgumentException("用量不能为负，收到 " + tokens);
        }
        long now = clock.getAsLong();
        long windowStart = QuotaWindow.startOf(now, policy.window());
        Counter counter = counters.computeIfAbsent(scopeKey, key -> new Counter(windowStart));
        synchronized (counter) {
            counter.rollIfNeeded(windowStart);
            counter.used += tokens;
            return counter.used;
        }
    }

    /** 当前正在计数的 scope 数量。 */
    public int scopeCount() {
        return counters.size();
    }

    private static final class Counter {

        private long windowStart;
        private long used;

        Counter(long windowStart) {
            this.windowStart = windowStart;
        }

        void rollIfNeeded(long currentWindowStart) {
            if (windowStart != currentWindowStart) {
                windowStart = currentWindowStart;
                used = 0L;
            }
        }
    }
}
