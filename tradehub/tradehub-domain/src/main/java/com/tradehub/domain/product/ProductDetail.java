package com.tradehub.domain.product;

import java.time.Instant;

/**
 * 商品详情（不可变快照）。
 *
 * <h2>为什么缓存挂在这条读路径上，而不是挂在库存上</h2>
 * 库存是<b>写多读多</b>的资源：下单要读它、判定、写回，而"读到的是哪一份快照"决定会不会超卖
 * （见 {@code StockRepository}）。给库存加缓存等于给超卖开后门 —— 缓存的一致性窗口
 * 与库存的正确性要求直接冲突。
 *
 * <p>商品详情相反：它是<b>读极多、写极少</b>的目录数据（一次上架、千万次浏览）。
 * 这正是缓存的适用面 —— 数据在时间上几乎不变，而访问在空间上高度集中（头部 SKU 吃掉大部分流量）。
 * 所以本工程的"多级缓存与热点隔离"落在这一条读路径上，
 * 而不是落在下单链路上；下单链路的性能问题由{@code SELECT FOR UPDATE} 的行锁语义回答，
 * 那是一个<b>正确性</b>问题，不该用缓存去糊。
 *
 * <h2>为什么 {@code description} 允许空串但 {@code updatedAt} 必须在</h2>
 * 描述可以为空（很多 SKU 就是没写），但"这份数据是什么时候变的"不能为空：
 * 缓存回填、逻辑过期、排障时"我看到的是哪一版"全都依赖它。
 * 一个缺了时间戳的目录快照，在缓存问题里等于没有证据。
 */
public record ProductDetail(String skuId,
                            String title,
                            long priceCents,
                            String categoryId,
                            String description,
                            Instant updatedAt) {

    public ProductDetail {
        if (skuId == null || skuId.isBlank()) {
            throw new IllegalArgumentException("skuId must not be blank");
        }
        if (title == null || title.isBlank()) {
            throw new IllegalArgumentException("title must not be blank");
        }
        if (priceCents < 0) {
            throw new IllegalArgumentException("priceCents 不能为负，实际 " + priceCents);
        }
        if (categoryId == null || categoryId.isBlank()) {
            throw new IllegalArgumentException("categoryId must not be blank");
        }
        if (description == null) {
            throw new IllegalArgumentException("description must not be null（允许空串，但不允许缺失）");
        }
        if (updatedAt == null) {
            throw new IllegalArgumentException("updatedAt must not be null");
        }
    }
}
