package com.tradehub.app.storage.jdbc;

import com.tradehub.app.ledger.LedgerSnapshotSource;
import com.tradehub.domain.ledger.StockJournal;
import com.tradehub.domain.ledger.TradeLedgerSnapshot;
import com.tradehub.domain.mq.LocalMessage;
import com.tradehub.domain.mq.LocalMessageState;
import com.tradehub.domain.mq.LocalTransactionLog;
import com.tradehub.domain.mq.LocalTransactionState;
import com.tradehub.domain.order.OrderRecord;
import com.tradehub.domain.order.OrderStatus;
import com.tradehub.domain.promo.CouponHold;
import com.tradehub.domain.stock.StockDomainService.SkuStock;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/**
 * PG 装配下的账本取数（#25-6）。
 *
 * <h2>为什么它直接写六条 {@code SELECT}，而不复用六个仓储</h2>
 * 六个仓储的端口都<b>没有</b>"列全表"这个动作，而且不该有：端口是业务契约，
 * "把一张会长到几十万行的表倒出来"不是一个业务动作（这也是
 * {@code TradeDiagnosticsController} 在 PG 装配下只报 {@code count()} 的原因）。
 * 对账是唯一需要全表的地方，所以这个能力就落在这里 —— 一个专为取数而生的类，
 * 而不是往六个端口里各塞一个 {@code findAll}。
 *
 * <h2>六条 SELECT 不在同一个事务里，这是刻意的</h2>
 * 对账是小时级任务，它容忍一个只读窗口：抄完订单表之后、抄库存表之前发生的那笔下单，
 * 会表现为"订单在、流水还没有"这一类差异。这一类差异是<b>假差异</b>，
 * 而它的代价只是"多报一条、下次对账自己消失"。用一条长事务把六条读锁在一起
 * 换来的是"零假差异"，但它会让对账期间的下单被阻塞 ——
 * 一个排障工具不该有阻塞主链路的能力。
 *
 * <p>这个取舍的另一半是：<b>差异率非 0 的结论是"疑似不平"，不是"已确认不平"</b>
 * （见 {@link TradeLedgerSnapshot}）。要定罪，人工按订单号回查一遍即可。
 *
 * <h2>{@code emptyScope} 在 PG 下尤其要小心</h2>
 * 空库（表都建好、还没下单）读出来六本全空，{@code checkedItems == 0}，
 * 差异率 0 —— 这与"账是平的"必须能分辨（见 {@code ReconciliationReport.emptyScope}）。
 * 所以这里不做任何"没有订单就直接返回空快照"的短路：让快照如实反映"六本都是空"，
 * 由报告层去表达"没对上任何账"。
 */
public class JdbcLedgerSnapshotSource implements LedgerSnapshotSource {

    private final JdbcUnitOfWork unitOfWork;
    private final String schema;

    public JdbcLedgerSnapshotSource(JdbcUnitOfWork unitOfWork, String schema) {
        if (unitOfWork == null) {
            throw new IllegalArgumentException("unitOfWork must not be null");
        }
        this.unitOfWork = unitOfWork;
        this.schema = schema;
    }

