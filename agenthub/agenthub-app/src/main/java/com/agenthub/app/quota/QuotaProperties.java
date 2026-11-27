package com.agenthub.app.quota;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 限流与配额的可调参数。
 *
 * <h2>为什么默认值是"看着不专业"的整数</h2>
 * 容量 20 / 每秒 5 个：这不是拍脑袋，是按"一个实习演示环境"的真实规模定的。
 * 默认值的作用是<b>让第一次跑起来的人不被拦住</b>，而不是充当生产建议。
 * 把这些数字写进配置项而不是常量，是因为它们必然要按租户分档
 * （免费 5 QPS、付费 50 QPS），而分档逻辑会以这里为起点。
 *
 * <h2>record + 构造器绑定</h2>
 * 用 record 而不是带 setter 的类：这些值在应用启动后<b>不应该再变</b>。
 * 用可变对象会让"运行期偷偷改了限流参数"成为可能，而限流参数改了之后，
 * 已经存在的桶里那些令牌数该怎么算？没有好答案 —— 所以干脆不让改。
 *
 * <p>紧凑构造器里兜 null，是为了让"yml 里只写了 token 没写 rate-limit"这种情况
 * 也能启动。缺省即取默认值，比启动失败友好，也比静默变成 0 安全
 * （容量 0 会让所有请求都被拒绝）。
 */
@ConfigurationProperties(prefix = "agenthub.quota")
public record QuotaProperties(RateLimit rateLimit, Token token) {

    public QuotaProperties {
        if (rateLimit == null) {
            rateLimit = RateLimit.defaults();
        }
        if (token == null) {
            token = Token.defaults();
        }
    }

    public static QuotaProperties defaults() {
        return new QuotaProperties(null, null);
    }

    /** 令牌桶参数。 */
    public record RateLimit(int capacity, double refillPerSecond) {

        static RateLimit defaults() {
            return new RateLimit(20, 5.0d);
        }

        public RateLimiter.Policy toPolicy() {
            return new RateLimiter.Policy(capacity, refillPerSecond);
        }
    }

    /**
     * Token 配额参数。
     *
     * <p>窗口用 {@link java.time.Duration} 而不是自然月，理由见 {@link TokenQuota} 的类注释。
     * yml 里写 {@code window: 30d} 或 {@code window: P30D} 都可以，Spring 的
     * {@code Duration} 转换器两种都认。
     */
    public record Token(long limit, java.time.Duration window) {

        static Token defaults() {
            return new Token(200_000L, java.time.Duration.ofDays(30));
        }

        public TokenQuota.Policy toPolicy() {
            return new TokenQuota.Policy(limit, window);
        }
    }
}
