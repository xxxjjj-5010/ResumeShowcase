package com.tradehub.app.storage.jdbc;

import com.tradehub.domain.mq.LocalTransactionLog;
import com.tradehub.domain.mq.LocalTransactionState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;

/**
 * 本地事务日志的 JDBC 实现（#25-5c）。
 *
 * <h2>它补上的是内存实现<b>唯一无法弥合</b>的那条语义差异</h2>
 * 内存实现的 {@code find} 在进程重启后必然落空（日志在堆里），
 * 而真 broker 的回查完全可能发生在重启之后 —— 那时 {@code lookup} 返回
 * {@code UNKNOWN}，半消息一直悬到 {@code transactionCheckMax} 用尽被丢弃，
 * 于是"订单存在但下游从未收到通知"。落库之后这条链路才闭合：
 * 重启后回查读到的仍是同一个裁决。
 *
 * <h2>重复裁决必须被拒绝，而 {@code DO NOTHING} + 回查恰好是它的正确实现</h2>
 * 端口约定"同一个 bizKey 的裁决一旦写下就不再改变"。用
 * {@code ON CONFLICT DO NOTHING} 挡住第二次写入，再去读那条既有记录比对：
 * <pre>
 *   既有 == 本次  → 幂等路径（重试、补偿重投、broker 重放），静默通过
 *   既有 != 本次  → "同一次事务被裁决了两次且结果不同"，抛异常
 * </pre>
 * 为什么不能用 {@code DO UPDATE}：那等于用"最后一次写的赢"把事故现场擦掉。
 * 一个订单先被裁决 ROLLBACK、后又被裁决 COMMIT，在真系统里是极严重的信号
 * （两个实例共用同一个 producerGroup、或订单号被复用），它必须炸出来。
 *
 * <p>注意这里<b>不能</b>用 {@code SELECT ... FOR UPDATE} 先查再插来"避免冲突"：
 * 那多一次往返，而且并发下仍需要处理冲突；{@code ON CONFLICT} 是原子的一条语句，
 * 冲突是数据库替我们裁决的。
 *
 * <p>#25-9：那句话的文本由 {@link SqlDialect} 生成（MySQL 侧是 {@code INSERT IGNORE}）。
 * 本类依赖的仍然只是它<b>声明出来的那一条契约</b>——"冲突时不写、返回值告诉我写没写"，
 * 而这条契约在两种方言上都被 {@code JdbcStorageContractTest} 逐条验过。
 */
public class JdbcLocalTransactionLog implements LocalTransactionLog {

    private static final Logger log = LoggerFactory.getLogger(JdbcLocalTransactionLog.class);

    private final JdbcUnitOfWork unitOfWork;
    private final String table;
    private final Clock clock;

    /** 只在不存在时插入（冲突则什么都不做）。构造期按方言生成一次。 */
    private final String insertIfAbsentSql;

    public JdbcLocalTransactionLog(JdbcUnitOfWork unitOfWork, String schema, Clock clock) {
        if (unitOfWork == null) {
            throw new IllegalArgumentException("unitOfWork must not be null");
        }
        this.unitOfWork = unitOfWork;
        this.table = schema + "." + TradeSchemaInitializer.TABLE_TX_LOG;
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.insertIfAbsentSql = unitOfWork.dialect().insertIgnoringAnyConflict(table,
                "biz_key, state, cause, reason, recorded_at", "?, ?, ?, ?, ?");
    }

    @Override
    public void record(String bizKey, LocalTransactionState state, RollbackCause cause, String reason) {
        // Entry 的紧凑构造器负责全部不变量校验（UNKNOWN 不能落库、COMMIT 不能带原因等）。
        // 这里先造一个 Entry 来"用一遍"那些校验，而不是把校验抄一遍 ——
        // 抄一遍就会漂移，而漂移的方向通常是"库里的数据变得比领域对象允许的更宽松"。
        Entry candidate = new Entry(bizKey, state, cause, reason, Instant.now(clock));

        boolean inserted = unitOfWork.withConnection(connection -> {
            try (PreparedStatement ps = connection.prepareStatement(insertIfAbsentSql)) {
                ps.setString(1, candidate.bizKey());
                ps.setString(2, candidate.state().name());
                ps.setString(3, candidate.cause().name());
                ps.setString(4, candidate.reason());
                unitOfWork.times().bind(ps, 5, candidate.recordedAt());
                return ps.executeUpdate() > 0;
            }
        });
        if (inserted) {
            return;
        }

        // 冲突：已有裁决。读出来比对（见类注释）。
        LocalTransactionState existing = find(bizKey)
                .map(Entry::state)
                .orElse(null);
        if (existing == state) {
            log.debug("本地事务裁决重复写入，幂等通过 bizKey={} state={}", bizKey, state);
            return;
        }
        log.error("同一订单号出现两次不同的本地事务裁决，拒绝覆盖：key={} 已记录={}，本次={}",
                bizKey, existing, state);
        throw new IllegalStateException("同一订单号出现两次不同的本地事务裁决，拒绝覆盖："
                + bizKey + " 已记录=" + existing + "，本次=" + state);
    }

    @Override
    public Optional<Entry> find(String bizKey) {
        // 与内存实现同一口径：不对"查不到"打日志（调用方自己决定要不要提示，见端口注释）。
        String sql = "SELECT biz_key, state, cause, reason, recorded_at FROM " + table
                + " WHERE biz_key = ?";
        return unitOfWork.withConnection(connection -> {
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                ps.setString(1, bizKey);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return Optional.<Entry>empty();
                    }
                    return Optional.of(new Entry(rs.getString("biz_key"),
                            LocalTransactionState.valueOf(rs.getString("state")),
                            RollbackCause.valueOf(rs.getString("cause")),
                            rs.getString("reason"),
                            unitOfWork.times().read(rs, "recorded_at")));
                }
            }
        });
    }

    /** 全量裁决条数（供排障端点判断"重启后日志还在不在"）。 */
    public long count() {
        return unitOfWork.withConnection(connection -> {
            try (PreparedStatement ps = connection.prepareStatement("SELECT count(*) FROM " + table);
                 ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        });
    }
}
