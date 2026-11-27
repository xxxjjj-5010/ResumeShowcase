package com.tradehub.app.storage.jdbc;

import com.tradehub.domain.tx.UnitOfWork;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * 事务边界的<b>真实现</b>（#25-5c）：一个事务 = 一个连接 + 一次提交/回滚。
 *
 * <h2>它凭什么让"本地消息表"这个名字成立</h2>
 * 内存装配下 {@link UnitOfWork#atomic()} 是 {@code false}：四个内存 Map 的写入本来就不可分割，
 * "缺口"演示不出来，但同样也<b>证明不了</b>缺口被消灭了。真正的证据只能来自这里 ——
 * 库存、关单消息、订单落在同一个连接上的同一个事务里，
 * <pre>
 *   BEGIN
 *      UPDATE stock ...
 *      INSERT INTO local_message ...   (state = INIT)
 *      INSERT INTO trade_order ...
 *   COMMIT     ← 要么三样都在，要么三样都不在
 * </pre>
 * 进程在 COMMIT 前后任意一刻被杀，表里都不会出现"订单在、关单消息不在"的组合。
 * 这不是靠补偿做到的，是靠原子性本身做到的 —— 补偿只是内存装配的替代品。
 *
 * <h2>ThreadLocal 持有的不是"一个连接"，而是"这个线程当前在事务里"这个事实</h2>
 * 仓储要拿连接，只能问这里。于是"一个事务内所有仓储共享同一连接"不是靠调用方
 * 手动传参数维持的约定，而是<b>结构上无法违反</b>：仓储自己开不出第二条连接。
 * 这解决的是最容易写错的一类 bug —— 库存写在一个连接、订单写在另一个连接，
 * 两者各自提交成功，而"同一个事务"从头到尾只是文档里的一句话。
 *
 * <h2>嵌套调用复用外层事务（而不是开新事务，也不是报错）</h2>
 * 下单链路里 {@code executeInOneTransaction} 包住了三处写入，而其中任何一处
 * 将来都可能自己再调一次 {@code inTransaction}（例如中继要原子地推进多条消息）。
 * 三种处理里：
 * <ul>
 *   <li>开新事务 → 内层提交后外层回滚，内层的写入留了下来。这是静默的原子性破坏；</li>
 *   <li>报错 → 把"组合一个更大的事务单元"这件正常的事变成禁止的事；</li>
 *   <li><b>复用外层</b> → 语义与 JDBC/Spring 的传播行为一致，且是新写代码时的直觉预期。</li>
 * </ul>
 * 这里选复用，且<b>刻意不做 savepoint</b>：本工程没有任何一处需要"内层失败但外层继续"
 * 的语义，而 savepoint 的成本是"回滚粒度"这件事突然变成调用方要理解的概念。
 * 引入一个没有使用场景的机制，只会让下一个读代码的人以为有人在用它。
 *
 * <h2>回滚后必须先把 ThreadLocal 清掉，再把异常抛出去</h2>
 * 顺序反了会出现一个很难查的现象：调用方在 catch 里补写一条"裁决记录"
 * （{@code OrderTransactionExecutor} 正是这么做的），而这条记录会写进
 * <b>那个已经被回滚、且即将被关闭的连接</b>上 —— 于是裁决在库里根本读不到，
 * 回查永远 UNKNOWN，半消息最后被丢弃。所以 {@code finally} 里先
 * {@code current.remove()}，异常才继续往上走。
 *
 * <h2>它同时是"这个工程连的是哪种库"的唯一绑定点（#25-9）</h2>
 * 方言在<b>构造期</b>注入一次，之后由 {@link #times()} 分发给全部六个仓储。
 * 这样做的理由与 {@code ThreadLocal} 那条同源：<b>让"用哪种方言"结构上无法被漏掉</b>——
 * 如果改成每个仓储各自从配置里取一次，那么"某个仓储忘了取"的表现是
 * 它在 MySQL 上悄悄发出 PG 语法，而那条语句恰好可能也能跑
 * （比如两者都接受的 {@code SELECT}），直到某一次写库才炸。
 */
public class JdbcUnitOfWork implements UnitOfWork {

    private static final Logger log = LoggerFactory.getLogger(JdbcUnitOfWork.class);

    private final DataSource dataSource;

    /** 存储方言，见类注释末节。 */
    private final SqlDialect dialect;

    /** 方言相关的时间转换，六个仓储共用同一份（见 {@link #times()}）。 */
    private final SqlTimes times;

    private final ThreadLocal<Connection> current = new ThreadLocal<>();

    private final AtomicLong begun = new AtomicLong();
    private final AtomicLong committed = new AtomicLong();
    private final AtomicLong rollbackAttempts = new AtomicLong();

    public JdbcUnitOfWork(DataSource dataSource, SqlDialect dialect) {
        if (dataSource == null) {
            throw new IllegalArgumentException("dataSource must not be null");
        }
        if (dialect == null) {
            throw new IllegalArgumentException("dialect must not be null"
                    + "：方言决定 SQL 文本与时间列类型，缺了它只能靠猜 —— 而猜错的症状是运行期语法错误");
        }
        this.dataSource = dataSource;
        this.dialect = dialect;
        this.times = new SqlTimes(dialect);
    }

    /** 本工作单元绑定的存储方言。 */
    public SqlDialect dialect() {
        return dialect;
    }

    /** 方言相关的时间转换入口。包可见：返回类型本身不对外（见 {@link SqlTimes}）。 */
    SqlTimes times() {
        return times;
    }

    @Override
    public <T> T inTransaction(Supplier<T> work) {
        if (work == null) {
            throw new IllegalArgumentException("work must not be null");
        }
        if (current.get() != null) {
            // 嵌套：复用外层事务，不提交也不回滚（见类注释）。
            return work.get();
        }

        Connection connection = null;
        begun.incrementAndGet();
        try {
            connection = dataSource.getConnection();
            connection.setAutoCommit(false);
            // 必须在执行 work 之前放进 ThreadLocal，否则仓储拿不到这条连接，
            // 会各自开一条自动提交的连接 —— 事务看起来"执行了"，但一个字节都没管住。
            current.set(connection);

            T result = work.get();
            connection.commit();
            committed.incrementAndGet();
            return result;
        } catch (RuntimeException | Error e) {
            // 业务代码/仓储把 SQLException 包成了运行时异常，走到这里就是"事务失败"。
            rollbackQuietly(connection, e);
            throw e;
        } catch (SQLException e) {
            // 只可能来自 getConnection / setAutoCommit / commit 这三处。
            // 它们失败意味着"事务根本没开始"或"提交结果未知"，与业务失败不是一回事，
            // 所以包成 IllegalStateException 并带上是哪一步 —— 不要伪装成业务异常。
            rollbackQuietly(connection, e);
            throw new IllegalStateException("事务边界自身失败（连接/提交阶段）：" + e.getMessage(), e);
        } finally {
            // ⚠️ 先清 ThreadLocal 再让异常继续传播：调用方的 catch 里可能还要写"裁决记录",
            // 它必须拿到一条<b>新的、能提交的</b>连接（见类注释）。
            current.remove();
            release(connection);
        }
    }

    /**
     * 取当前连接：事务内复用，事务外自开自关（自动提交）。
     *
     * <p>这是仓储<b>唯一</b>获取连接的入口。设计成"事务外也能用"是必要的：
     * 排障端点、回查路径、种子数据写入都在事务之外，如果它们拿不到连接，
     * 就得各自持有一个 {@link DataSource} 并自己处理关闭 —— 那才是连接泄漏的温床。
     */
    public <T> T withConnection(SqlCall<T> work) {
        Connection existing = current.get();
        if (existing != null) {
            try {
                return work.apply(existing);
            } catch (SQLException e) {
                throw new IllegalStateException("SQL 执行失败（事务内）：" + e.getMessage(), e);
            }
        }
        try (Connection connection = dataSource.getConnection()) {
            return work.apply(connection);
        } catch (SQLException e) {
            throw new IllegalStateException("SQL 执行失败（自动提交）：" + e.getMessage(), e);
        }
    }

    /** 当前线程是否在一个事务里（供断言与排障使用）。 */
    public boolean inTransactionNow() {
        return current.get() != null;
    }

    /** 恒定 {@code true}：本实现提供真正的原子性与隔离性。 */
    @Override
    public boolean atomic() {
        return true;
    }

    @Override
    public String describe() {
        return "真事务（" + dialect.id() + "/JDBC）：一个事务一个连接，库存/消息/订单同生共死，失败整体回滚";
    }

    private void rollbackQuietly(Connection connection, Throwable cause) {
        if (connection == null) {
            return;
        }
        rollbackAttempts.incrementAndGet();
        try {
            connection.rollback();
            log.warn("事务已回滚：{}", cause.toString());
        } catch (SQLException rollbackFailure) {
            // ─────────────────────────────────────────────────────────────────────
            // 回滚自己也失败 ⇒ 这条连接的物理状态未知。**这一条必须留下可用的线索**，
            // 因为它是人工对账（#25-6）唯一能依赖的东西。
            //
            // ⚠️ #25-10 实测补记（真分库下这条日志曾**误报**）：ShardingSphere 的 rollback 是
            //   "对每条物理连接都试一遍、把失败的那些**聚合起来再抛**"
            //   （DriverDatabaseConnectionManager#rollback → ForceExecuteTemplate），
            //   所以抛异常**不**意味着全部没滚成功，只意味着"**至少有一条**没滚成功"。
            //
            // ★ #25-18：上面那句"数据库状态不确定"因此是**过头的话**，已改掉 —— 见下面的措辞。
            //   同时把"至少有一条"变成**可数的数字**。取证（`javap -v`）：
            //   ForceExecuteTemplate#throwSQLExceptionIfNecessary 会**新建一个 message 为空**
            //   的 SQLException 当**容器**（常量池里那句 `ldc` 指向的正是空字符串常量），
            //   然后对**每条失败的物理连接**各调一次
            //   `REF_invokeVirtual java/sql/SQLException.setNextException`。
            //   ⇒ 所以真正的失败在**那条链的后继**里，**容器自己不算一条**。
            //     这一点值钱是因为它极易搞错：把容器也算进去就会**多报一条**——
            //     本方法的第一个版本正是这么错的（日志里写"2 条"，实际失败 1 条，见 §1.35）。
            //   实测基线（第三十六轮日志 `_s36-shard.txt`）：5 条这种告警里 **4 条是空消息**（80%）。
            // ─────────────────────────────────────────────────────────────────────
            List<Throwable> failures = rollbackFailures(rollbackFailure);
            // 顺带把"至少有一条"向上影响用户看到的那条异常：调用方拿到的异常会带上一段人能读的后缀，
            // 而不是一句没有信息的 "java.sql.SQLException: "。
            cause.addSuppressed(new SQLException(
                    "回滚时 " + failures.size() + " 条物理连接报告失败；详见 JdbcUnitOfWork 的 ERROR 日志与 suppressed 异常"));
            if (failures.size() == 1) {
                // 只有一条：单库形态（或跨库但只有一条失败）—— 此时"这个连接的状态未知"是**结论本身**，
                // 而它一定带着原因（不再出现"空消息"那种什么都没说的情况）。
                log.error("回滚失败，这条连接的状态不确定，需要人工核对其写入是否留下：{}",
                        failures.get(0).toString(), failures.get(0));
            } else {
                // 多条：跨库/分片形态。**断言"状态不确定"是错的** —— 只能断言"至少有一条失败"，
                // 而这也正是可直接行动的信息：其余那些接收方要么已提交、要么根本没开始。
                log.error("回滚在 {} 条物理连接上失败（至少有一条没滚成功；其余接收方的状态需逐个核对，"
                                + "不能一概而论）：{}",
                        failures.size(), summarize(failures), rollbackFailure);
            }
        }
    }

    /**
     * 从聚合异常里取出"<b>每条失败的物理连接</b>各自的原因"。
     *
     * <h2>为什么不能直接把整条 {@code nextException} 链当成失败清单</h2>
     * ShardingSphere 的 {@code ForceExecuteTemplate#throwSQLExceptionIfNecessary} 是
     * "**新建一个 message 为空的异常当容器**，再对每条失败的连接调一次
     * {@link SQLException#setNextException}"（`javap -v` 取证的常量池见上）。
     * 所以链的**第 0 个是容器、不是一条失败** —— 把它算进去会**多报一条**。
     *
     * <p>这个区别不是咬文嚼字：那个数字是运维拿去决定"要核几个库"的，
     * 多一个都会让人去找一个并不存在的受影响方。
     *
     * <p>后继为空时说明这不是聚合容器、而是一条普通 JDBC 异常（单连接形态常见，
     * 例如 {@code Connection is closed}）—— 它自己就是那条失败，不能报成 0 条。
     */
    private static List<Throwable> rollbackFailures(SQLException aggregate) {
        List<Throwable> failures = new ArrayList<>();
        for (SQLException e = aggregate.getNextException(); e != null && !failures.contains(e);
             e = e.getNextException()) {
            failures.add(e);
        }
        return failures.isEmpty() ? List.of(aggregate) : failures;
    }

    /** 把若干条原因压成一行可读文本（每条只取"类名: 消息"，避免日志被堆栈淹没）。 */
    private static String summarize(List<Throwable> chain) {
        StringBuilder text = new StringBuilder();
        for (Throwable t : chain) {
            if (!text.isEmpty()) {
                text.append(" ｜ ");
            }
            text.append(t.getClass().getSimpleName()).append(": ").append(t.getMessage());
        }
        return text.toString();
    }

    private void release(Connection connection) {
        if (connection == null) {
            return;
        }
        try {
            if (!connection.getAutoCommit()) {
                // 还回连接池前把 autoCommit 复位。HikariCP 也会复位，但这里不依赖它 ——
                // "连接归还时是否干净"这件事如果只靠池的实现保证，换池就会出问题，
                // 而症状是"下一个人拿到一条 autoCommit=false 的连接"，完全无法联想到原因。
                connection.setAutoCommit(true);
            }
        } catch (SQLException e) {
            log.debug("复位 autoCommit 失败（连接即将归还连接池，由池负责丢弃）：{}", e.getMessage());
        } finally {
            try {
                connection.close();
            } catch (SQLException e) {
                log.debug("归还连接失败：{}", e.getMessage());
            }
        }
    }

    /**
     * 执行统计（供排障端点）。
     *
     * @param begun            开启过的事务数
     * @param committed        提交成功的事务数
     * @param rollbackAttempts 尝试回滚的次数。与内存实现的同名计数器不同：<b>这里的每一次
     *                         都真的撤销了写入</b>（内存实现下它只是"本应回滚"的计数）
     */
    public record Stats(long begun, long committed, long rollbackAttempts) {
    }

    public Stats stats() {
        return new Stats(begun.get(), committed.get(), rollbackAttempts.get());
    }

    /** 允许 {@link SQLException} 的取值函数（JDBC 的受检异常不能进 {@link Supplier}）。 */
    @FunctionalInterface
    public interface SqlCall<T> {

        T apply(Connection connection) throws SQLException;
    }
}
