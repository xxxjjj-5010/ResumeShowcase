package com.agenthub.app.quota;

/**
 * 令牌桶限流端口。
 *
 * <h2>为什么是令牌桶，不是固定窗口计数</h2>
 * 固定窗口（"每分钟最多 N 次"）有两个绕不开的问题：
 * 一是<b>边界突刺</b> —— 第 59 秒打满 N 次、第 61 秒又能打满 N 次，两秒内实际放行 2N；
 * 二是<b>无法表达"突发容忍"</b> —— 一个用户攒了 5 分钟的额度，一次爆发用掉是合理的，
 * 固定窗口会把它当成滥用。
 *
 * <p>令牌桶用「容量（桶多大）+ 补充速率（每秒回多少）」两个参数同时表达
 * "平均速率"和"允许的突发量"，这也是它成为主流网关默认算法的原因。
 *
 * <h2>为什么端口方法要收 {@link Policy}</h2>
 * 策略是<b>按租户/按用户</b>配的（免费租户 5 QPS、付费租户 50 QPS）。
 * 如果把容量写死在实现类的构造参数里，接真 Redis 时就得为每个租户各建一个
 * 客户端实例，而 Redis 那边其实是<b>一个脚本 + 一个 key 前缀</b>的事。
 * 把策略作为调用参数传进去，实现才能做到"一份代码服务所有租户"。
 *
 * <h2>为什么返回 Result 而不是抛异常</h2>
 * 被限流是<b>预期内的正常结果</b>，不是故障。用异常表达会让"每秒有 1% 的请求
 * 被限流"这件事在日志里和真正的错误混在一起，也会让调用方被迫写 try/catch 去
 * 区分"限流"和"Redis 挂了"——而这两件事的处理方式完全不同：
 * 前者返回 429 + Retry-After，后者应该<b>放行</b>（见 {@code QuotaConfiguration} 的降级说明）。
 */
public interface RateLimiter {

    /**
     * 尝试从桶里取走 {@code permits} 个令牌。
     *
     * @param bucketKey 桶标识。调用方负责拼租户/用户维度，例如 {@code tenant-a:user-1}
     * @param policy    桶的容量与补充速率
     * @param permits   本次要取的数量
     * @return 判定结果；{@code allowed=false} 时 {@code retryAfterMillis} 是
     *         "最早再过多久可能成功"的估计值，调用方应当把它放进响应头而不是丢掉
     */
    Result tryAcquire(String bucketKey, Policy policy, int permits);

    /** 桶的参数。容量决定突发上限，速率决定长期平均吞吐。 */
    record Policy(int capacity, double refillPerSecond) {

        public Policy {
            if (capacity <= 0) {
                throw new IllegalArgumentException("capacity 必须为正，收到 " + capacity);
            }
            if (!(refillPerSecond > 0)) {
                // 写成 !(x > 0) 而不是 x <= 0：这样 NaN 也会被拦住。
                // 速率配成 NaN 的话，每次补充都会把 tokens 污染成 NaN，
                // 之后所有比较都返回 false —— 表现为"限流器永远拒绝"，极难排查。
                throw new IllegalArgumentException("refillPerSecond 必须为正，收到 " + refillPerSecond);
            }
        }

        /**
         * 桶从空补到满所需的毫秒数。
         *
         * <p>这是 key 的 TTL 上界：一个桶在被彻底遗忘（补满）之后，它的状态
         * 与"不存在"完全等价，继续留在 Redis 里只是浪费内存。
         * 也正因为补满即等价，TTL 到期不续期<b>不会</b>造成限流精度问题。
         */
        public long refillAllMillis() {
            return (long) Math.ceil(capacity / refillPerSecond * 1000d);
        }
    }

    /**
     * 限流判定结果。
     *
     * @param allowed          是否放行
     * @param remaining        放行后桶内剩余令牌（向下取整）；拒绝时是当前可用的令牌数
     * @param retryAfterMillis 建议重试等待毫秒数；放行时为 {@code 0}
     */
    record Result(boolean allowed, int remaining, long retryAfterMillis) {

        public static Result allow(int remaining) {
            return new Result(true, Math.max(0, remaining), 0L);
        }

        public static Result deny(int remaining, long retryAfterMillis) {
            return new Result(false, Math.max(0, remaining), Math.max(1L, retryAfterMillis));
        }
    }
}
