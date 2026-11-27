package com.tradehub.app.storage.jdbc;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;

/**
 * JDBC 与领域类型之间的两处口径转换 —— <b>按方言</b>。
 *
 * <p>只有两个动作，但它们各自堵住一类"不报错但数据不对"的问题：
 *
 * <h2>时间：{@code Instant} ↔ 库里那一列（#25-9 起是两种列类型）</h2>
 * 引入 MySQL 之前这里只有一句话："统一走 {@link java.time.OffsetDateTime}（UTC），
 * 而不是 {@code java.sql.Timestamp}"——因为 {@code Timestamp} 的时区语义依赖 JVM 默认时区，
 * 同一份数据在 CI（UTC）与本机（Asia/Shanghai）会读成相差 8 小时的两个值。
 *
 * <p>MySQL 没有 {@code timestamptz}（{@code TIMESTAMP} 有 2038 上限且会按会话时区隐式换算），
 * 所以那边用 {@code DATETIME(6)} 存 <b>UTC 裸值</b>，读写走 {@link java.time.LocalDateTime}
 * —— 那是一个<b>本来就无时区</b>的类型，驱动没有机会做任何隐式换算。
 *
 * <p>两种类型的选择都指向同一个目的：<b>把"这个时刻是多少"从"取决于部署机器的时区"
 * 变成常量</b>。本工程有大量"到了这个时刻才允许重投"的判断，差 8 小时的表现是
 * "消息立刻被重投"或"消息永远不重投"，而两个环境里都自洽、都不报错。
 *
 * <h2>为什么这两个动作挂在实例上，而不是继续做静态工具类</h2>
 * 它们是<b>方言相关的</b>。做成静态就要在 26 个调用点各传一次方言
 * （{@code SqlTimes.toDb(x, dialect)}），而"漏传就退回 PG"这种默认值
 * 恰好是上一步刚拆掉的那个坑。现在方言只在一个地方绑定：{@link JdbcUnitOfWork} 的构造期。
 *
 * <h2>枚举仍只存名字，且读写两侧都要校验</h2>
 * 枚举以 {@code varchar} 存<b>名字</b>而不是序号：序号会被枚举成员的插入顺序悄悄改变，
 * 而"给枚举中间加一个成员"是一件完全正常的事。读回来时用
 * {@link Enum#valueOf} —— 遇到无法识别的值会抛异常而不是回落到某个默认值。
 * 这是刻意的：库里的 {@code state} 是外部可写的（对账时人工会改它），
 * 读到不认识的值必须立刻炸出来，而不是被当成 {@code INIT} 继续投递。
 */
final class SqlTimes {

    private final SqlDialect dialect;

    SqlTimes(SqlDialect dialect) {
        if (dialect == null) {
            throw new IllegalArgumentException("dialect must not be null");
        }
        this.dialect = dialect;
    }

    /** 本对象绑定的方言（排障与断言用）。 */
    SqlDialect dialect() {
        return dialect;
    }

    /**
     * 把领域时刻绑到 {@code ?} 上。
     *
     * <p>走 {@code setObject} 而不是 {@code setTimestamp}：绑定的对象类型本来就是
     * "该方言认得的那个"（{@code OffsetDateTime} / {@code LocalDateTime}），
     * 再经一次 {@code Timestamp} 只会把时区语义重新引进来。
     */
    void bind(PreparedStatement ps, int index, Instant instant) throws SQLException {
        ps.setObject(index, dialect.toDbInstant(instant));
    }

    /** 从结果集读回时刻。列可空时返回 {@code null}。 */
    Instant read(ResultSet rs, String column) throws SQLException {
        return dialect.readInstant(rs, column);
    }
}
