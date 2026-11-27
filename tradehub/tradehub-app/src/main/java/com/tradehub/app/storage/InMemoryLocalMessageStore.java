package com.tradehub.app.storage;

import com.tradehub.domain.mq.LocalMessage;
import com.tradehub.domain.mq.LocalMessageState;
import com.tradehub.domain.mq.LocalMessageStore;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 本地消息表的内存实现（<b>默认装配</b>，零中间件）。
 *
 * <h2>它复刻的是 JDBC 实现上会真实发生的四件事</h2>
 * <ol>
 *   <li><b>主键与业务唯一键都是真的</b>：{@code messageId} 重复 → 抛
 *       {@link IllegalStateException}；{@code (topic, bizKey)} 重复 → 幂等返回既有记录。
 *       这两种"重复"在真库上是两种不同的约束（PK 与唯一索引），
 *       在内存里若合并成"后者覆盖前者"，本地的"先查再插"竞态就永远测不出来。</li>
 *   <li><b>CAS 是原子的</b>：{@link #advance} 用 {@code synchronized} 把"读状态 + 判期望 + 写回"
 *       做成一个临界区，语义等价于 {@code UPDATE ... WHERE state = ?} 的 affectedRows。
 *       这不是为了性能，而是为了让"两个中继抢同一条消息"这个并发场景<b>在本地可验证</b>。</li>
 *   <li><b>读出来的对象不可变</b>：{@link LocalMessage} 是 record，调用方改不动它，
 *       所以不存在"内存实现共享引用、JDBC 实现各读一份"的行为差异。</li>
 *   <li><b>终态冻结</b>：当前状态已到终点时任何 {@link #advance} 都返回 {@code false}，
 *       且表里的记录一个字节都不变。</li>
 * </ol>
 *
 * <h2>刻意不实现的</h2>
 * 崩溃后数据仍在、跨表原子性、行锁。这些正是要留给真 PG 去暴露的差异 ——
 * 也是 {@code #25-5c} 那一步要取证的东西。在内存实现上，这个类
 * <b>不能</b>证明"进程重启后消息还在"，它只能证明状态机的推进规则是对的。
 */
public class InMemoryLocalMessageStore implements LocalMessageStore {

    private final Map<String, LocalMessage> byId = new ConcurrentHashMap<>();
    private final Map<String, String> idByBusinessKey = new ConcurrentHashMap<>();
    private final Clock clock;

    public InMemoryLocalMessageStore(Clock clock) {
        if (clock == null) {
            throw new IllegalArgumentException("clock must not be null");
        }
        this.clock = clock;
    }

    /**
     * 入表。
     *
     * <p>整个方法在 {@code synchronized} 里：{@code ConcurrentHashMap} 的单个操作是原子的，
     * 但"查业务键 → 判断是否已存在 → 插入两条索引"是一个<b>复合</b>动作。
     * 若只靠 {@code putIfAbsent}，两次并发入队可能各自插入 {@code byId} 成功、
     * 而 {@code idByBusinessKey} 只有一条，于是表里出现两条同业务键的孪生记录 ——
     * 而业务键唯一正是消费端幂等的全部依据。
     */
    @Override
    public synchronized LocalMessage enqueue(LocalMessage message) {
        String businessKey = LocalMessageStore.businessKey(message.topic(), message.bizKey());
        String existingId = idByBusinessKey.get(businessKey);
        if (existingId != null) {
            LocalMessage existing = byId.get(existingId);
            if (existing != null) {
                // 幂等：原样返回既有记录。绝不覆盖 —— 覆盖会把一条已 SENT 的记录打回 INIT，
                // 等于人为制造一次重复投递。
                return existing;
            }
            // 索引指向一个不存在的记录：说明只有删记录没有删索引这类不变量被破坏。
            idByBusinessKey.remove(businessKey);
        }
        LocalMessage previous = byId.putIfAbsent(message.messageId(), message);
        if (previous != null) {
            throw new IllegalStateException("消息 ID 已存在，拒绝重复写入（等价于真库的 PK 冲突）："
                    + message.messageId() + "；既有记录的业务键="
                    + LocalMessageStore.businessKey(previous.topic(), previous.bizKey()));
        }
        idByBusinessKey.put(businessKey, message.messageId());
        return message;
    }

    @Override
    public Optional<LocalMessage> find(String messageId) {
        return Optional.ofNullable(byId.get(messageId));
    }

    @Override
    public Optional<LocalMessage> findByBizKey(String topic, String bizKey) {
        String id = idByBusinessKey.get(LocalMessageStore.businessKey(topic, bizKey));
        return id == null ? Optional.empty() : Optional.ofNullable(byId.get(id));
    }

    @Override
    public List<LocalMessage> selectDue(Instant now, int limit) {
        if (now == null) {
            throw new IllegalArgumentException("now must not be null");
        }
        if (limit < 1) {
            throw new IllegalArgumentException("limit 必须 >= 1，实际 " + limit
                    + "：写 0 会让中继一轮空转，而空转与真的没有到期消息在日志上完全一样，无法分辨");
        }
        List<LocalMessage> due = new ArrayList<>();
        for (LocalMessage message : byId.values()) {
            if (!message.state().pending()) {
                continue;
            }
            if (message.nextAttemptAt().isAfter(now)) {
                continue;
            }
            if (message.attempts() >= message.maxAttempts()) {
                // 防御性判据：状态还活着但预算已空。捞出来投就是把"无预算记录"
                // 变成"继续投递"，本该是"静静躺着等人发现"。宁可漏投也不越权。
                continue;
            }
            due.add(message);
        }
        // 按到期时刻升序：先到期的先投，避免"永远差一点"的记录被后面的饥饿掉。
        // 同刻用 messageId 兜底，保证顺序是确定的（否则同一批的投递顺序随机，
        // 出问题时日志无法复盘）。
        due.sort(Comparator.comparing(LocalMessage::nextAttemptAt).thenComparing(LocalMessage::messageId));
        return due.size() <= limit ? List.copyOf(due) : List.copyOf(due.subList(0, limit));
    }

    @Override
    public synchronized boolean advance(String messageId, LocalMessageState expected, LocalMessage next) {
        if (messageId == null || expected == null || next == null) {
            throw new IllegalArgumentException("messageId/expected/next must not be null");
        }
        if (!messageId.equals(next.messageId())) {
            throw new IllegalArgumentException("写入版本与目标记录不是同一条："
                    + messageId + " != " + next.messageId());
        }
        LocalMessage current = byId.get(messageId);
        if (current == null) {
            return false;
        }
        if (current.state() != expected) {
            return false;
        }
        if (current.state().terminal()) {
            // 终态冻结。注意顺序：先判终态再写。
            return false;
        }
        byId.put(messageId, next);
        return true;
    }

    @Override
    public synchronized boolean confirm(String topic, String bizKey) {
        String id = idByBusinessKey.get(LocalMessageStore.businessKey(topic, bizKey));
        if (id == null) {
            return false;
        }
        LocalMessage current = byId.get(id);
        if (current == null) {
            return false;
        }
        if (current.state() == LocalMessageState.CONFIRMED) {
            return true; // 重复确认是常态（确认也走网络），幂等返回成功
        }
        if (current.state() != LocalMessageState.SENT) {
            return false;
        }
        byId.put(id, current.confirmed(clock.instant()));
        return true;
    }

    @Override
    public Map<LocalMessageState, Long> countByState() {
        return count(byId.values());
    }

    /**
     * 按主题计数。
     *
     * <p>这里是<b>全表遍历 + 过滤</b>，看起来比 JDBC 实现上的一条
     * {@code GROUP BY state} 笨，但这个"笨"是刻意的：它让本方法对调用方承诺的东西
     * 与真库完全一致（"当前存量"），而不引入任何内存侧的增量维护状态。
     * 增量维护（维护一个按主题的计数器）在并发下要么丢事件、要么需要全局锁，
     * 而它换来的是"省下一次全表扫描" —— 在全量只用于排障端点的场景里，
     * 这个交易不划算：计数器错一位就会变成一条查不出来的假象。
     */
    @Override
    public Map<LocalMessageState, Long> countByState(String topic) {
        if (topic == null || topic.isBlank()) {
            throw new IllegalArgumentException("topic must not be blank："
                    + "写成空串会静默统计出全 0，而「全 0」与「这个主题一条都没发过」看起来一样");
        }
        return count(byId.values().stream().filter(m -> topic.equals(m.topic())).toList());
    }

    /** 统一补齐四个状态（缺失记 0），避免调用方到处判空。 */
    private static Map<LocalMessageState, Long> count(Iterable<LocalMessage> messages) {
        Map<LocalMessageState, Long> counts = new EnumMap<>(LocalMessageState.class);
        for (LocalMessageState state : LocalMessageState.values()) {
            counts.put(state, 0L);
        }
        for (LocalMessage message : messages) {
            counts.merge(message.state(), 1L, Long::sum);
        }
        return Map.copyOf(counts);
    }

    /** 全量快照（按创建时刻排序），仅供观测端点与测试断言。 */
    public List<LocalMessage> snapshot() {
        return byId.values().stream()
                .sorted(Comparator.comparing(LocalMessage::createdAt).thenComparing(LocalMessage::messageId))
                .toList();
    }

    public int size() {
        return byId.size();
    }
}