    @Override
    public TradeLedgerSnapshot snapshot() {
        List<OrderRecord> orders = unitOfWork.withConnection(connection ->
                query(connection, "SELECT order_id, user_id, sku_id, quantity, amount_cents, status, created_at"
                        + " FROM " + table(TradeSchemaInitializer.TABLE_ORDER)
                        + " ORDER BY created_at, order_id", this::mapOrder));
        List<SkuStock> stocks = unitOfWork.withConnection(connection ->
                query(connection, "SELECT sku_id, total, reserved FROM " + table(TradeSchemaInitializer.TABLE_STOCK)
                        + " ORDER BY sku_id", JdbcLedgerSnapshotSource::mapStock));
        List<CouponHold> couponHolds = unitOfWork.withConnection(connection ->
                query(connection, "SELECT order_id, amount_cents, state FROM "
                        + table(TradeSchemaInitializer.TABLE_COUPON_HOLD) + " ORDER BY order_id",
                        JdbcLedgerSnapshotSource::mapCouponHold));
        List<LocalTransactionLog.Entry> transactions = unitOfWork.withConnection(connection ->
                query(connection, "SELECT biz_key, state, cause, reason, recorded_at FROM "
                        + table(TradeSchemaInitializer.TABLE_TX_LOG) + " ORDER BY recorded_at, biz_key",
                        this::mapVerdict));
        List<LocalMessage> messages = unitOfWork.withConnection(connection ->
                query(connection, "SELECT message_id, topic, biz_key, body, delay_level, state, attempts,"
                        + " max_attempts, next_attempt_at, last_error, created_at, updated_at FROM "
                        + table(TradeSchemaInitializer.TABLE_MESSAGE) + " ORDER BY created_at, message_id",
                        this::mapMessage));
        List<StockJournal.Entry> stockJournal = unitOfWork.withConnection(connection ->
                query(connection, "SELECT order_id, sku_id, quantity, kind, recorded_at FROM "
                        + table(TradeSchemaInitializer.TABLE_STOCK_JOURNAL) + " ORDER BY recorded_at, order_id",
                        this::mapJournal));

        return new TradeLedgerSnapshot(orders, stocks, couponHolds, transactions, messages, stockJournal);
    }

    private String table(String name) {
        return schema + "." + name;
    }

    @FunctionalInterface
    private interface RowMapper<T> {
        T map(ResultSet rs) throws SQLException;
    }

    private static <T> List<T> query(java.sql.Connection connection, String sql, RowMapper<T> mapper)
            throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            List<T> rows = new ArrayList<>();
            while (rs.next()) {
                rows.add(mapper.map(rs));
            }
            return List.copyOf(rows);
        }
    }

    /**
     * 五个映射方法都是<b>实例</b>方法（#25-9）：它们要读时间列，而"怎么读"取决于方言
     * （PG 的 {@code timestamptz} → {@code OffsetDateTime}，MySQL 的 {@code DATETIME} →
     * {@code LocalDateTime}）。原本它们是 {@code static}、靠一个静态的
     * {@link SqlTimes} 工具类；方言进来之后那三个方法没法再是静态的了。
     *
     * <p>刻意没有为了让它们保持静态而引入"当前方言"这种全局状态 ——
     * 那种写法会让"这份快照是用哪种方言读出来的"变得不可见，而对账报告要能自证。
     */
    private OrderRecord mapOrder(ResultSet rs) throws SQLException {
        return new OrderRecord(rs.getString("order_id"),
                rs.getString("user_id"),
                rs.getString("sku_id"),
                rs.getInt("quantity"),
                rs.getLong("amount_cents"),
                OrderStatus.valueOf(rs.getString("status")),
                unitOfWork.times().read(rs, "created_at"));
    }

    private static SkuStock mapStock(ResultSet rs) throws SQLException {
        return new SkuStock(rs.getString("sku_id"), rs.getInt("total"), rs.getInt("reserved"));
    }

    private static CouponHold mapCouponHold(ResultSet rs) throws SQLException {
        return new CouponHold(rs.getString("order_id"),
                rs.getLong("amount_cents"),
                CouponHold.State.valueOf(rs.getString("state")));
    }

    private LocalTransactionLog.Entry mapVerdict(ResultSet rs) throws SQLException {
        return new LocalTransactionLog.Entry(rs.getString("biz_key"),
                LocalTransactionState.valueOf(rs.getString("state")),
                LocalTransactionLog.RollbackCause.valueOf(rs.getString("cause")),
                rs.getString("reason"),
                unitOfWork.times().read(rs, "recorded_at"));
    }

    private LocalMessage mapMessage(ResultSet rs) throws SQLException {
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

    private StockJournal.Entry mapJournal(ResultSet rs) throws SQLException {
        return new StockJournal.Entry(rs.getString("order_id"),
                rs.getString("sku_id"),
                rs.getInt("quantity"),
                StockJournal.Kind.valueOf(rs.getString("kind")),
                unitOfWork.times().read(rs, "recorded_at"));
    }
}
