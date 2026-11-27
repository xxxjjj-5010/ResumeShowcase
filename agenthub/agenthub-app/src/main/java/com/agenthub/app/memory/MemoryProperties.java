package com.agenthub.app.memory;

import com.agenthub.core.memory.ConversationMemory;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * 会话记忆的参数。
 *
 * <h2>预算这块直接复用核心层的 {@link ConversationMemory.Options}</h2>
 * 不另建一个"配置用的预算记录"。理由是这个记录里的约束<strong>本身</strong>就是业务规则
 * （"窗口预留 + 摘要预留不得超过总预算，否则必然有一级被饿死"），
 * 而那条规则已经写在核心层的紧凑构造器里。复制一份到配置层，等于让同一条约束
 * 有两个执法者 —— 而它们总有一天会对同一份配置给出不同结论，
 * 表现是"yml 里这么写能启动，那么写不行"，且没人知道为什么。
 *
 * <p>代价是配置类依赖了核心层的类型。这个方向的依赖是安全的：
 * 应用层本来就依赖核心层（{@code ChatService} 也是如此）。
 *
 * <h2>{@code ttl} 是"会话不活跃多久即遗忘"</h2>
 * 它不是"消息有效期"。语义上更接近"会话空闲超时"：每次写入会刷新过期时间，
 * 所以一直在聊的会话不会被中途清掉。给 7 天是因为企业问答的会话节奏以天为单位，
 * 而无限期保留会话原文有合规成本（对话里可能出现工号、金额、客户名）。
 */
@ConfigurationProperties(prefix = "agenthub.memory")
public record MemoryProperties(boolean enabled,
                              Duration ttl,
                              int summaryMaxChars,
                              ConversationMemory.Options options) {

    public MemoryProperties {
        if (ttl == null || ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("ttl 必须为正，收到 " + ttl
                    + (ttl == null
                    ? "（null 一般不是写错了 yml，而是这段上下文根本没有配置源 —— "
                            + "@ConfigurationProperties 不像 @Value 那样自带默认值）"
                    : ""));
        }
        if (summaryMaxChars <= 0) {
            throw new IllegalArgumentException("summary-max-chars 必须为正，收到 " + summaryMaxChars);
        }
        if (options == null) {
            options = ConversationMemory.Options.defaults();
        }
    }

    public static MemoryProperties defaults() {
        return new MemoryProperties(true, Duration.ofDays(7), 360, ConversationMemory.Options.defaults());
    }
}
