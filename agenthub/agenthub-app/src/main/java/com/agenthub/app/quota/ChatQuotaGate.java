package com.agenthub.app.quota;

import com.agenthub.common.exception.AgentErrorCode;
import com.agenthub.common.exception.AgentException;
import com.agenthub.core.memory.TokenEstimator;
import com.agenthub.core.react.AgentRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 请求准入闸门：在对话真正开始之前做限流与配额校验，结束后记真实用量。
 *
 * <h2>为什么单独抽一层，而不是塞进 {@code ChatService}</h2>
 * {@code ChatService.run} 的契约是<b>"不抛业务异常"</b>：所有失败都落到
 * {@code AgentRun.reason()} 上。这个契约是有意的（调用方不用写 try/catch），
 * 所以不能为了塞限流就把它打破 —— 一旦打破，所有既有的
 * "run 永远返回一个 AgentRun" 的调用点都得重新审一遍。
 *
 * <p>而限流/配额的语义恰恰是<b>「这个请求根本不该被执行」</b>，
 * 它不属于"执行了但结果不好"，所以它天然就该在 run 之外、以异常形式表达。
 * 于是有了这一层：它在编排之外，可以自由地抛 {@link AgentException}。
 *
 * <h2>为什么先限流后配额</h2>
 * 两个检查都会打 Redis，但顺序有讲究：限流是<b>语义上更"便宜"的失败</b> ——
 * 用户等几秒就能重试；配额用尽则要等下个周期。先做限流能让"打太快"这种
 * 最常见的滥用<b>不去读配额计数</b>，从而让"到底用完了没有"这个问题
 * 只对真正进得来的请求才回答。反过来的话，一个每秒打 100 次的脚本
 * 会以 100 QPS 的频率去读配额 key。
 */
@Component
public class ChatQuotaGate {

    private static final Logger log = LoggerFactory.getLogger(ChatQuotaGate.class);

    private final RateLimiter rateLimiter;
    private final TokenQuota tokenQuota;
    private final QuotaProperties properties;
    private final TokenEstimator estimator = TokenEstimator.defaults();

    public ChatQuotaGate(RateLimiter rateLimiter, TokenQuota tokenQuota, QuotaProperties properties) {
        this.rateLimiter = rateLimiter;
        this.tokenQuota = tokenQuota;
        this.properties = properties;
    }

    /**
     * 准入校验。不通过直接抛 {@link AgentException}。
     *
     * @throws AgentException {@code A0502} 请求过于频繁 / {@code A0501} 配额已用尽。
     *                        两者都是 {@code A} 段（调用方责任），因此接口层会映射成 429
     *                        而不是 5xx —— 这点很重要：限流被记成服务端故障的话，
     *                        监控会因为"自己主动拒绝的流量"报警，并把正常请求的重试也带偏。
     */
    public void enforce(AgentRequest request) {
        String scope = scopeOf(request);

        RateLimiter.Result rate = rateLimiter.tryAcquire(
                scope, properties.rateLimit().toPolicy(), 1);
        if (!rate.allowed()) {
            long seconds = Math.max(1L, (rate.retryAfterMillis() + 999L) / 1000L);
            throw AgentException.of(AgentErrorCode.RATE_LIMITED,
                    "请求过于频繁，请 " + seconds + " 秒后重试");
        }

        TokenQuota.Decision quota = tokenQuota.check(scope, properties.token().toPolicy());
        if (!quota.allowed()) {
            throw AgentException.of(AgentErrorCode.QUOTA_EXCEEDED,
                    "本周期 Token 配额已用尽（" + quota.used() + "/" + quota.limit()
                            + "），将在 " + quota.resetAfterSeconds() + " 秒后重置");
        }
    }

    /**
     * 记账：把本次对话消耗的 token 计入配额。
     *
     * <p>用量目前是<b>估算</b>（{@link TokenEstimator}：CJK 1 字≈1 token、拉丁 4 字符≈1 token）。
     * 这不是偷懒 —— 真实的 usage 要等模型客户端上报，而报告只在
     * 流式响应的<b>最后一个</b> chunk 才给全。在没有真模型的情况下，
     * 用同一个估算器算"问 + 答"的长度，至少保证了<b>量纲一致</b>：
     * 配额护栏要的是"哪个租户用得比别的多一个数量级"，
     * 而不是"精确到个位的账单"（后者应当以供应商账单为准，见 {@link TokenQuota} 的说明）。
     *
     * <p>刻意<b>没有</b>"估算为 0 就跳过"的分支：{@code AgentRequest} 的紧凑构造器
     * 已经拒绝了空问题，所以只要请求能构造出来，这里算出的值就恒 ≥ 1。
     * 写一个永远走不到的分支，只会让后来的人以为它在兜住某种情况而不敢删。
     *
     * <p>记账失败一律<b>吞掉并记 WARN</b>，不上抛：对话已经成功返回给用户了，
     * 这时候因为记账失败而报错，等于把一次成功的对话变成失败。
     * 但日志不能省 —— 否则"配额从来不涨"在线上只会表现为"配额功能没生效"。
     */
    public void recordUsage(AgentRequest request, String answer) {
        String scope = scopeOf(request);
        int tokens = estimator.estimate(request.question()) + estimator.estimate(answer);
        try {
            tokenQuota.record(scope, tokens, properties.token().toPolicy());
        } catch (RuntimeException e) {
            log.warn("Token 用量记账失败，本次不计入配额 scope={} tokens={}: {}", scope, tokens, e.toString());
        }
    }

    /**
     * 限流与配额的维度键。
     *
     * <p>用 {@code tenantId:userId} 而不是只用 tenantId：一个租户下往往有多个使用者，
     * 只按租户限的话，一个人就能把整个租户的额度吃光，同租户的同事被连坐 ——
     * 这是实际运维里最常见的一类投诉。
     *
     * <p>缺 userId 时退化成 {@code anonymous}：<b>不拒绝</b>请求，而是把所有匿名调用
     * 归到同一个桶。理由是"少传一个可选字段"不该导致 403，但也不能让匿名流量
     * 绕过限流 —— 共用一个桶正好让匿名流量的总量仍然有上界。
     */
    private static String scopeOf(AgentRequest request) {
        String user = request.userId();
        if (user == null || user.isBlank()) {
            user = "anonymous";
        }
        return request.tenantId() + ":" + user;
    }
}
