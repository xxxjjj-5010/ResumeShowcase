package com.agenthub.app.quota;

import com.agenthub.common.exception.AgentErrorCode;
import com.agenthub.common.exception.AgentException;
import com.agenthub.core.react.AgentRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 准入闸门的用例。
 *
 * <p>这里验的不是"桶补得对不对"（那是 {@link InMemoryRateLimiterTest} 的事），
 * 而是<b>闸门这一层的判断与顺序</b>：谁的错、抛哪个码、先查什么、记账记在哪。
 * 这些是接口层行为，用错码会让前端把"稍后重试"渲染成"服务异常"。
 */
class ChatQuotaGateTest {

    private static final long HOUR = 3_600_000L;

    private final AtomicLong now = new AtomicLong(10 * HOUR);
    private final InMemoryRateLimiter rateLimiter = new InMemoryRateLimiter(now::get);
    private final InMemoryTokenQuota tokenQuota = new InMemoryTokenQuota(now::get);

    private static AgentRequest request(String tenant, String user, String question) {
        return new AgentRequest("s-1", tenant, user, question);
    }

    private static ChatQuotaGate gateOf(InMemoryRateLimiter rateLimiter,
                                        InMemoryTokenQuota tokenQuota,
                                        int capacity, double refillPerSecond,
                                        long tokenLimit) {
        return new ChatQuotaGate(rateLimiter, tokenQuota,
                new QuotaProperties(
                        new QuotaProperties.RateLimit(capacity, refillPerSecond),
                        new QuotaProperties.Token(tokenLimit, Duration.ofHours(1))));
    }

    @Test
    @DisplayName("额度充足时放行")
    void passesWhenWithinLimits() {
        ChatQuotaGate gate = gateOf(rateLimiter, tokenQuota, 5, 5.0d, 100L);
        gate.enforce(request("t1", "u1", "报销标准是多少"));
    }

    @Test
    @DisplayName("突发超限抛 A0502（限流），而不是 A0501（配额）")
    void throwsRateLimitedOnBurst() {
        ChatQuotaGate gate = gateOf(rateLimiter, tokenQuota, 1, 1.0d, 100L);
        AgentRequest req = request("t1", "u1", "报销标准是多少");
        gate.enforce(req);

        AgentException e = assertThrows(AgentException.class, () -> gate.enforce(req));
        assertEquals(AgentErrorCode.RATE_LIMITED.getCode(), e.getCode());
        assertTrue(e.isCallerFault(), "限流是调用方责任，接口层必须映射成 429 而不是 5xx");
        assertTrue(e.getMessage().contains("秒后重试"), "要给用户可执行的等待时间: " + e.getMessage());
    }

    @Test
    @DisplayName("配额用尽抛 A0501，且带上已用/上限/重置时间")
    void throwsQuotaExceededWhenExhausted() {
        ChatQuotaGate gate = gateOf(rateLimiter, tokenQuota, 100, 100.0d, 50L);
        AgentRequest req = request("t1", "u1", "报销标准是多少");

        tokenQuota.record("t1:u1", 50L, new TokenQuota.Policy(50L, Duration.ofHours(1)));

        AgentException e = assertThrows(AgentException.class, () -> gate.enforce(req));
        assertEquals(AgentErrorCode.QUOTA_EXCEEDED.getCode(), e.getCode());
        assertTrue(e.getMessage().contains("50/50"), "文案要带上用量: " + e.getMessage());
        assertTrue(e.getMessage().contains("重置"), "文案要说明什么时候恢复: " + e.getMessage());
    }

