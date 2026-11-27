package com.agenthub.app.memory;

import com.agenthub.core.memory.ConversationMemory;

import java.util.Optional;

/**
 * 会话记忆的存储端口 —— 把"三级记忆的账"从进程内存里挪出去。
 *
 * <h2>它解决的是哪一类问题</h2>
 * {@code ConversationMemory} 原本活在一个 {@code Map<sessionId, ConversationMemory>} 里。
 * 那个设计在单实例、不退出的进程里能工作，但有三个必然会撞上的问题：
 * <ol>
 *   <li><b>重启即失忆</b>：滚动摘要是一轮一轮攒出来的，丢一次就要重新聊几十轮才回来。
 *       用户不会理解"服务发了个版，我的助手就不认识我了"。</li>
 *   <li><b>多实例不共享</b>：两个副本轮流服务同一个用户，等于两个都半失忆 ——
 *       表现为"它上一句还记得，这一句就忘了"，而没有任何错误日志。</li>
 *   <li><b>内存无上界</b>：按会话持有的对象没有回收时机，长跑之后就是一次 OOM。</li>
 * </ol>
 *
 * <h2>为什么端口读写的是整个 {@link ConversationMemory.State}，而不是单条轮次</h2>
 * 因为记忆的<b>真正状态不是轮次列表，而是"轮次 + 摘要 + 三个计数器"这个组合</b>。
 * 只存轮次、恢复时重放，会重新触发淘汰与摘要 —— 而摘要是要花钱的模型调用，
 * 且每次结果都会漂移（详见 {@code ConversationMemory#exportState} 的说明）。
 * 所以这里存的是账本快照，恢复是赋值。
 *
 * <h2>失败怎么办：由实现决定，不由调用方猜</h2>
 * {@link #load} 读不到（不存在 / 已过期 / 内容损坏）都返回 {@link Optional#empty()}，
 * 语义统一为"这是一个新会话"。存储不可用则抛运行时异常，由 {@code SessionMemoryManager}
 * 统一兜住 —— 因为"记忆丢了"和"存储挂了"对上层是同一个动作（当作新会话继续），
 * 但在日志里必须能区分，所以两者不能塌成同一个返回值。
 */
public interface MemoryStore {

    /**
     * 读取某个会话的状态。
     *
     * @param sessionKey 会话键（已含隔离维度，见 {@code SessionMemoryManager}）
     * @return 状态；不存在、已过期或不可解析时为空
     * @throws RuntimeException 存储不可用
     */
    Optional<ConversationMemory.State> load(String sessionKey);

    /**
     * 覆盖写入。
     *
     * <p>是覆盖而不是追加：状态本身就包含了全部三级内容，追加只会产生多份互相矛盾的账。
     */
    void save(String sessionKey, ConversationMemory.State state);

    /** 删除（用户主动"清空上下文"、或会话关闭）。幂等。 */
    void delete(String sessionKey);
}
