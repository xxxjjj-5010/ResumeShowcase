package com.agenthub.app.memory;

import com.agenthub.core.memory.ConversationMemory;
import com.agenthub.core.memory.Summarizer;
import com.agenthub.core.memory.Turn;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 会话记忆的读写入口：按会话加载、修改、写回。
 *
 * <h2>为什么存储里的键必须带租户维度</h2>
 * 会话 ID 可能是客户端传上来的（{@code ChatRequest.sessionId}），也可能是服务端生成的 UUID。
 * 无论哪种，<b>两个租户撞上同一个会话 ID 都是可能的</b> —— 客户端传的话是故意的
 * 或写错的，服务端生成的话是极小概率的哈希碰撞。键里只放会话 ID 的话，
 * 这两种情况都会让 A 租户的用户读到 B 租户的对话历史。
 *
 * <p>这一类缺陷的特点是：<b>在测试环境永远不会出现</b>。
 * 测试里每个会话都是新的，谁也不撞谁；上线后出现一次，且看起来像"AI 说胡话"。
 * 所以这里的键形如 {@code <tenantId>/<sessionId>}，与语义缓存的 scope 是同一条纪律。
 *
 * <h2>并发：进程内用分段锁，跨实例不做锁</h2>
 * "加载 → 追加 → 写回"是读-改-写，同一会话的两个并发请求会丢一轮。
 * 进程内用一个固定大小的锁数组（分段锁）串行化同一会话的读写：
 * 锁的数量固定，所以不会像"每个会话一把锁"那样随会话数无限增长。
 *
 * <p><b>跨实例不加锁</b>，这是刻意的取舍：要彻底解决得引入分布式锁，
 * 而它会给每次对话都加一次额外的 Redis 往返。丢一轮历史的后果是"记性略差"，
 * 用一次网络往返去换它不划算。真要做到强一致，正确方向是把状态改成
 * Append-only（Redis List + RPUSH 本身原子），而不是加锁 —— 那是另一件事，
 * 这里把它写下来，免得后来者以为"没加锁 = 忘了加"。
 *
 * <h2>所有方法都不抛异常</h2>
 * 记忆是对话的<b>副产品</b>，不是对话的前提。它坏了，用户应当只是"它不记得了"，
 * 而不是"它不能用了"。所以每个公开方法的失败路径都是记日志 + 返回空。
 */
@Component
public class SessionMemoryManager {

    private static final Logger log = LoggerFactory.getLogger(SessionMemoryManager.class);

    /** 分段锁的数量。与并发会话数无关，只影响碰撞时的争用概率。 */
    private static final int LOCK_STRIPES = 64;

    private final MemoryStore store;
    private final MemoryProperties properties;
    private final Summarizer summarizer;
    private final Object[] locks = new Object[LOCK_STRIPES];

    public SessionMemoryManager(MemoryStore store, MemoryProperties properties, Summarizer summarizer) {
        if (store == null || properties == null || summarizer == null) {
            throw new IllegalArgumentException("store/properties/summarizer 均不可为 null");
        }
        this.store = store;
        this.properties = properties;
        this.summarizer = summarizer;
        for (int i = 0; i < LOCK_STRIPES; i++) {
            locks[i] = new Object();
        }
    }

    public boolean enabled() {
        return properties.enabled();
    }

    /**
     * 取出本次提问该带上的历史上下文。
     *
     * @return 可直接拼进 prompt 的文本；没有历史、功能关闭或读取失败时返回空串
     */
    public String contextFor(String tenantId, String sessionId, String question) {
        if (!properties.enabled()) {
            return "";
        }
        String key = keyOf(tenantId, sessionId);
        if (key == null) {
            return "";
        }
        try {
            synchronized (lockFor(key)) {
                ConversationMemory memory = load(key);
                // snapshot 是只读的：它不会触发淘汰与摘要，所以"取上下文"这个动作
                // 不会产生任何模型调用。这一点很重要 —— 否则每次提问都要多付一次摘要的钱。
                return memory.snapshot(question).render();
            }
        } catch (RuntimeException e) {
            log.warn("读取会话记忆失败，本次退化为无历史 session={}: {}", key, e.toString());
            return "";
        }
    }

    /**
     * 记一轮问答。
     *
     * <p>用户轮总是记下（问题确实被问过了）；助手轮只在有答案时记 ——
     * 失败的那次不该在历史里留下一条空白记录，那会让下一轮的摘要器
     * 和召回器处理一堆无内容的消息。
     *
     * <p>助手轮的 {@code atMillis} 比用户轮大 1 毫秒：召回器会按时间排序并
     * 用"新旧"做裁决，同一毫秒的两条消息在排序上不确定，会让召回结果在两次
     * 相同的提问之间发生抖动。
     */
    public void record(String tenantId, String sessionId, String question, String answer) {
        if (!properties.enabled()) {
            return;
        }
        String key = keyOf(tenantId, sessionId);
        if (key == null || question == null || question.isBlank()) {
            return;
        }
        try {
            synchronized (lockFor(key)) {
                ConversationMemory memory = load(key);
                long now = System.currentTimeMillis();
                memory.append(Turn.Role.USER, question, now);
                if (answer != null && !answer.isBlank()) {
                    memory.append(Turn.Role.ASSISTANT, answer, now + 1L);
                }
                store.save(key, memory.exportState());
            }
        } catch (RuntimeException e) {
            log.warn("写入会话记忆失败，本轮历史不会被记住 session={}: {}", key, e.toString());
        }
    }

    /**
     * 主动遗忘某个会话（用户点"清空上下文"，或会话关闭）。
     *
     * <p>同样受总开关约束：关闭时<b>没有任何东西被写进存储</b>，所以删除是纯粹的多余动作 ——
     * 而多点一次存储对"关闭"这个语义是自相矛盾的（何况 Redis 版要为此付一次往返）。
     */
    public void forget(String tenantId, String sessionId) {
        if (!properties.enabled()) {
            return;
        }
        String key = keyOf(tenantId, sessionId);
        if (key == null) {
            return;
        }
        try {
            store.delete(key);
        } catch (RuntimeException e) {
            log.warn("删除会话记忆失败 session={}: {}", key, e.toString());
        }
    }

    // ------------------------------------------------------------------

    private ConversationMemory load(String key) {
        ConversationMemory memory = ConversationMemory.withOptions(summarizer, properties.options());
        store.load(key).ifPresent(memory::importState);
        return memory;
    }

    /**
     * 会话键。缺租户时退化成 {@code anonymous} 而不是拒绝 ——
     * 少一个可选字段不该导致功能不可用，但也不能让无租户的会话与
     * 任何具名租户的会话撞在一起，所以给它一个固定且不会被用户起出来的名字。
     */
    private static String keyOf(String tenantId, String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return null;
        }
        String tenant = (tenantId == null || tenantId.isBlank()) ? "anonymous" : tenantId;
        return tenant + "/" + sessionId;
    }

    private Object lockFor(String key) {
        return locks[Math.floorMod(key.hashCode(), LOCK_STRIPES)];
    }
}
