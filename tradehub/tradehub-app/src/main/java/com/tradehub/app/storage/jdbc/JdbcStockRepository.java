package com.tradehub.app.storage.jdbc;

import com.tradehub.domain.stock.StockDomainService.SkuStock;
import com.tradehub.domain.stock.StockRepository;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;
import java.util.Optional;

/**
 * 库存仓储的 JDBC 实现（#25-5c）。
 *
 * <h2>为什么 {@link #findForUpdate} 是这个类存在的最大理由</h2>
 * 库存是唯一一个"必须读了才能判、判了之后还要写回去"的资源，
 * 所以它是超卖的唯一入口。要堵住它，读就必须拿锁：
 * <pre>
 *   两个并发下单，库存只剩 1 件
 *     不加锁：都读到 reserved=0 → 都判定"还有 1 件可售" → 都写回 reserved=1
 *             ⇒ 卖出 2 件（两个订单都成了），而库存账面上只扣了 1 件
 *     加锁：  A 拿到行锁读到 0、判定可售、写 1、提交；B 在 SELECT ... FOR UPDATE 上等着，
 *             拿到锁后读到 reserved=1、判定不可售、回滚。⇒ 刚好卖出 1 件
 * </pre>
 * 这正是 {@code InMemoryStockRepository} 那句"覆盖写"在真库上必须升级成带条件的写
 * 所对应的东西（见 {@code OrderTransactionExecutor} 关于内存补偿边界的注释）。
 *
 * <h2>{@code save} 用 upsert 而不是 {@code UPDATE}</h2>
 * 端口语义是"覆盖写入快照"，而内存实现里 SKU 不存在时 {@code save} 会先初始化再写
 * （这样种子数据不必预置全部 SKU）。{@code ON CONFLICT ... DO UPDATE} 正好是这句话的 SQL 形态。
 * 若写成 {@code UPDATE}，第一次下单一个没预置过的 SKU 会静默改到 0 行 ——
 * 表现为"下单成功了但库存没扣"，而这比报错危险得多。
 *
 * <p>#25-9 起这句话的文本由 {@link SqlDialect} 生成（MySQL 侧是
 * {@code ON DUPLICATE KEY UPDATE ...}），本类<b>不再知道</b>自己连的是哪种库 ——
 * 两条语句在构造期就生成好（方言是 {@link JdbcUnitOfWork} 的属性，一生不变），
 * 之后的每次下单不会多出任何字符串拼接。
 *
 * <h2>表上那条 {@code reserved <= total} 约束不是备份，是第二道防线</h2>
 * 领域层保证"这个操作合法"，表约束保证"库里永远不存在非法快照"。
 * 对账时人工改库（很常见）只有第二道防线还在，所以两条都要有。
 *
 * <p>⚠️ 这条约束在 MySQL 上的强度<b>比 PG 侧弱一点</b>：{@code seedIfAbsent} 用的是
 * {@code INSERT IGNORE}，而它会连 CHECK 违规一起降级成 warning（见
 * {@link SqlDialect#insertIgnoringAnyConflict} 里记着的代价）。业务写入路径不受影响 ——
 * 那条路径走 {@code save}，用的是会如实报错的 upsert。
 */
public class JdbcStockRepository implements StockRepository {

    private final JdbcUnitOfWork unitOfWork;
    private final String table;

    /** 整快照覆盖写（冲突则更新）。构造期生成一次，见类注释。 */
    private final String upsertSql;

    /** 只在不存在时插入（冲突则什么都不做）。 */
    private final String insertIfAbsentSql;

    public JdbcStockRepository(JdbcUnitOfWork unitOfWork, String schema) {
        if (unitOfWork == null) {
            throw new IllegalArgumentException("unitOfWork must not be null");
        }
        this.unitOfWork = unitOfWork;
        this.table = schema + "." + TradeSchemaInitializer.TABLE_STOCK;
        SqlDialect dialect = unitOfWork.dialect();
        this.upsertSql = dialect.insertOverwritingConflict(table, "sku_id, total, reserved",
                "?, ?, ?", "sku_id", List.of("total", "reserved"));
        this.insertIfAbsentSql = dialect.insertIgnoringAnyConflict(table, "sku_id, total, reserved", "?, ?, 0");
    }

    @Override
    public Optional<SkuStock> find(String skuId) {
        return read(skuId, "");
    }

    /**
     * 加锁读：{@code SELECT ... FOR UPDATE}。
     *
     * <p>⚠️ 只有落在一个已经开启的事务里才有效。{@code FOR UPDATE} 在自动提交模式下
     * 会立刻释放锁（等于没加），所以这里在事务外会<b>直接拒绝</b>，
     * 而不是"帮你开一个事务"：后者会让调用方以为"我读到的是别人的最新值"，实际不是。
     */
    @Override
    public Optional<SkuStock> findForUpdate(String skuId) {
        if (!unitOfWork.inTransactionNow()) {
            throw new IllegalStateException(
                    "findForUpdate 必须在事务内调用：加锁读在自动提交模式下会立刻释放锁（等于没加锁），"
                            + "静默放行会让调用方以为拿到了一把锁。skuId=" + skuId);
        }
        return read(skuId, " FOR UPDATE");
    }

    @Override
    public void save(SkuStock stock) {
        unitOfWork.withConnection(connection -> {
            try (PreparedStatement ps = connection.prepareStatement(upsertSql)) {
                ps.setString(1, stock.skuId());
                ps.setInt(2, stock.total());
                ps.setInt(3, stock.reserved());
                ps.executeUpdate();
            }
            return null;
        });
    }

    /**
     * 写入种子库存，<b>已存在则什么都不做</b>。
     *
     * <p>与内存实现里"构造期 seed 覆盖写"刻意不同，这是真库上必须做的选择：
     * 这个应用会被重启很多次（探针要重启验证持久化、滚动发布要重起）。
     * 若种子是覆盖写，那么每次重启都会把库存<b>重置回初始值</b> ——
     * 已预扣的量被抹掉，账立刻对不上，而且看起来像"重启治好了库存泄漏"。
     * {@code DO NOTHING} 让种子只在第一次生效，之后的库存状态由业务自己负责。
     *
     * <p>返回值（"这次到底插没插"）是这条语句的<b>契约</b>而不是副作用，所以它不能靠
     * 换一种写法就能拿到 —— 见 {@link SqlDialect#insertIgnoringAnyConflict}
     * 里记着的那条"MySQL 上为什么不能用 ON DUPLICATE KEY UPDATE"。
     *
     * @return 是否真的插入了（false = 这个 SKU 早已存在，本次什么都没做）
     */
    public boolean seedIfAbsent(String skuId, int total) {
        return unitOfWork.withConnection(connection -> {
            try (PreparedStatement ps = connection.prepareStatement(insertIfAbsentSql)) {
                ps.setString(1, skuId);
                ps.setInt(2, total);
                return ps.executeUpdate() > 0;
            }
        });
    }

    private Optional<SkuStock> read(String skuId, String suffix) {
        String sql = "SELECT sku_id, total, reserved FROM " + table + " WHERE sku_id = ?" + suffix;
        return unitOfWork.withConnection(connection -> {
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                ps.setString(1, skuId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return Optional.<SkuStock>empty();
                    }
                    return Optional.of(new SkuStock(rs.getString("sku_id"),
                            rs.getInt("total"), rs.getInt("reserved")));
                }
            }
        });
    }
}
