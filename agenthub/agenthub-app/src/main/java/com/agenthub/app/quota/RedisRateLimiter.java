package com.agenthub.app.quota;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;

import java.util.List;

/**
 * Redis + Lua 令牌桶 —— 跨实例、跨进程共享一份桶状态的真实现。
 *
 * <h2>为什么整段逻辑必须写在 Lua 里，而不是 Java 里调几条命令</h2>
 * "读桶 → 按流逝时间补令牌 → 判断 → 扣减 → 写回"这五步如果拆成五条 Redis 命令，
 * 中间任何一个空隙都可能被另一个实例插进来：
 * <pre>
 *   实例 A: GET tokens = 1      （够，准备放行）
 *   实例 B: GET tokens = 1      （也够，也准备放行）
 *   实例 A: SET tokens = 0      （扣掉）
 *   实例 B: SET tokens = 0      （又扣一次，但真实消耗是 2 个令牌只扣了 1 个）
 * </pre>
 * 结果是"容量 1 的桶放行了 2 个请求"。并发越高超发越严重，而且<b>本地永远复现不了</b>。
 * Redis 执行 Lua 脚本期间不处理其它命令，五步合成一步就有了原子性。
 *
 * <h2>为什么不用 INCR + EXPIRE 那种简单写法</h2>
 * 那是固定窗口计数，不是令牌桶：它无法表达"允许突发"（桶容量 > 速率），
 * 且窗口边界会放行双倍流量。要限的是"长期平均 + 有界突发"，就必须存
 * "当前令牌数 + 上次补充时刻"两个值，也就是必须用 hash + 脚本。
 *
 * <h2>与 {@link InMemoryRateLimiter} 的关系</h2>
 * <b>算法完全一致</b>，区别只有一个：这里的"读-算-写"由 Redis 保证原子，
 * 那里的由 {@code synchronized} 保证。所以算法层面的用例可以只在内存实现上跑
 * （快且确定），Redis 实现的测试只需要验"并发下不超发"这一条。
 *
 * <h2>脚本返回值的坑</h2>
 * Lua 返回的 table 会被 Redis 按 RESP 转成整数数组，<b>浮点会被截断</b>。
 * 所以剩余令牌必须显式 {@code math.floor} —— 否则 "0.9 个令牌" 回给 Java 变成 0，
 * 会被误判成"桶空了"，而真实语义是"还差一点点"。
 */
public final class RedisRateLimiter implements RateLimiter {

    /**
     * 返回 {@code [allowed, remaining, retryAfterMillis]}。
     *
     * <p>{@code ttl} 由 Java 侧算好传进来（桶补满所需毫秒数）。放在 Lua 里算也行，
     * 但那样脚本就得同时理解"容量/速率"和"过期策略"两件事；
     * 分开之后脚本只负责桶本身，过期只是缓存淘汰，不参与限流语义。
     */
    private static final String ACQUIRE_LUA = """
            local key  = KEYS[1]
            local now  = tonumber(ARGV[1])
            local rate = tonumber(ARGV[2])
            local cap  = tonumber(ARGV[3])
            local want = tonumber(ARGV[4])
            local ttl  = tonumber(ARGV[5])

            local cur    = redis.call('HMGET', key, 'tokens', 'ts')
            local tokens = tonumber(cur[1])
            local ts     = tonumber(cur[2])
            if tokens == nil then
              tokens = cap
              ts = now
            end

            local elapsed = now - ts
            if elapsed < 0 then elapsed = 0 end

            tokens = tokens + (elapsed / 1000.0) * rate
            if tokens > cap then tokens = cap end

            local allowed = 0
            local retry = 0
            if tokens >= want then
              tokens = tokens - want
              allowed = 1
            else
              retry = math.ceil(((want - tokens) / rate) * 1000.0)
              if retry < 1 then retry = 1 end
            end

            redis.call('HSET', key, 'tokens', tokens, 'ts', now)
            redis.call('PEXPIRE', key, ttl)
            return {allowed, math.floor(tokens), retry}
            """;

    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> SCRIPT =
            new DefaultRedisScript<>(ACQUIRE_LUA, List.class);

    private final StringRedisTemplate redis;
    private final String keyPrefix;

    public RedisRateLimiter(StringRedisTemplate redis, String keyPrefix) {
        this.redis = redis;
        this.keyPrefix = keyPrefix == null ? "" : keyPrefix;
    }

    @Override
    public Result tryAcquire(String bucketKey, Policy policy, int permits) {
        Guard.checkPermits(permits, policy);

        List<?> raw = redis.execute(
                SCRIPT,
                List.of(keyPrefix + "rl:" + bucketKey),
                String.valueOf(System.currentTimeMillis()),
                String.valueOf(policy.refillPerSecond()),
                String.valueOf(policy.capacity()),
                String.valueOf(permits),
                String.valueOf(policy.refillAllMillis()));

        if (raw == null || raw.size() < 3) {
            // 脚本返回结构不对只可能是脚本被改坏了。宁可抛出去也不要猜一个默认值 ——
            // 猜成"放行"等于限流器静默失效，猜成"拒绝"等于全站 429。
            throw new IllegalStateException("限流脚本返回结构异常: " + raw);
        }

        boolean allowed = asLong(raw.get(0)) == 1L;
        int remaining = (int) asLong(raw.get(1));
        long retryAfter = asLong(raw.get(2));
        return allowed ? Result.allow(remaining) : Result.deny(remaining, retryAfter);
    }

    /** Redis 的数字回包可能是 {@code Long}，也可能是字符串（取决于脚本/协议版本），两种都认。 */
    private static long asLong(Object value) {
        if (value instanceof Number n) {
            return n.longValue();
        }
        return Long.parseLong(String.valueOf(value));
    }
}
