package com.agenthub.app.quota;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 令牌桶<b>算法</b>的用例。
 *
 * <p>全部跑在 {@link InMemoryRateLimiter} 上，且时钟由本类自己控制 ——
 * 所以这些用例是<b>完全确定</b>的：不依赖 Redis、不依赖真实时间、不依赖机器快慢。
 * 真 Redis 侧只需要验一件这些用例覆盖不到的事：并发下不超发（那需要真容器）。
 */
class InMemoryRateLimiterTest {

    private final AtomicLong now = new AtomicLong(1_000_000L);
    private final InMemoryRateLimiter limiter = new InMemoryRateLimiter(now::get);

    /** 容量 3、每秒补 1 个。容量是"能扛住多大的突发"，速率是"长期允许多快"。 */
    private final RateLimiter.Policy policy = new RateLimiter.Policy(3, 1.0d);

    @Test
    @DisplayName("新桶是满的：一次性能取走全部容量，第 capacity+1 次被拒")
    void newBucketStartsFullThenRejects() {
        for (int i = 0; i < 3; i++) {
            assertTrue(limiter.tryAcquire("t1:u1", policy, 1).allowed(), "第 " + (i + 1) + " 次应当放行");
        }

        RateLimiter.Result denied = limiter.tryAcquire("t1:u1", policy, 1);
        assertFalse(denied.allowed(), "桶空了之后必须拒绝");
        assertEquals(0, denied.remaining());
    }

    @Test
    @DisplayName("拒绝时给出可用的 retryAfterMillis，而不是 0")
    void rejectionCarriesRetryAfter() {
        for (int i = 0; i < 3; i++) {
            limiter.tryAcquire("t1:u1", policy, 1);
        }

        RateLimiter.Result denied = limiter.tryAcquire("t1:u1", policy, 1);
        assertFalse(denied.allowed());
        // 差 1 个令牌、速率 1/s → 约 1000ms。给 0 会让客户端立刻重试，形成打转。
        assertEquals(1000L, denied.retryAfterMillis(), "差 1 个令牌、每秒补 1 个，应当是 1 秒");
    }

    @Test
    @DisplayName("时间流逝后按速率补令牌")
    void refillsOverTime() {
        for (int i = 0; i < 3; i++) {
            limiter.tryAcquire("t1:u1", policy, 1);
        }
        assertFalse(limiter.tryAcquire("t1:u1", policy, 1).allowed());

        now.addAndGet(1_000L);
        assertTrue(limiter.tryAcquire("t1:u1", policy, 1).allowed(), "过了 1 秒应当补回 1 个");
        assertFalse(limiter.tryAcquire("t1:u1", policy, 1).allowed(), "只补了 1 个，不该再多放一个");
    }

    @Test
    @DisplayName("补令牌不会超过桶容量：闲置再久也只能攒 capacity 个")
    void neverExceedsCapacity() {
        for (int i = 0; i < 3; i++) {
            limiter.tryAcquire("t1:u1", policy, 1);
        }

        now.addAndGet(10_000L);   // 理论上能补 10 个，但上限是 3

        for (int i = 0; i < 3; i++) {
            assertTrue(limiter.tryAcquire("t1:u1", policy, 1).allowed(), "第 " + (i + 1) + " 次应当放行");
        }
        assertFalse(limiter.tryAcquire("t1:u1", policy, 1).allowed(),
                "闲置 10 秒最多也只能攒回 capacity 个 —— 这正是令牌桶能同时表达突发上限与平均速率的原因");
    }

    @Test
    @DisplayName("不同 key 互不影响")
    void isolatesBuckets() {
        for (int i = 0; i < 3; i++) {
            limiter.tryAcquire("t1:u1", policy, 1);
        }
        assertFalse(limiter.tryAcquire("t1:u1", policy, 1).allowed());

        assertTrue(limiter.tryAcquire("t1:u2", policy, 1).allowed(),
                "同租户另一个用户不该被连坐");
        assertTrue(limiter.tryAcquire("t2:u1", policy, 1).allowed(),
                "另一个租户不该被连坐");
    }

    @Test
    @DisplayName("时钟回拨不抽干桶、也不把令牌数算成负数")
    void clockRollbackIsSurvivable() {
        for (int i = 0; i < 3; i++) {
            limiter.tryAcquire("t1:u1", policy, 1);
        }

        now.addAndGet(-5_000L);   // 模拟 NTP 校时把时钟往回拨

        RateLimiter.Result result = limiter.tryAcquire("t1:u1", policy, 1);
        assertFalse(result.allowed());
        assertEquals(0, result.remaining(), "回拨期间不应补也不应扣成负数");

        // 时间追回来之后必须能正常补令牌 —— 说明回拨只是"暂停"，不是"永久损坏"
        now.addAndGet(5_000L + 1_000L);
        assertTrue(limiter.tryAcquire("t1:u1", policy, 1).allowed());
    }

    @Test
    @DisplayName("单次请求量超过桶容量属于配置错误，直接抛而不是返回限流")
    void permitsAboveCapacityIsAProgrammingError() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> limiter.tryAcquire("t1:u1", policy, 4));

        // 按"限流"返回的话，调用方会一直重试；日志里也只会看到 retryAfter 很大的限流记录，
        // 而不是一个明确指出"桶太小"的报错。这类错误必须尽早、以最刺眼的方式暴露。
        assertTrue(e.getMessage().contains("超过桶容量"), "报错要说清是容量问题: " + e.getMessage());
    }

    @Test
    @DisplayName("Policy 拒绝 NaN 速率 —— 否则限流器会永远拒绝且查不出原因")
    void policyRejectsNanRefillRate() {
        assertThrows(IllegalArgumentException.class, () -> new RateLimiter.Policy(10, Double.NaN));
        assertThrows(IllegalArgumentException.class, () -> new RateLimiter.Policy(0, 1.0d));
    }

    @Test
    @DisplayName("refillAllMillis 是桶补满所需时间，用作 key 的 TTL 上界")
    void refillAllMillisBoundsTtl() {
        assertEquals(3_000L, new RateLimiter.Policy(3, 1.0d).refillAllMillis());
    }
}
