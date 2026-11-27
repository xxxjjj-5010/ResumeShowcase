package com.tradehub.app.storage.jdbc;

import com.tradehub.domain.product.ProductDetail;
import com.tradehub.domain.product.ProductRepository;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;

/**
 * 商品仓储的 JDBC 实现（PG / MySQL 两种方言同一份代码，#25-9）。
 *
 * <h2>它刻意是"最朴素的一条查询"，因为这条路径要被缓存优化</h2>
 * {@link #findBySkuId} 就是一句主键等值查询，没有任何花活。这一点是刻意的：
 * 压测要回答的问题是"多级缓存把这条查询挡掉了多少"，所以回源这一侧必须干净 ——
 * 一旦它自己带了缓存、批量、连接复用之类的东西，量出来的降幅就分不清是谁的功劳。
 * 把优化全部放在装饰器里（见 {@code CachingProductRepository}），
 * 这一侧就成为一个可被信任的基准。
 *
 * <h2>路径参数走 {@code PreparedStatement} 而不是拼字符串</h2>
 * {@code skuId} 直接来自 HTTP 路径变量。表名是配置项、必须白名单（见
 * {@code TradeStorageProperties}）；值一律绑定，两者不能混为一谈。
 *
 * <h2>★ 这张表是 MySQL 那个"大小写"差异最容易咬人的地方</h2>
 * 商品 SKU 全是<b>大写</b>（{@code SKU-P0000}），而 MySQL 建表时的默认排序规则
 * （{@code utf8mb4_0900_ai_ci}）大小写不敏感 —— 于是 {@code WHERE sku_id = 'sku-p0000'}
 * 会命中。PG 侧是查不到。这个差异不会报错，只会让"不存在的 SKU"在一种库上变成"存在的"，
 * 所以它是在<b>建表</b>那里消掉的（{@link SqlDialect#tableSuffix()} 把排序规则钉成
 * {@code utf8mb4_bin}），而不是在这里加一层 {@code LOWER()}。
 */
public class JdbcProductRepository implements ProductRepository {

    private final JdbcUnitOfWork unitOfWork;
    private final String table;

    /** 只在不存在时插入（冲突则什么都不做）。构造期按方言生成一次。 */
    private final String insertIfAbsentSql;

    public JdbcProductRepository(JdbcUnitOfWork unitOfWork, String schema) {
        if (unitOfWork == null) {
            throw new IllegalArgumentException("unitOfWork must not be null");
        }
        this.unitOfWork = unitOfWork;
        this.table = schema + "." + TradeSchemaInitializer.TABLE_PRODUCT;
        this.insertIfAbsentSql = unitOfWork.dialect().insertIgnoringAnyConflict(table,
                "sku_id, title, price_cents, category_id, description, updated_at", "?, ?, ?, ?, ?, ?");
    }

    @Override
    public Optional<ProductDetail> findBySkuId(String skuId) {
        String sql = "SELECT sku_id, title, price_cents, category_id, description, updated_at"
                + " FROM " + table + " WHERE sku_id = ?";
        return unitOfWork.withConnection(connection -> {
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                ps.setString(1, skuId);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? Optional.of(map(rs)) : Optional.<ProductDetail>empty();
                }
            }
        });
    }

    @Override
    public long count() {
        return unitOfWork.withConnection(connection -> {
            try (PreparedStatement ps = connection.prepareStatement("SELECT count(*) FROM " + table);
                 ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        });
    }

    /**
     * 写入一个商品，<b>已存在则什么都不做</b>。
     *
     * <p>与内存实现里"构造期覆盖写"刻意不同：这个应用会被重启很多次
     * （探针要重启验证持久化、滚动发布要重起、压测要跑好几轮）。
     * 若种子是覆盖写，那么每次重启都会把商品表重置 ——
     * 而"缓存命中率突然变了"这件事会因此有一个谁都想不到的原因。
     *
     * @return 是否真的插入了（false = 该 SKU 早已存在，本次什么都没做）
     */
    public boolean seedIfAbsent(ProductDetail detail) {
        return unitOfWork.withConnection(connection -> {
            try (PreparedStatement ps = connection.prepareStatement(insertIfAbsentSql)) {
                ps.setString(1, detail.skuId());
                ps.setString(2, detail.title());
                ps.setLong(3, detail.priceCents());
                ps.setString(4, detail.categoryId());
                ps.setString(5, detail.description());
                unitOfWork.times().bind(ps, 6, detail.updatedAt());
                return ps.executeUpdate() > 0;
            }
        });
    }

    /** 非静态：它要用 {@link SqlTimes}，而那是按方言绑定的（见该类注释）。 */
    private ProductDetail map(ResultSet rs) throws SQLException {
        return new ProductDetail(rs.getString("sku_id"),
                rs.getString("title"),
                rs.getLong("price_cents"),
                rs.getString("category_id"),
                rs.getString("description") == null ? "" : rs.getString("description"),
                unitOfWork.times().read(rs, "updated_at"));
    }
}
