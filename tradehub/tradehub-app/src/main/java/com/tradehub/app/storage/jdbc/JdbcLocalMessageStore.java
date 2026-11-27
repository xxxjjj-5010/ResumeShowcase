package com.tradehub.app.storage.jdbc;

import com.tradehub.domain.mq.LocalMessage;
import com.tradehub.domain.mq.LocalMessageState;
import com.tradehub.domain.mq.LocalMessageStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * 本地消息表的 JDBC 实现（#25-5c）—— <b>这个类的存在就是"本地消息表"这个名字的兑现</b>。
 *
 * <h2>为什么"落 PG"不是"把 Map 换成表"这么简单</h2>
 * 内存实现能证明的是"状态机推进规则是对的"，它<b>证不了</b>这个机制的核心主张：
 * <pre>
 *   "订单存在 ⇒ 那条关单消息也存在"
 * </pre>
 * 因为内存里根本没有事务，四个 Map 的写入本来就一起成功；
 * 而且进程一重启，表就空了 —— "重启后消息还在、中继还能把它补投出去"
 * 这件最该被验证的事，在内存装配下<b>无法被表达</b>。
 * 只有落到 PG：{@code INSERT} 与订单的 {@code INSERT} 共享一个事务，
 * 重启后记录还在，中继扫到它、把它投出去。缺口才是真的被消灭了，而不是被绕过了。
 *
 * <h2>三处实现细节，每一处都对应一个"内存实现上看不见的分支"</h2>
 *
 * <h3>1. 幂等入队用 {@code ON CONFLICT DO NOTHING} + 回查，而<b>不能</b>用 {@code INSERT} 加 catch</h3>
 * 在 PG 里，事务内的一条语句报错会让<b>整个事务进入 aborted 状态</b> ——
 * 之后的任何语句都只会回 {@code current transaction is aborted}。
 * 所以"捕获唯一键冲突然后去查一下是哪一条冲突"这种写法在下单事务里是<b>错的</b>：
 * 那条 {@code SELECT} 必然失败。{@code DO NOTHING} 让冲突根本不产生 SQL 错误，
 * 于是后续那条"回查到底是哪种冲突"的 SELECT 能正常跑。
 * 这个分支在内存实现上根本不存在（Map 的 putIfAbsent 不产生"事务中毒"），
 * 是换到真库才会撞上的一类坑。
 *
 * <h3>2. {@code advance} 把"终态冻结"写进 {@code WHERE}</h3>
 * 内存实现是"先判 current.state().terminal() 再写"，而这里是
 * {@code WHERE message_id = ? AND state = ? AND state NOT IN ('CONFIRMED','FAILED')}。
 * 两者的<b>可观测行为</b>相同（都返回 false），但原子性不同：
 * 内存版依赖 {@code synchronized} 把"读-判-写"变成临界区，
 * SQL 版靠数据库的一条语句本身。真库上不能用"先 SELECT 再 UPDATE" ——
 * 中继是"读到一批 → 投递（耗时）→ 写回"，读与写之间的窗口在分布式下是真实存在的。
 *
 * <h3>3. "哪些状态还能投"从枚举里算出来，不在 SQL 里写死</h3>
 * {@code selectDue} 的 WHERE 里那段状态清单是 {@link #PENDING_SQL}，
 * 由 {@link LocalMessageState#pending()} 现算。写死 {@code state IN ('INIT','SENT')}
 * 的后果是：将来给枚举加一个待投递状态时，新状态的记录会<b>永远不被投递</b>，
 * 而且没有任何报错（它只是永远不会被选中）。算出来的版本加不出这个 bug。
 *
 * <h2>#25-9：第 1 条那个"事务中毒"的理由只在 PG 上成立，但它仍然是选 {@code DO NOTHING} 的理由</h2>
 * MySQL 没有 PG 那种"一条语句报错就毒死整个事务"的语义（InnoDB 回滚的是语句而不是事务）。
 * 但本类仍然<b>不该</b>改成"INSERT 加 catch"：那会让两种库的行为分岔 ——
 * PG 上必须用 DO NOTHING 才活得下去，MySQL 上 catch 也能跑 —— 而"同一份契约在两种库上
 * 走不同分支"正是本轮要收口的东西。所以这里保留原写法，只把语句文本交给
 * {@link SqlDialect}（MySQL 侧是 {@code INSERT IGNORE}，它在"忽略冲突"这一点上与
 * {@code DO NOTHING} 等价，代价见 {@link SqlDialect#insertIgnoringAnyConflict}）。
 *
 * <p>另有一条真实的方言差异落在本类的 {@code enqueue} 上：那条"查-插-回查"链
 * 要求第三条 SELECT 能看见第一条之后别人提交的行，也就是 <b>READ COMMITTED</b>。
 * InnoDB 的默认是 REPEATABLE READ，会让第三条读到第一跳的旧快照，
 * 于是"并发的同业务键重复"会被误判成"消息 ID 冲突"并抛异常。这一条由
 * {@link SqlDialect#transactionIsolation()} 在连接池层消掉。
 */
public class JdbcLocalMessageStore implements LocalMessageStore {

    private static final Logger log = LoggerFactory.getLogger(JdbcLocalMessageStore.class);

    /** 还能被中继选中的状态清单（从枚举算出来，见类注释 3）。 */
    private static final String PENDING_SQL = Arrays.stream(LocalMessageState.values())
            .filter(LocalMessageState::pending)
            .map(state -> "'" + state.name() + "'")
            .collect(Collectors.joining(", "));

    /** 终态清单（同样从枚举算出来，只用于"不可改写"的判定）。 */
    private static final String TERMINAL_SQL = Arrays.stream(LocalMessageState.values())
            .filter(LocalMessageState::terminal)
            .map(state -> "'" + state.name() + "'")
            .collect(Collectors.joining(", "));

    private static final String COLUMNS = "message_id, topic, biz_key, body, delay_level, state,"
            + " attempts, max_attempts, next_attempt_at, last_error, created_at, updated_at";

    private final JdbcUnitOfWork unitOfWork;
    private final String table;
    private final Clock clock;

    /** 入队语句（冲突则什么都不做）。构造期按方言生成一次，见 {@link SqlDialect}。 */
    private final String enqueueSql;

    public JdbcLocalMessageStore(JdbcUnitOfWork unitOfWork, String schema, Clock clock) {
        if (unitOfWork == null) {
            throw new IllegalArgumentException("unitOfWork must not be null");
        }
        this.unitOfWork = unitOfWork;
        this.table = schema + "." + TradeSchemaInitializer.TABLE_MESSAGE;
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.enqueueSql = unitOfWork.dialect().insertIgnoringAnyConflict(table, COLUMNS,
                "?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?");
    }

    @Override
    public LocalMessage enqueue(LocalMessage message) {
        // 先查一次：绝大多数入队是"第一次"，但重试/网关重放会走到"已存在"这条分支，
        // 而它必须返回既有记录（见端口注释）。这次查询也顺手把最常见的幂等路径
        // 从"写失败再回查"变成"读到就直接返回"，少一条会触发约束的语句。
        Optional<LocalMessage> existing = findByBizKey(message.topic(), message.bizKey());
        if (existing.isPresent()) {
            return existing.get();
        }

        int inserted = unitOfWork.withConnection(connection -> {
            try (PreparedStatement ps = connection.prepareStatement(enqueueSql)) {
                bind(ps, message);
                return ps.executeUpdate();
            }
        });
        if (inserted > 0) {
            return message;
        }

        // 没有插入任何行 ⇒ 撞了约束，但没产生 SQL 错误（DO NOTHING，见类注释 1）。
        // 现在可以安全地回查：到底是"业务键重复"（幂等，返回既有）还是"消息 ID 重复"（编程错误）。
        Optional<LocalMessage> byBusinessKey = findByBizKey(message.topic(), message.bizKey());
        if (byBusinessKey.isPresent()) {
            log.debug("本地消息入队命中幂等（同 topic+bizKey 已存在）messageId={} topic={} bizKey={}",
                    message.messageId(), message.topic(), message.bizKey());
            return byBusinessKey.get();
        }
        Optional<LocalMessage> byId = find(message.messageId());
        throw new IllegalStateException("消息 ID 已存在，拒绝重复写入（等价于真库的 PK 冲突）："
                + message.messageId() + (byId.map(existing1 -> "；既有记录的业务键="
                + LocalMessageStore.businessKey(existing1.topic(), existing1.bizKey())).orElse("")));
    }

    @Override
    public Optional<LocalMessage> find(String messageId) {
        return queryOne("SELECT " + COLUMNS + " FROM " + table + " WHERE message_id = ?", messageId);
    }

    @Override
    public Optional<LocalMessage> findByBizKey(String topic, String bizKey) {
        String sql = "SELECT " + COLUMNS + " FROM " + table + " WHERE topic = ? AND biz_key = ?";
        return unitOfWork.withConnection(connection -> {
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                ps.setString(1, topic);
                ps.setString(2, bizKey);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? Optional.of(map(rs)) : Optional.<LocalMessage>empty();
                }
            }
        });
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
        // 三条判据与端口约定逐条对应：未到终点 / 已到期 / 还有预算（第三条是防御性的）。
        // ORDER BY 与 ix_local_message_due 的列顺序一致（state, next_attempt_at, message_id）。
        String sql = "SELECT " + COLUMNS + " FROM " + table
                + " WHERE state IN (" + PENDING_SQL + ")"
                + "   AND next_attempt_at <= ?"
                + "   AND attempts < max_attempts"
                + " ORDER BY next_attempt_at, message_id"
                + " LIMIT ?";
        return unitOfWork.withConnection(connection -> {
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                unitOfWork.times().bind(ps, 1, now);
                ps.setInt(2, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    List<LocalMessage> due = new ArrayList<>();
                    while (rs.next()) {
                        due.add(map(rs));
                    }
                    return List.copyOf(due);
                }
            }
        });
    }

    @Override
    public boolean advance(String messageId, LocalMessageState expected, LocalMessage next) {
        if (messageId == null || expected == null || next == null) {
            throw new IllegalArgumentException("messageId/expected/next must not be null");
        }
        if (!messageId.equals(next.messageId())) {
            throw new IllegalArgumentException("写入版本与目标记录不是同一条："
                    + messageId + " != " + next.messageId());
        }
        // 终态冻结写在 WHERE 里（见类注释 2）：expected 若是终态，这条语句永远匹配不到行 → false。
        String sql = "UPDATE " + table + " SET topic = ?, biz_key = ?, body = ?, delay_level = ?,"
                + " state = ?, attempts = ?, max_attempts = ?, next_attempt_at = ?, last_error = ?,"
                + " created_at = ?, updated_at = ?"
                + " WHERE message_id = ? AND state = ? AND state NOT IN (" + TERMINAL_SQL + ")";
        return unitOfWork.withConnection(connection -> {
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                ps.setString(1, next.topic());
                ps.setString(2, next.bizKey());
                ps.setString(3, next.body());
                ps.setInt(4, next.delayLevel());
                ps.setString(5, next.state().name());
                ps.setInt(6, next.attempts());
                ps.setInt(7, next.maxAttempts());
                unitOfWork.times().bind(ps, 8, next.nextAttemptAt());
                ps.setString(9, next.lastError());
                unitOfWork.times().bind(ps, 10, next.createdAt());
                unitOfWork.times().bind(ps, 11, next.updatedAt());
                ps.setString(12, messageId);
                ps.setString(13, expected.name());
                return ps.executeUpdate() > 0;
            }
        });
    }

    @Override
    public boolean confirm(String topic, String bizKey) {
        // 与内存实现同一口径：只在 SENT 上成立；已是 CONFIRMED 时幂等返回 true。
        String sql = "UPDATE " + table + " SET state = ?, next_attempt_at = ?, updated_at = ?"
                + " WHERE topic = ? AND biz_key = ? AND state = ?";
        // 用注入的时钟而不是 Instant.now()：与内存实现同一口径，且这条时间戳是"确认时刻",
        // 它要能在测试里被固定（否则"确认把 nextAttemptAt 推到几点了"无法精确断言）。
        Instant now = clock.instant();
        LocalMessageState confirmed = LocalMessageState.CONFIRMED;
        LocalMessageState sent = LocalMessageState.SENT;
        boolean updated = unitOfWork.withConnection(connection -> {
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                ps.setString(1, confirmed.name());
                unitOfWork.times().bind(ps, 2, now);
                unitOfWork.times().bind(ps, 3, now);
                ps.setString(4, topic);
                ps.setString(5, bizKey);
                ps.setString(6, sent.name());
                return ps.executeUpdate() > 0;
            }
        });
        if (updated) {
            return true;
        }
        // 0 行：可能是"记录不存在"、"处于 INIT"、"处于 FAILED"，也可能是"已经是 CONFIRMED"
        // （重复确认）。前三种返回 false，最后一种返回 true —— 必须读一次才能分辨。
        return findByBizKey(topic, bizKey)
                .map(current -> current.state() == confirmed)
                .orElse(false);
    }

    @Override
    public Map<LocalMessageState, Long> countByState() {
        return counts("SELECT state, count(*) FROM " + table + " GROUP BY state");
    }

    @Override
    public Map<LocalMessageState, Long> countByState(String topic) {
        if (topic == null || topic.isBlank()) {
            throw new IllegalArgumentException("topic must not be blank："
                    + "写成空串会静默统计出全 0，而「全 0」与「这个主题一条都没发过」看起来一样");
        }
        return counts("SELECT state, count(*) FROM " + table + " WHERE topic = ? GROUP BY state", topic);
    }

    /** 表里某条记录的快照，供测试与排障使用（真库上按 ID 查即可，不需要列举全表）。 */
    public Optional<LocalMessage> snapshot(String messageId) {
        return find(messageId);
    }

    /** 全表条数（供排障判断"表里到底有没有东西"）。 */
    public long count() {
        return unitOfWork.withConnection(connection -> {
            try (PreparedStatement ps = connection.prepareStatement("SELECT count(*) FROM " + table);
                 ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        });
    }

    private Optional<LocalMessage> queryOne(String sql, String parameter) {
        return unitOfWork.withConnection(connection -> {
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                ps.setString(1, parameter);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? Optional.of(map(rs)) : Optional.<LocalMessage>empty();
                }
            }
        });
    }

    /** 统计并补齐全部状态（缺失记 0）—— 与内存实现同一口径，避免调用方到处判空。 */
    private Map<LocalMessageState, Long> counts(String sql, String... parameters) {
        return unitOfWork.withConnection(connection -> {
            Map<LocalMessageState, Long> counts = new EnumMap<>(LocalMessageState.class);
            for (LocalMessageState state : LocalMessageState.values()) {
                counts.put(state, 0L);
            }
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                for (int i = 0; i < parameters.length; i++) {
                    ps.setString(i + 1, parameters[i]);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        counts.put(LocalMessageState.valueOf(rs.getString(1)), rs.getLong(2));
                    }
                }
            }
            return Map.copyOf(counts);
        });
    }

    /** 非静态：它要用 {@link SqlTimes}，而那是按方言绑定的（见该类注释）。 */
    private void bind(PreparedStatement ps, LocalMessage message) throws SQLException {
        ps.setString(1, message.messageId());
        ps.setString(2, message.topic());
        ps.setString(3, message.bizKey());
        ps.setString(4, message.body());
        ps.setInt(5, message.delayLevel());
        ps.setString(6, message.state().name());
        ps.setInt(7, message.attempts());
        ps.setInt(8, message.maxAttempts());
        unitOfWork.times().bind(ps, 9, message.nextAttemptAt());
        ps.setString(10, message.lastError());
        unitOfWork.times().bind(ps, 11, message.createdAt());
        unitOfWork.times().bind(ps, 12, message.updatedAt());
    }

    /** 非静态，理由同上。 */
    private LocalMessage map(ResultSet rs) throws SQLException {
        return new LocalMessage(rs.getString("message_id"),
                rs.getString("topic"),
                rs.getString("biz_key"),
                rs.getString("body"),
                rs.getInt("delay_level"),
                LocalMessageState.valueOf(rs.getString("state")),
                rs.getInt("attempts"),
                rs.getInt("max_attempts"),
                unitOfWork.times().read(rs, "next_attempt_at"),
                rs.getString("last_error"),
                unitOfWork.times().read(rs, "created_at"),
                unitOfWork.times().read(rs, "updated_at"));
    }
}
