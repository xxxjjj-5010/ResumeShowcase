package com.agenthub.app.quota;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 配额<b>窗口算术</b>的用例。时钟同样由本类控制。
 *
 * <p>起始时刻刻意取成 {@code 10 * 3600_000} —— 一小时窗口的<b>边界上</b>。
 * 从边界起步，才能一眼看出"窗口起点算错一格"这类问题；
 * 如果随手取个 {@code System.currentTimeMillis()}，窗口边界落在一小时中间，
 * 那么偏移 1ms 和偏移 1 小时的断言看起来可能都是"差不多对"。
 */
class InMemoryTokenQuotaTest {

    private static final long HOUR = 3_600_000L;

    private final AtomicLong now = new AtomicLong(10 * HOUR);
    private final InMemoryTokenQuota quota = new InMemoryTokenQuota(now::get);

    private final TokenQuota.Policy policy = new TokenQuota.Policy(100L, Duration.ofHours(1));

    @Test
    @DisplayName("初始窗口已用为 0、剩余满额，重置时间小于等于窗口长度")
    void startsEmpty() {
        TokenQuota.Decision decision = quota.check("t1:u1", policy);

        assertTrue(decision.allowed());
        assertEquals(0L, decision.used());
        assertEquals(100L, decision.limit());
        assertEquals(100L, decision.remaining());
        assertTrue(decision.resetAfterSeconds() <= HOUR / 1000,
                "重置时间不该超过窗口长度: " + decision.resetAfterSeconds());
        assertEquals(HOUR / 1000, decision.resetAfterSeconds(),
                "正好站在窗口边界上，距重置应当是一整个窗口");
    }

    @Test
    @DisplayName("累计用量，剩余量跟着变")
    void accumulatesUsage() {
        assertEquals(30L, quota.record("t1:u1", 30L, policy));

        TokenQuota.Decision decision = quota.check("t1:u1", policy);
        assertEquals(30L, decision.used());
        assertEquals(70L, decision.remaining());
        assertTrue(decision.allowed());
    }

    @Test
    @DisplayName("用满上限后拒绝，剩余量为 0")
    void rejectsWhenExhausted() {
        quota.record("t1:u1", 100L, policy);

        TokenQuota.Decision decision = quota.check("t1:u1", policy);
        assertFalse(decision.allowed(), "额度用尽必须拒绝");
        assertEquals(0L, decision.remaining());
        assertEquals(100L, decision.used());
    }

    @Test
    @DisplayName("超出上限也只会记成实际值，不会裁剪 —— 记账要反映真实用量")
    void recordDoesNotClampUsage() {
        quota.record("t1:u1", 150L, policy);

        TokenQuota.Decision decision = quota.check("t1:u1", policy);
        assertEquals(150L, decision.used(),
                "记成 100 会让'超了多少'永远看不见，而超支幅度正是要观测的东西");
        assertEquals(0L, decision.remaining(), "剩余量按 0 封底，不能为负");
        assertFalse(decision.allowed());
    }

    @Test
    @DisplayName("跨窗口自动重开一份计数，不需要任何定时任务")
    void rollsOverToNextWindow() {
        quota.record("t1:u1", 100L, policy);
        assertFalse(quota.check("t1:u1", policy).allowed());

        now.addAndGet(HOUR);   // 跨到下一个窗口

        TokenQuota.Decision decision = quota.check("t1:u1", policy);
        assertTrue(decision.allowed(), "新窗口应当重新满额");
        assertEquals(0L, decision.used(), "旧窗口的用量不该被带过来");
    }

    @Test
    @DisplayName("窗口内的用量不受窗口内时刻变化影响")
    void usageIsStableWithinWindow() {
        quota.record("t1:u1", 40L, policy);

        now.addAndGet(HOUR / 2);   // 窗口中间

        assertEquals(40L, quota.check("t1:u1", policy).used(),
                "窗口内算的不是'最近一小时'，而是'本窗口累计'");
        assertEquals(HOUR / 2 / 1000, quota.check("t1:u1", policy).resetAfterSeconds());
    }

    @Test
    @DisplayName("不同租户/用户各自独立计数")
    void isolatesScopes() {
        quota.record("t1:u1", 100L, policy);

        assertFalse(quota.check("t1:u1", policy).allowed());
        assertTrue(quota.check("t1:u2", policy).allowed());
        assertTrue(quota.check("t2:u1", policy).allowed());
    }

    @Test
    @DisplayName("负用量属于调用错误")
    void rejectsNegativeUsage() {
        assertThrows(IllegalArgumentException.class, () -> quota.record("t1:u1", -1L, policy));
    }

    @Test
    @DisplayName("Policy 拒绝非正的上限与窗口")
    void policyRejectsBadValues() {
        assertThrows(IllegalArgumentException.class,
                () -> new TokenQuota.Policy(0L, Duration.ofHours(1)));
        assertThrows(IllegalArgumentException.class,
                () -> new TokenQuota.Policy(100L, Duration.ZERO));
        assertThrows(IllegalArgumentException.class,
                () -> new TokenQuota.Policy(100L, null));
    }
}
