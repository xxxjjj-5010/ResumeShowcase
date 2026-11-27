package com.tradehub.app.storage.jdbc;

import com.tradehub.domain.promo.CouponHold;
import com.tradehub.domain.promo.CouponHoldRepository;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;
import java.util.Optional;

/**
 * 优惠占用仓储的 JDBC 实现（#25-5c）。
 *
 * <p>它只有两个方法与两张列，所以这里值得说的不是 SQL，而是<b>为什么它必须落库</b>：
 * 占用是"关单时要还回去的东西"，而关单发生在下单成功的 30 分钟之后。
 * 一个只在内存里的占用记录，在下单进程重启后就消失了 ——
 * 于是"查不到占用"这条路径会被走到，而它的语义是"这一单本来就没用券"（正常）。
 * 两种完全不同的情况在端口上必须能分辨（见 {@code CouponHoldRepository} 的注释），
 * 而内存实现下它们<b>分辨不了</b>：重启让"记录丢了"长得和"本来就没有"一模一样。
 * 落库之后这个二义性才消失。
 *
 * <p>{@code save} 覆盖写是端口语义（"整快照写"，与 {@code StockRepository#save} 同）。
 * 占用状态的流转由领域对象 {@link CouponHold#tryRelease()} 负责 ——
 * "重复释放返回空"这条判断不能下沉到 SQL 里去（{@code WHERE state='HELD'}），
 * 否则同一件事就有了两个实现点，而它们对"重复释放"的答案会慢慢分岔。
 */
public class JdbcCouponHoldRepository implements CouponHoldRepository {

    private final JdbcUnitOfWork unitOfWork;
    private final String table;

    /** 整快照覆盖写（冲突则更新 amount_cents 与 state）。构造期按方言生成一次。 */
    private final String upsertSql;

    public JdbcCouponHoldRepository(JdbcUnitOfWork unitOfWork, String schema) {
        if (unitOfWork == null) {
            throw new IllegalArgumentException("unitOfWork must not be null");
        }
        this.unitOfWork = unitOfWork;
        this.table = schema + "." + TradeSchemaInitializer.TABLE_COUPON_HOLD;
        this.upsertSql = unitOfWork.dialect().insertOverwritingConflict(table, "order_id, amount_cents, state",
                "?, ?, ?", "order_id", List.of("amount_cents", "state"));
    }

    @Override
    public void save(CouponHold hold) {
        unitOfWork.withConnection(connection -> {
            try (PreparedStatement ps = connection.prepareStatement(upsertSql)) {
                ps.setString(1, hold.orderId());
                ps.setLong(2, hold.amountCents());
                ps.setString(3, hold.state().name());
                ps.executeUpdate();
            }
            return null;
        });
    }

    @Override
    public Optional<CouponHold> find(String orderId) {
        String sql = "SELECT order_id, amount_cents, state FROM " + table + " WHERE order_id = ?";
        return unitOfWork.withConnection(connection -> {
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                ps.setString(1, orderId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return Optional.<CouponHold>empty();
                    }
                    return Optional.of(new CouponHold(rs.getString("order_id"),
                            rs.getLong("amount_cents"),
                            CouponHold.State.valueOf(rs.getString("state"))));
                }
            }
        });
    }

    /** 还在占用中的条数（供排障端点；占用没还回去是资损，必须可查询）。 */
    public long heldCount() {
        return unitOfWork.withConnection(connection -> {
            try (PreparedStatement ps = connection.prepareStatement(
                    "SELECT count(*) FROM " + table + " WHERE state = ?")) {
                ps.setString(1, CouponHold.State.HELD.name());
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getLong(1);
                }
            }
        });
    }
}
