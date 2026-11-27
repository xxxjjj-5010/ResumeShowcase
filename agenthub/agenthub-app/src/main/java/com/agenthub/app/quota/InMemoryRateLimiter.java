package com.agenthub.app.quota;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * 进程内令牌桶 —— {@link RedisRateLimiter} 的<b>离线替身</b>。
 *
 * <h2>它为什么必须存在（而不只是"没 Redis 时的凑合"）</h2>
 * 接真 Redis 之后，限流逻辑的正确性就分成了两层：
 * <ol>
 *   <li><b>算法正确性</b>：桶补得对不对、拒绝时给的 retryAfter 准不准 —— 与 Redis 无关；</li>
 *   <li><b>原子性</b>：并发下"读-算-写"不被打断 —— 这才是 Redis + Lua 要解决的问题。</li>
 * </ol>
 * 把 1 留在进程内测，就能在<b>没有 Redis、没有网络、毫秒级</b>的条件下把算法钉死；
 * 真 Redis 的测试只需要验 2。两者混在一个测试里，一旦失败你分不清是自己的算法错了
 * 还是环境没起来 —— 而这两种情况的修法完全不同。
 *
 * <h2>与真实现刻意保持的差异</h2>
 * 这里是<b>单进程</b>状态：多实例部署时每个实例各持一份桶，实际放行量会被放大到
 * 实例数倍。这不是"以后再优化"的取舍，而是这个类<b>只能</b>用于单实例或开发环境的
 * 原因。所以装配时默认走它、且文档和配置项名称都要写明这件事。
 *
 * <h2>时钟为什么注入</h2>
 * 令牌桶的全部行为都依赖"过了多少时间"。用 {@code System::currentTimeMillis} 硬读，
 * 测试就只能靠 {@code Thread.sleep}，既慢又不稳（CI 上偶发失败那种）。
 * 注入之后，测试里时钟前进 1 秒就是<b>一行代码</b>，且完全确定。
 */
public final class InMemoryRateLimiter implements RateLimiter {

    private final LongSupplier clock;
    private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();

    public InMemoryRateLimiter() {
        this(System::currentTimeMillis);
    }

    public InMemoryRateLimiter(LongSupplier clock) {
        this.clock = clock;
    }

    @Override
    public Result tryAcquire(String bucketKey, Policy policy, int permits) {
        Guard.checkPermits(permits, policy);
        // computeIfAbsent 只保证"建桶"这一步原子；桶内的读-算-写要靠 Bucket 自己锁。
        // 两把锁不能合并成锁整个 map —— 那会让一个租户的限流阻塞其它所有租户。
        Bucket bucket = buckets.computeIfAbsent(
                bucketKey, key -> new Bucket(policy.capacity(), clock.getAsLong()));

        synchronized (bucket) {
            long now = clock.getAsLong();
            bucket.refill(policy, now);

            if (bucket.tokens >= permits) {
                bucket.tokens -= permits;
                return Result.allow((int) Math.floor(bucket.tokens));
            }

            double missing = permits - bucket.tokens;
            long waitMillis = (long) Math.ceil(missing / policy.refillPerSecond() * 1000d);
            return Result.deny((int) Math.floor(bucket.tokens), waitMillis);
        }
    }

    /** 当前存活桶数量。供测试断言"没有泄漏"以及运维观测用。 */
    public int bucketCount() {
        return buckets.size();
    }

    private static final class Bucket {

        private double tokens;
        private long lastRefillMillis;

        Bucket(double tokens, long lastRefillMillis) {
            this.tokens = tokens;
            this.lastRefillMillis = lastRefillMillis;
        }

        void refill(Policy policy, long now) {
            long elapsed = now - lastRefillMillis;
            if (elapsed <= 0) {
                // 时钟回拨（NTP 校时）时 elapsed 会是负数。这里选择"不补充"而不是
                // "按负数扣减"：把 lastRefillMillis 留在原地，等时间追上来自动恢复。
                // 反过来处理的话，一次校时就能把所有人的桶瞬间抽干。
                return;
            }
            tokens = Math.min(policy.capacity(), tokens + elapsed / 1000d * policy.refillPerSecond());
            lastRefillMillis = now;
        }
    }
}
