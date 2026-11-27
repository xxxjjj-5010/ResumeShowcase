package com.tradehub.domain.stock;

import com.tradehub.domain.stock.StockDomainService.SkuStock;

import java.util.Optional;

/**
 * 库存仓储（窄端口）。
 *
 * <h2>它读写的是"整张快照"，不是"一个数字"</h2>
 * 接口刻意收 {@link SkuStock}（total + reserved 两个量）而不是 {@code int}，
 * 因为库存的并发正确性依赖"我读到的是哪一份快照"这个事实：
 * <pre>
 *   load(sku) -> 内存里做规则判定 -> save(新快照)
 *                                  ↑
 *   这两步之间被别人插一脚，就会超卖
 * </pre>
 * 真实实现必须把"判定 + 写入"压成一条带条件的 SQL
 * （见 {@link StockDomainService#reserve} 注释里的 {@code AND reserved + ? <= total}），
 * 并把 {@code affectedRows == 0} 当作"快照已过期、请重新读"。
 *
 * <p>端口只表达"读快照 / 写快照"这一层，是因为领域规则必须能在没有数据库的情况下被验证；
 * 并发语义由实现负责，而它的正确性由真 PG 上的并发压测负责（见联调报告）。
 */
public interface StockRepository {

    /** 读取库存快照；SKU 不存在时返回空。 */
    Optional<SkuStock> find(String skuId);

    /**
     * <b>事务内的加锁读</b>：读到之后，这一行在事务提交前不会被别人改动。
     *
     * <h2>它为什么必须进端口，而不能靠"实现自觉"</h2>
     * "读快照 → 判定 → 写回"这条链路要正确，唯一的条件是<b>这三次操作被同一把锁保护</b>。
     * 而锁是<b>由读操作获得的</b>：先读再写等于没锁。所以"这次读要不要加锁"这件事
     * 必须在<b>调用点</b>被表达出来，不能藏在实现里 ——
     * 藏起来之后会出现一个很难查的现象：同一个 {@code find} 在有事务时加锁、无事务时不加锁，
     * 于是"我明明在事务里"变成了一句需要读实现才能确认的话。
     *
     * <p>用<b>独立方法名</b>而不是给 {@link #find} 加个布尔参数，是因为加锁读与普通读
     * 是两种不同的意图，调用点应该一眼看出自己用的是哪种（{@code findForUpdate} 这个名字
     * 直接把 SQL 里的 {@code FOR UPDATE} 搬到 Java 里，不需要额外记忆）。
     *
     * <h2>默认实现直接委托给 {@link #find}</h2>
     * 内存实现没有行锁可加，也<b>没有事务可言</b>（{@code atomic()==false}）——
     * 而这条路径只会在 {@code atomic()==true} 时被走到（见下单执行器的分派）。
     * 所以默认委托不是"降级实现"，而是"这个装配下不存在这个需求"。
     *
     * @see com.tradehub.domain.tx.UnitOfWork#atomic()
     */
    default Optional<SkuStock> findForUpdate(String skuId) {
        return find(skuId);
    }

    /** 覆盖写入库存快照。 */
    void save(SkuStock stock);
}
