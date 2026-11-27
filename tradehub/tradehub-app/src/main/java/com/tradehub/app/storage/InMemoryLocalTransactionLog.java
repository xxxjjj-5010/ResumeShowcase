package com.tradehub.app.storage;

import com.tradehub.domain.mq.LocalTransactionLog;
import com.tradehub.domain.mq.LocalTransactionState;
import com.tradehub.domain.mq.LocalTransactionLog.RollbackCause;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 本地事务日志的内存实现（默认装配）。
 *
 * <h2>它有意保留了内存实现最危险的那条性质，并且把它变成可观测的</h2>
 * 进程重启后日志就没了 —— 这是内存实现与真 PG 之间<b>唯一无法弥合</b>的语义差异。
 * 在真 broker 上，回查可能发生在进程重启之后，此时这份日志为空，
 * {@link #find} 返回空、{@link #lookup} 返回 {@code UNKNOWN}，
 * 半消息会一直悬到 {@code transactionCheckMax} 用尽后被丢弃。
 *
 * <p>这个差异<b>不能靠把内存实现写得更聪明来消除</b>（比如把日志写文件）——
 * 那只会造出一个"看起来持久化、实际不可靠"的中间态，让"本地环境全绿"这件事变得不可信。
 * 正确的做法是：让差异显式、可测，并且由 #25-5 的 JDBC 实现去消除它。
 * 所以「回查落空」这条 WARN 由 {@code OrderTransactionExecutor.check} 来打 ——
 * 只有它知道这次读是回查，而不是执行前的幂等检查（后者查不到是正常的）。
 *
 * <h2>重复裁决会被拒绝，而不是覆盖</h2>
 * 同一订单号出现两次<b>不同</b>的裁决，说明"本地事务被裁决了两次且结果不同"。
 * 这在真系统里是极其严重的信号（可能是两个实例同时持有同一个 producerGroup，
 * 或者订单号被复用了）。把它升级成异常，是为了让事故在测试/联调阶段就炸出来，
 * 而不是被一次 {@code put} 悄悄抹掉。
 */
public class InMemoryLocalTransactionLog implements LocalTransactionLog {

    private static final Logger log = LoggerFactory.getLogger(InMemoryLocalTransactionLog.class);

    private final Map<String, Entry> byKey = new ConcurrentHashMap<>();
    private final Clock clock;

    public InMemoryLocalTransactionLog() {
        this(Clock.systemUTC());
    }

    public InMemoryLocalTransactionLog(Clock clock) {
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    @Override
    public void record(String bizKey, LocalTransactionState state, RollbackCause cause, String reason) {
        Entry candidate = new Entry(bizKey, state, cause, reason, Instant.now(clock));
        Entry previous = byKey.putIfAbsent(bizKey, candidate);
        if (previous == null) {
            return;
        }
        if (previous.state() == state) {
            // 同一裁决重复写入：幂等路径（重试、补偿重投），静默通过
            return;
        }
        log.error("同一订单号出现两次不同的本地事务裁决，拒绝覆盖：key={} 已记录={}，本次={}",
                bizKey, previous.state(), state);
        throw new IllegalStateException("同一订单号出现两次不同的本地事务裁决，拒绝覆盖："
                + bizKey + " 已记录=" + previous.state() + "，本次=" + state);
    }

    @Override
    public Optional<Entry> find(String bizKey) {
        // 这里刻意<b>不</b>对"查不到"打日志：调用方读日志的场景有三种
        // （执行前的幂等检查、回查、观测接口），其中"查不到"在幂等检查上是完全正常的。
        // 想提示"回查落空"的调用方（OrderTransactionExecutor.check）自己去打，
        // 它才知道这次读是回查还是别的用途 —— 在实现里打会让每次下单都刷一条 WARN。
        return Optional.ofNullable(byKey.get(bizKey));
    }

    /** 全量快照（按记录时间排序），供观测接口与测试断言使用。 */
    public List<Entry> snapshot() {
        return byKey.values().stream()
                .sorted(Comparator.comparing(Entry::recordedAt).thenComparing(Entry::bizKey))
                .toList();
    }

    public int size() {
        return byKey.size();
    }
}
