package com.tradehub.app.storage.jdbc;

import com.tradehub.domain.product.ProductCatalog;
import com.tradehub.domain.product.ProductDetail;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/**
 * 目录的 JDBC 实现（PG / MySQL 同一份 SQL）。
 *
 * <h2>为什么要显式 {@code ORDER BY sku_id}</h2>
 * 没有它，数据库返回的顺序在<b>任何一次更新之后都可能变</b>（PG 的堆表顺序、
 * MySQL 的聚簇索引 + 二级索引回表顺序都不是稳定契约）。而分页的语义完全建立在
 * "同一份数据、同一个顺序"上：顺序一变，第 1 页与第 2 页之间就会出现重复或空洞。
 * 这类 bug 在开发环境几乎看不见（数据少、顺序恰好稳定），一到真实数据量就出现。
 *
 * <h2>为什么不用 {@code SELECT *}</h2>
 * 表结构会演进（加个库存字段、加个上下架标记），而 {@code SELECT *} 会让
 * "新加的列"悄悄进入映射逻辑之外 —— 更糟的是它会掩盖"某个字段被删了"这件事，
 * 直到运行期 {@link ResultSet#getString} 抛"列不存在"。显式列名让这类变更在编译期不可能漏。
 *
 * <h2>COUNT 单独一条，不复用窗口函数</h2>
 * {@code COUNT(*) OVER ()} 看起来能一次查询同时拿到总数，但它要求数据库把整个结果集
 * 物化一遍才能算窗口值 —— 在"取前 20 条"这个最常见的场景下，代价是读取整张表。
 * 两条简单查询各自都能用索引，总代价反而低。
 */
public class JdbcProductCatalog implements ProductCatalog {

    private final JdbcUnitOfWork unitOfWork;
    private final String table;

    public JdbcProductCatalog(JdbcUnitOfWork unitOfWork, String schema) {
        if (unitOfWork == null) {
            throw new IllegalArgumentException("unitOfWork must not be null");
        }
        this.unitOfWork = unitOfWork;
        this.table = schema + "." + TradeSchemaInitializer.TABLE_PRODUCT;
    }

    @Override
    public Page page(int offset, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        int safeOffset = Math.max(0, offset);

        long total = unitOfWork.withConnection(connection -> {
            try (PreparedStatement ps = connection.prepareStatement("SELECT count(*) FROM " + table);
                 ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        });

        if (safeOffset >= total) {
            return new Page(List.of(), safeOffset, safeLimit, total);
        }

        String sql = "SELECT sku_id, title, price_cents, category_id, description, updated_at"
                + " FROM " + table + " ORDER BY sku_id LIMIT ? OFFSET ?";
        List<ProductDetail> items = unitOfWork.withConnection(connection -> {
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                ps.setInt(1, safeLimit);
                ps.setInt(2, safeOffset);
                try (ResultSet rs = ps.executeQuery()) {
                    List<ProductDetail> list = new ArrayList<>(safeLimit);
                    while (rs.next()) {
                        list.add(map(rs));
                    }
                    return list;
                }
            }
        });
        return new Page(items, safeOffset, safeLimit, total);
    }

    /** 非静态：它要用 {@link SqlTimes}，而那是按方言绑定的（与 {@code JdbcProductRepository#map} 同源）。 */
    private ProductDetail map(ResultSet rs) throws SQLException {
        return new ProductDetail(rs.getString("sku_id"),
                rs.getString("title"),
                rs.getLong("price_cents"),
                rs.getString("category_id"),
                rs.getString("description") == null ? "" : rs.getString("description"),
                unitOfWork.times().read(rs, "updated_at"));
    }
}
