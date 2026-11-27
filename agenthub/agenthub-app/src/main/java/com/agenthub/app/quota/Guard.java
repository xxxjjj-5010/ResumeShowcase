package com.agenthub.app.quota;

/**
 * 限流参数的前置校验。
 *
 * <p>单独抽出来，是为了让<b>两个实现校验同一件事</b>。
 * 如果内存实现校验、Redis 实现忘了校验，就会出现"开发环境一测就报错、
 * 上线之后静默拒绝"这种最难查的差异 —— 而这类差异的根因从来不是"忘了写"，
 * 是"同一个约束被写了两遍"。
 */
final class Guard {

    private Guard() {
    }

    /**
     * 校验本次请求量。
     *
     * <p>{@code permits > capacity} 是<b>配置或调用方的编程错误</b>，不是"这次被限流"：
     * 桶再满也永远凑不出这么多令牌，如果按"拒绝"返回，调用方会一直重试，
     * 日志里只会看到一条条 retryAfter 很大的限流记录，而不是一个明确的报错。
     * 所以这里直接抛 {@link IllegalArgumentException}，让它尽早暴露。
     */
    static void checkPermits(int permits, RateLimiter.Policy policy) {
        if (permits <= 0) {
            throw new IllegalArgumentException("permits 必须为正，收到 " + permits);
        }
        if (permits > policy.capacity()) {
            throw new IllegalArgumentException(
                    "本次请求量 " + permits + " 超过桶容量 " + policy.capacity()
                            + " —— 桶再满也永远无法满足，这是配置错误而不是限流结果");
        }
    }
}
