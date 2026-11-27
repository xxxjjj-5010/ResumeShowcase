package com.agenthub.app.quota;

import java.time.Duration;

/**
 * Token 配额端口 —— 按租户/按用户限制"一个窗口内能用掉多少 Token"。
 *
 * <h2>它和限流是两件事，别混</h2>
 * <ul>
 *   <li>{@link RateLimiter} 管的是<b>速率</b>："别打太快"。拦住了过几秒就好，成本是几乎为零的。</li>
 *   <li>本接口管的是<b>总量</b>："这个窗口你的额度用完了"。拦住了就要等下个窗口，
 *       而每次放行背后是<b>真金白银的模型调用费</b>。</li>
 * </ul>
 * 只做限流不做配额，一个租户可以用"每秒 1 次、跑一整天"的方式把成本打爆；
 * 只做配额不做限流，一个租户可以在窗口末尾用光额度，把共享的模型配额一次性占满。
 *
 * <h2>为什么拆成 check 和 record 两步，而不是一个原子的 consume</h2>
 * 因为<b>真实用量只有在模型返回之后才知道</b>。若做成一个原子的 consume，
 * 就得在调用模型前猜一个用量（或按上限预扣），猜大会误拒、猜小会超支。
 * 拆开之后语义是清楚的：调用前 {@link #check} 拦明显超额的请求，
 * 调用后用 {@link #record} 记真实用量。
 *
 * <p>代价是并发下可能<b>略微超支</b>（两个请求同时 check 都通过）。
 * 这是刻意接受的：配额是成本护栏，不是账本 —— 为了把最后 1% 的精度做成强一致，
 * 要多引入一次分布式锁，而锁本身的故障会让正常请求失败，得不偿失。
 *
 * <h2>窗口为什么用固定长度而不是自然月</h2>
 * {@code Duration.ofDays(30)} 而不是"自然月"：自然月长度在 28~31 之间浮动、还依赖时区，
 * 会让"这个月还剩多少额度"在测试里<b>不可复现</b>（跑在 2 月的用例和跑在 3 月的用例结论不同）。
 * 固定长度窗口在纪元上对齐，任意时刻的结果都只由 (now, window) 决定。
 */
public interface TokenQuota {

    /**
     * 预检：当前窗口是否还有额度。不消费。
     *
     * @return 已用量与剩余量；{@code allowed=false} 表示剩余为 0，应当直接拒绝请求
     */
    Decision check(String scopeKey, Policy policy);

    /**
     * 记账：把本次实际用量累加进当前窗口。
     *
     * @return 累加后的已用量
     */
    long record(String scopeKey, long tokens, Policy policy);

    /** 当前窗口的参数。 */
    record Policy(long limit, Duration window) {

        public Policy {
            if (limit <= 0) {
                throw new IllegalArgumentException("limit 必须为正，收到 " + limit);
            }
            if (window == null || window.isZero() || window.isNegative()) {
                throw new IllegalArgumentException("window 必须是正的时长，收到 " + window);
            }
        }
    }

    /**
     * 配额判定结果。
     *
     * @param allowed           是否还有额度
     * @param used              当前窗口已用
     * @param limit             窗口总量
     * @param remaining         剩余量
     * @param resetAfterSeconds 距离窗口重置的秒数（用于响应头 / 文案）
     */
    record Decision(boolean allowed, long used, long limit, long remaining, long resetAfterSeconds) {

        static Decision of(long used, Policy policy, long resetAfterSeconds) {
            long remaining = Math.max(0L, policy.limit() - used);
            return new Decision(remaining > 0, used, policy.limit(), remaining, resetAfterSeconds);
        }
    }
}