    @Test
    @DisplayName("两个检查都不过时，先报限流 —— 顺序是有意的")
    void rateLimitIsCheckedBeforeQuota() {
        ChatQuotaGate gate = gateOf(rateLimiter, tokenQuota, 1, 1.0d, 1L);
        AgentRequest req = request("t1", "u1", "报销标准是多少");

        tokenQuota.record("t1:u1", 1L, new TokenQuota.Policy(1L, Duration.ofHours(1)));
        // 先耗尽限流额度
        assertThrows(AgentException.class, () -> gate.enforce(req));

        AgentException e = assertThrows(AgentException.class, () -> gate.enforce(req));
        assertEquals(AgentErrorCode.RATE_LIMITED.getCode(), e.getCode(),
                "两个都不过时优先报限流：不能让每秒打 100 次的脚本以同样频率去读配额计数");
    }

    @Test
    @DisplayName("记账按估算的用量累加")
    void recordUsageAccumulatesEstimates() {
        ChatQuotaGate gate = gateOf(rateLimiter, tokenQuota, 5, 5.0d, 100_000L);
        TokenQuota.Policy policy = new TokenQuota.Policy(100_000L, Duration.ofHours(1));

        gate.recordUsage(request("t1", "u1", "公司报销标准是多少"), "一线城市 600 元每晚，按城市分级。");
        long afterFirst = tokenQuota.check("t1:u1", policy).used();
        assertTrue(afterFirst > 0, "估算器应当给出正数");

        gate.recordUsage(request("t1", "u1", "那二线呢"), "二线 400 元。");
        long afterSecond = tokenQuota.check("t1:u1", policy).used();

        assertTrue(afterSecond > afterFirst, "第二次调用应当是在累加而不是覆盖");
    }

    @Test
    @DisplayName("答案缺失（对话失败）时仍按问题本身记账 —— 模型的调用确实发生了")
    void recordsQuestionTokensEvenWithoutAnswer() {
        ChatQuotaGate gate = gateOf(rateLimiter, tokenQuota, 5, 5.0d, 100_000L);
        TokenQuota.Policy policy = new TokenQuota.Policy(100_000L, Duration.ofHours(1));

        gate.recordUsage(request("t1", "u1", "公司报销标准是多少"), null);

        assertTrue(tokenQuota.check("t1:u1", policy).used() > 0,
                "问题已经送进模型了，成本就产生了 —— 失败的对话不该被当成零成本");
    }

    @Test
    @DisplayName("空问题在构造 AgentRequest 时就被拒绝 —— 这是 recordUsage 不必判空的前提")
    void blankQuestionIsRejectedBeforeReachingTheGate() {
        // 这条用例锁的是一个<b>契约</b>而不是本类自己的行为：
        // recordUsage 之所以可以不判 "估算值为 0" 的情况，正是因为这里成立。
        // 哪天 AgentRequest 放宽了校验，这条会红 —— 那时才需要回去补判空。
        assertThrows(IllegalArgumentException.class, () -> request("t1", "u1", ""));
        assertThrows(IllegalArgumentException.class, () -> request("t1", "u1", "   "));
        assertThrows(IllegalArgumentException.class, () -> request("t1", "u1", null));
    }

    @Test
    @DisplayName("缺 userId 的请求归到 anonymous 桶，而不是直接拒绝")
    void missingUserFallsBackToAnonymousBucket() {
        ChatQuotaGate gate = gateOf(rateLimiter, tokenQuota, 1, 1.0d, 100L);

        AgentRequest first = request("t1", null, "问题一");
        AgentRequest second = request("t1", "  ", "问题二");

        gate.enforce(first);
        AgentException e = assertThrows(AgentException.class, () -> gate.enforce(second),
                "两个匿名请求应当共用一个桶 —— 否则匿名流量可以无限绕过限流");
        assertEquals(AgentErrorCode.RATE_LIMITED.getCode(), e.getCode());
    }

    @Test
    @DisplayName("限流维度是 tenant:user，同租户不同用户互不连坐")
    void scopeIsPerUserNotPerTenant() {
        ChatQuotaGate gate = gateOf(rateLimiter, tokenQuota, 1, 1.0d, 100L);

        gate.enforce(request("t1", "u1", "问题"));
        // u1 已经用掉唯一的令牌，u2 仍然应当可以进
        gate.enforce(request("t1", "u2", "问题"));
    }
}
