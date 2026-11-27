package com.agenthub.app.cache;

import com.agenthub.core.react.AgentRun;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * 语义缓存的用例层封装：把"这个问题该不该查缓存、这次的答案该不该进缓存"集中在一处。
 *
 * <h2>准入规则为什么必须集中</h2>
 * "什么答案值得缓存"这条规则，如果由每个调用点自己判断（"我只在成功的时候存"），
 * 那么随着调用点增多，规则会分裂成几份略有差异的版本 ——
 * 而最危险的那一份差异恰好是"不小心把失败降级话术也缓存了"：
 * 一次模型超时导致的降级回答，会被当成标准答案发给之后所有问同一句话的人，
 * 且<b>在 TTL 到期前不会自愈</b>。这种错误是自我强化的，必须有唯一一处规则把它拦住。
 *
 * <h2>什么答案不缓存</h2>
 * <ul>
 *   <li><b>没有产出答案的</b>：{@code answer} 为空，或终止原因不是 {@code FINAL_ANSWER}
 *       （模型报错、达到轮数上限、死循环熔断）。这些是"这次没答好"，
 *       把"没答好"固化下来等于把偶发故障变成持续故障。</li>
 *   <li><b>超长答案</b>：超过 {@link #MAX_CACHEABLE_ANSWER_CHARS} 的多半是工具原始输出或异常堆栈，
 *       缓存它不但省不下什么（这种请求本来就不多），还会把候选集塞满、挤掉真正高频的短问答。</li>
 * </ul>
 *
 * <p><b>拒答答案是缓存得住的</b>，而且值得缓存：「知识库里没有这条制度」同样会被反复问到。
 * 语料更新时靠 {@code corpusVersion} 换 scope 来失效，不靠"不缓存拒答"来兜底。
 *
 * <h2>scope：本工程用租户，将来可能要用租户 + 用户</h2>
 * 当前编排层的上下文（检索、记忆）只依赖 {@code tenantId}，同租户内不同用户对同一问题的
 * 正确答案相同，所以 scope 取租户能让缓存真正共享起来。
 *
 * <p>⚠️ 这条结论的前提是"答案不依赖提问者身份"。一旦编排层开始使用用户级数据
 * （比如"我的报销单到哪一步了"），scope 必须立刻加上 {@code userId} ——
 * 漏掉它的表现是把 A 用户的私有数据发给 B 用户，属于安全事故而不是质量问题。
 * 这个前提由 {@code ChatAnswerCacheTest} 里的一条用例守着（同租户不同用户共享缓存），
 * 谁改坏了会立刻红，而不是等到线上才发现。
 */
@Component
public class ChatAnswerCache {

    private static final Logger log = LoggerFactory.getLogger(ChatAnswerCache.class);

    /** 可缓存答案的长度上限。经验值：一段制度条文答复在 1000 字以内。 */
    static final int MAX_CACHEABLE_ANSWER_CHARS = 4_000;

    private final SemanticCache cache;
    private final CacheProperties properties;

    public ChatAnswerCache(SemanticCache cache, CacheProperties properties) {
        this.cache = cache;
        this.properties = properties;
    }

    /**
     * 查缓存。任何异常都会被吞掉并降级为"未命中"。
     *
     * <p>为什么连 {@code IllegalArgumentException} 这类编程错误也吞：这个方法在
     * <b>每次对话的最前面</b>执行，它抛出去就等于整站不可用。缓存的问题不该有这个杀伤力。
     * 但日志要留 —— 否则"缓存从来不命中"在线上只会表现为"缓存功能没做"。
     */
    public Optional<SemanticCache.Hit> lookup(String tenantId, String question) {
        if (!properties.enabled() || tenantId == null || tenantId.isBlank()
                || question == null || question.isBlank()) {
            return Optional.empty();
        }
        try {
            return cache.lookup(scopeOf(tenantId), QuestionSignature.of(question));
        } catch (RuntimeException e) {
            log.warn("语义缓存查询失败，本次退化为不走缓存: {}", e.toString());
            return Optional.empty();
        }
    }

    /**
     * 尝试写入缓存。准入规则见类注释。
     *
     * @return 是否真的写入了。返回 false 不是错误，是"这次的答案按规则不该缓存"
     */
    public boolean store(String tenantId, String question, AgentRun run) {
        if (!properties.enabled() || tenantId == null || tenantId.isBlank()
                || question == null || question.isBlank() || run == null) {
            return false;
        }
        if (!admissible(run)) {
            return false;
        }
        try {
            cache.store(scopeOf(tenantId), QuestionSignature.of(question), run.answer());
            return true;
        } catch (RuntimeException e) {
            log.warn("语义缓存写入失败，不影响本次对话: {}", e.toString());
            return false;
        }
    }

    /**
     * 准入判定。抽成包级可见的独立方法，是为了让它能被单测直接覆盖 ——
     * 这条规则的正确性不依赖任何存储实现，值得单独测。
     */
    boolean admissible(AgentRun run) {
        if (run == null || !run.succeeded()) {
            return false;
        }
        if (run.reason() != AgentRun.TerminationReason.FINAL_ANSWER) {
            return false;
        }
        return run.answer().length() <= MAX_CACHEABLE_ANSWER_CHARS;
    }

    /**
     * 隔离维度。
     *
     * <p>把 {@code corpusVersion} 编进来，让"语料更新"表现为一次结构性的缓存失效：
     * 键变了，旧条目不可达，之后靠 TTL 回收。不这么做的话，更新语料之后
     * 缓存会继续按 TTL 发旧答案，而用户看到的是一份已经作废的条文。
     */
    public String scopeOf(String tenantId) {
        return tenantId + "@" + properties.corpusVersion();
    }

    public SemanticCache.Stats stats() {
        return cache.stats();
    }

    public void clear() {
        cache.clear();
    }

    /** 当前生效的参数。报告里要写出来，否则命中率脱离了阈值没有意义。 */
    public CacheProperties properties() {
        return properties;
    }
}
