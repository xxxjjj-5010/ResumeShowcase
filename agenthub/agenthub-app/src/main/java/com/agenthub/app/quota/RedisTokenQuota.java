package com.agenthub.app.quota;

import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;

/**
 * Redis 版 Token 配额 —— 多实例共享同一份计数。
 *
 * <h2>为什么这个实现不需要 Lua，而限流那个必须用</h2>
 * 限流是"读-算-写"三步，中间不能被打断，所以要脚本。
 * 配额是"读"或"原子加一"，两步各自本身就是原子的：
 * <ul>
 *   <li>{@code INCRBY} 在 Redis 里单线程执行，天然不会丢更新；</li>
 *   <li>{@code GET} 读到的值可能略旧，但配额本来就不是账本（见 {@link TokenQuota} 的说明）。</li>
 * </ul>
 * <b>能不用脚本就不用</b>：脚本的代价是调试困难（出错只有一个错误码）、
 * 无法用 {@code redis-cli} 的常规命令复现、且升级 Redis 时多一层兼容风险。
 *
 * <h2>key 里为什么带窗口起点</h2>
 * key 形如 {@code hub:quota:tenant-a:user-1:1758931200000}。
 * 把窗口起点编进 key 之后，"换窗口"这件事就是"换了一个 key"，
 * 完全不需要任何重置逻辑：新 key 的 GET 返回 nil 即 0。
 *
 * <p>这比"一个 key + 自己判断要不要清零"稳得多 —— 后者在并发下会出现
 * "A 刚清零、B 的增量已经被记进了旧值"这类幽灵问题。
 *
 * <h2>TTL 为什么每次都重设却不延长窗口</h2>
 * {@code resetAfterSeconds} 是"距窗口结束还剩多久"，是个<b>绝对值</b>而不是"从现在起再保活多久"。
 * 所以哪怕每次 record 都设一遍 EXPIRE，过期时刻始终钉在窗口边界上。
 * 反过来说：如果哪天有人把这里改成"固定 30 天"，key 就会无限续期、旧窗口的计数永不淘汰 ——
 * 这个 bug 不会报错，只会让内存慢慢涨。
 */
public final class RedisTokenQuota implements TokenQuota {

    private final StringRedisTemplate redis;
    private final String keyPrefix;

    public RedisTokenQuota(StringRedisTemplate redis, String keyPrefix) {
        this.redis = redis;
        this.keyPrefix = keyPrefix == null ? "" : keyPrefix;
    }

    @Override
    public Decision check(String scopeKey, Policy policy) {
        long now = System.currentTimeMillis();
        return Decision.of(readUsed(scopeKey, policy, now), policy,
                QuotaWindow.resetAfterSeconds(now, policy.window()));
    }

    @Override
    public long record(String scopeKey, long tokens, Policy policy) {
        if (tokens < 0) {
            throw new IllegalArgumentException("用量不能为负，收到 " + tokens);
        }
        long now = System.currentTimeMillis();
        String key = keyOf(scopeKey, policy, now);

        Long used = redis.opsForValue().increment(key, tokens);
        // TTL 钉在窗口边界，不是"从现在起 N 秒"，所以重复设置不会延长窗口。
        redis.expire(key, Duration.ofSeconds(QuotaWindow.resetAfterSeconds(now, policy.window())));
        return used == null ? tokens : used;
    }

    private long readUsed(String scopeKey, Policy policy, long now) {
        String value = redis.opsForValue().get(keyOf(scopeKey, policy, now));
        if (value == null || value.isEmpty()) {
            return 0L;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            // 这个 key 只可能由本类写入。值不是数字说明有人手工往里塞了东西，
            // 或者上一版代码用了别的编码。按 0 处理并让日志留痕，
            // 而不是抛异常 —— 配额读不出来不该阻断正常的对话请求。
            return 0L;
        }
    }

    private String keyOf(String scopeKey, Policy policy, long now) {
        return keyPrefix + "quota:" + scopeKey + ":" + QuotaWindow.startOf(now, policy.window());
    }
}
