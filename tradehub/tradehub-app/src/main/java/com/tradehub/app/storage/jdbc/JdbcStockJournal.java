package com.tradehub.app.storage.jdbc;

import com.tradehub.domain.ledger.StockJournal;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;

/**
 * 库存流水的 JDBC 实现（#25-6）。
 *
 * <h2>它凭什么让"余额 = 流水之和"这条恒等式真正成立</h2>
 * 内存实现下 {@link #append} 与库存写入是两次独立的 Map 操作，中间有一个窗口；
 * 而这里 {@code append} 走的是 {@link JdbcUnitOfWork#withConnection} ——
 * 当它被 {@code OrderTransactionExecutor} 在事务内调用时，它复用的是<b>同一条连接</b>，
 * 于是"扣库存"与"记流水"落在同一个 {@code COMMIT} 里：
 * <pre>
 *   BEGIN
 *     UPDATE sku_stock SET reserved = ?
 *     INSERT INTO stock_journal (order_id, sku_id, quantity, kind, recorded_at) VALUES (...)
 *   COMMIT    ← 要么两样都在，要么两样都不在
 * </pre>
 * 这条性质对账任务依赖它，但不<b>假设</b>它 —— 对账存在的意义正是"万一它没成立，
 * 我得能发现"。所以这里不写任何"一定会成功"的注释，只写清楚"它必须同事务调用"。
 *
 * <h2>为什么这张表不需要唯一键、也需要索引</h2>
 * 流水是<b>多个条目共享一个订单号</b>的（预扣一条、归还一条），所以
 * {@code order_id} 不能做唯一键 —— 这一点与 {@code local_tx_log}（一单一裁决）正好相反，
 * 是两本账粒度不同的直接后果。
 * 而 {@code order_id} 上的普通索引是必须的：逐笔对账会按订单查它，走全表扫会让
 * 对账成本随流水总量线性增长。
 *
 * <h2>为什么 {@code quantity} 上的 CHECK 不写 {@code > 0}</h2>
 * 写了。方向由 {@code kind} 表达、数量恒为正，这条不变量在 {@link StockJournal.Entry}
 * 的紧凑构造器里已经守了一遍，表上再守一遍的理由与 {@code sku_stock} 的
 * {@code reserved <= total} 相同：<b>对账时人工改库是常态</b>，那时只有表约束还在。
 */
public class JdbcStockJournal implements StockJournal {

    private static final String COLUMNS = "order_id, sku_id, quantity, kind, recorded_at";

    private final JdbcUnitOfWork unitOfWork;
    private final String table;

    public JdbcStockJournal(JdbcUnitOfWork unitOfWork, String schema) {
        if (unitOfWork == null) {
            throw new IllegalArgumentException("unitOfWork must not be null");
        }
        this.unitOfWork = unitOfWork;
        this.table = schema + "." + TradeSchemaInitializer.TABLE_STOCK_JOURNAL;
    }

    @Override
    public void append(Entry entry) {
        if (entry == null) {
            throw new IllegalArgumentException("entry must not be null");
        }
        // 先在领域构造器上"用一遍"校验（Entry 的紧凑构造器负责），再落到 SQL。
        // 与 JdbcLocalTransactionLog 同一手法：不把校验抄一遍，避免库里的数据
        // 比领域对象允许的更宽松。
        String sql = "INSERT INTO " + table + " (" + COLUMNS + ") VALUES (?, ?, ?, ?, ?)";
        unitOfWork.withConnection(connection -> {
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                ps.setString(1, entry.orderId());
                ps.setString(2, entry.skuId());
                ps.setInt(3, entry.quantity());
                ps.setString(4, entry.kind().name());
                unitOfWork.times().bind(ps, 5, entry.at());
                ps.executeUpdate();
            }
            return null;
        });
    }

    @Override
    public List<Entry> findByOrder(String orderId) {
        // ORDER BY kind 让"预扣在前"这件事在真库上也成立（RESERVE 的枚举序号小于 RELEASE，
        // 但这里刻意不用序号排序 —— 枚举顺序不该被 SQL 依赖）。用 recorded_at 定序即可，
        // 同一单的预扣必然早于归还（时间上）。
        String sql = "SELECT " + COLUMNS + " FROM " + table
                + " WHERE order_id = ? ORDER BY recorded_at, kind";
        return unitOfWork.withConnection(connection -> {
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                ps.setString(1, orderId);
                try (ResultSet rs = ps.executeQuery()) {
                    List<Entry> entries = new ArrayList<>();
                    while (rs.next()) {
                        entries.add(map(rs));
                    }
                    return List.copyOf(entries);
                }
            }
        });
    }

    /** 全量流水（按发生时刻排序），供对账取数使用。 */
    public List<Entry> snapshot() {
        String sql = "SELECT " + COLUMNS + " FROM " + table + " ORDER BY recorded_at, order_id, kind";
        return unitOfWork.withConnection(connection -> {
            try (PreparedStatement ps = connection.prepareStatement(sql);
                 ResultSet rs = ps.executeQuery()) {
                List<Entry> entries = new ArrayList<>();
                while (rs.next()) {
                    entries.add(map(rs));
                }
                return List.copyOf(entries);
            }
        });
    }

    /** 非静态：它要用 {@link SqlTimes}，而那是按方言绑定的（见该类注释）。 */
    private Entry map(ResultSet rs) throws java.sql.SQLException {
        return new Entry(rs.getString("order_id"),
                rs.getString("sku_id"),
                rs.getInt("quantity"),
                StockJournal.Kind.valueOf(rs.getString("kind")),
                unitOfWork.times().read(rs, "recorded_at"));
    }
}
