package com.tradehub.app.storage.jdbc;

import com.tradehub.domain.order.OrderRecord;
import com.tradehub.domain.order.OrderRepository;
import com.tradehub.domain.order.OrderStatus;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;

/**
 * 订单仓储的 JDBC 实现（#25-5c）。
 *
 * <h2>它与内存实现是同一份契约的两种执行方式，不是"真货与假货"</h2>
 * {@link InMemoryOrderRepository} 刻意复刻了真库上会真实发生的三件事
 * （主键唯一、读出的对象不可变、CAS 原子）。这里做的是把这三件事
 * 交给 PG 去做：那句 {@code UPDATE ... WHERE order_id = ? AND status = ?}
 * 的 {@code affectedRows} 就是 CAS 的全部，不需要任何应用层锁。
 *
 * <h2>{@code affectedRows == 0} 的两种含义必须分开，而分开它需要第二条查询</h2>
 * <pre>
 *   affectedRows == 0
 *        ├─ 订单存在但状态不是 expected   → 正常的并发裁决（关单输给支付），返回 false
 *        └─ 订单压根不存在                 → 数据异常，必须抛（调用方会告警）
 * </pre>
 * 只返回 {@code false} 会让第二种被当成"我输了这次竞争"，于是
 * "延迟消息指向一个已被清理的订单"这件事永远没人发现。
 * 所以这里在 0 行时补一次 {@code SELECT 1} 去区分 —— 多一次往返换一个可发现的故障，划算。
 *
 * <h2>重复主键异常必须被翻译成领域语义</h2>
 * PG 的报错是一句 {@code duplicate key value violates unique constraint "trade_order_pkey"}，
 * 而调用方（执行器）需要知道的是"这一次下单撞上了既有订单号"。
 * 翻译动作放在这一层而不是让它冒到上层：上层若去匹配 {@code SQLState}，
 * 就把"我用的是 PG"这件事泄漏到了业务代码里 —— 换库那天会静默失效
 * （新库的 SQLState 不同，异常变成"未知写失败"，而它恰好也能导致回滚，
 * 所以功能看起来还是对的，只有错误码与排障方向歪了）。
 *
 * <p>★ #25-9 真的换了一次库（加 MySQL），上面那句预言因此兑现了一半：
 * 泄漏确实存在（本类当时硬编码 {@code SQLState 23505}），但<b>代价没有被付</b> ——
 * 因为判据搬到了 {@link SqlDialect#isUniqueViolation}：PG 认 {@code 23505}，
 * MySQL 认错误码 {@code 1062}。本类现在<b>一个数据库相关的常量都没有</b>。
 * 这段注释留在原处不删，是它要说的事仍然成立：<b>判据可以下沉到方言，
 * 但绝不能再冒回业务层</b>。
 */
public class JdbcOrderRepository implements OrderRepository {

    private final JdbcUnitOfWork unitOfWork;
    private final String table;

    public JdbcOrderRepository(JdbcUnitOfWork unitOfWork, String schema) {
        if (unitOfWork == null) {
            throw new IllegalArgumentException("unitOfWork must not be null");
        }
        this.unitOfWork = unitOfWork;
        this.table = schema + "." + TradeSchemaInitializer.TABLE_ORDER;
    }

    @Override
    public void insert(OrderRecord order) {
        String sql = "INSERT INTO " + table
                + " (order_id, user_id, sku_id, quantity, amount_cents, status, created_at)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?)";
        unitOfWork.withConnection(connection -> {
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                ps.setString(1, order.orderId());
                ps.setString(2, order.userId());
                ps.setString(3, order.skuId());
                ps.setInt(4, order.quantity());
                ps.setLong(5, order.amountCents());
                ps.setString(6, order.status().name());
                unitOfWork.times().bind(ps, 7, order.createdAt());
                ps.executeUpdate();
            } catch (SQLException e) {
                throw translateInsertFailure(order, e);
            }
            return null;
        });
    }

    @Override
    public Optional<OrderRecord> find(String orderId) {
        String sql = "SELECT order_id, user_id, sku_id, quantity, amount_cents, status, created_at"
                + " FROM " + table + " WHERE order_id = ?";
        return unitOfWork.withConnection(connection -> {
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                ps.setString(1, orderId);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? Optional.of(map(rs)) : Optional.<OrderRecord>empty();
                }
            }
        });
    }

    @Override
    public boolean compareAndSetStatus(String orderId, OrderStatus expected, OrderStatus target) {
        String update = "UPDATE " + table + " SET status = ? WHERE order_id = ? AND status = ?";
        return unitOfWork.withConnection(connection -> {
            try (PreparedStatement ps = connection.prepareStatement(update)) {
                ps.setString(1, target.name());
                ps.setString(2, orderId);
                ps.setString(3, expected.name());
                if (ps.executeUpdate() > 0) {
                    return true;
                }
            }
            // 0 行：状态不匹配 or 订单不存在。必须区分开（见类注释）。
            if (!exists(connection, orderId)) {
                throw new IllegalArgumentException("订单不存在，无法更新状态：orderId=" + orderId);
            }
            return false;
        });
    }

    /** 全量订单数（供排障端点判断"表里到底有没有东西"，不返回明细）。 */
    public long count() {
        return unitOfWork.withConnection(connection -> {
            try (PreparedStatement ps = connection.prepareStatement("SELECT count(*) FROM " + table);
                 ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        });
    }

    private boolean exists(java.sql.Connection connection, String orderId) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT 1 FROM " + table + " WHERE order_id = ?")) {
            ps.setString(1, orderId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    /** 非静态：它要用 {@link SqlTimes}，而那是按方言绑定的（见该类注释）。 */
    private OrderRecord map(ResultSet rs) throws SQLException {
        return new OrderRecord(rs.getString("order_id"),
                rs.getString("user_id"),
                rs.getString("sku_id"),
                rs.getInt("quantity"),
                rs.getLong("amount_cents"),
                OrderStatus.valueOf(rs.getString("status")),
                unitOfWork.times().read(rs, "created_at"));
    }

    /**
     * 把"唯一键冲突"翻译成领域语义。判据来自 {@link SqlDialect#isUniqueViolation} ——
     * 本方法<b>不认识任何数据库</b>，这正是它该有的样子（见类注释末节）。
     */
    private RuntimeException translateInsertFailure(OrderRecord order, SQLException e) {
        if (unitOfWork.dialect().isUniqueViolation(e)) {
            // 与内存实现同一句话：调用方按"重复下单"处理（对应 ORDER_INSERT_FAILED）。
            return new IllegalStateException("订单号已存在，拒绝重复写入：" + order.orderId(), e);
        }
        return new IllegalStateException("写订单失败 orderId=" + order.orderId() + "：" + e.getMessage(), e);
    }
}
