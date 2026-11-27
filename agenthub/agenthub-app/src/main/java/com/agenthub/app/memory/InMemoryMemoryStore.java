package com.agenthub.app.memory;

import com.agenthub.core.memory.ConversationMemory;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * 进程内的会话记忆存储。
 *
 * <h2>它能解决三个问题中的两个</h2>
 * <ul>
 *   <li>✅ <b>内存无上界</b>：带 TTL 的 Map，会话不再被永久持有。</li>
 *   <li>✅ <b>接口与真实现一致</b>：离线可测，切 Redis 只改一行装配。</li>
 *   <li>❌ <b>重启即失忆 / 多实例不共享</b>：这正是"进程内"的定义所限，解决不了。</li>
 * </ul>
 * 所以它<b>不是</b>一个可以上生产的实现，而是"没有中间件时也能跑通全链路"的那条底线。
 * 与限流、缓存两个组件不同，这个缺失的后果更隐蔽：限流不准会表现为"放行多了"，
 * 缓存在多实例下只是命中率下降，而记忆各存各的会表现为
 * <b>"助手聊着聊着突然忘了上一句"</b> —— 用户会认为是模型能力问题。
 * 因此它在启动日志里也要打 WARN，说明它的部署语义。
 */
public class InMemoryMemoryStore implements MemoryStore {

    private record Entry(ConversationMemory.State state, long expiresAtMillis) {
    }

    private final ConcurrentHashMap<String, Entry> entries = new ConcurrentHashMap<>();
    private final Duration ttl;
    private final LongSupplier clock;

    public InMemoryMemoryStore(Duration ttl) {
        this(ttl, System::currentTimeMillis);
    }

    public InMemoryMemoryStore(Duration ttl, LongSupplier clock) {
        if (ttl == null || ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("ttl 必须为正，收到 " + ttl);
        }
        if (clock == null) {
            throw new IllegalArgumentException("clock must not be null");
        }
        this.ttl = ttl;
        this.clock = clock;
    }

    @Override
    public Optional<ConversationMemory.State> load(String sessionKey) {
        if (sessionKey == null || sessionKey.isBlank()) {
            return Optional.empty();
        }
        Entry entry = entries.get(sessionKey);
        if (entry == null) {
            return Optional.empty();
        }
        if (clock.getAsLong() > entry.expiresAtMillis()) {
            entries.remove(sessionKey);
            return Optional.empty();
        }
        return Optional.of(entry.state());
    }

    @Override
    public void save(String sessionKey, ConversationMemory.State state) {
        if (sessionKey == null || sessionKey.isBlank() || state == null) {
            throw new IllegalArgumentException("sessionKey/state 均不可为空");
        }
        entries.put(sessionKey, new Entry(state, clock.getAsLong() + ttl.toMillis()));
    }

    @Override
    public void delete(String sessionKey) {
        if (sessionKey != null) {
            entries.remove(sessionKey);
        }
    }

    /** 当前持有的会话数。管理与测试用。 */
    public int size() {
        return entries.size();
    }
}
