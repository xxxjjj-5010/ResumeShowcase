package com.tradehub.app.product;

import com.tradehub.domain.product.ProductCatalog;
import com.tradehub.domain.product.ProductDetail;

import java.util.Comparator;
import java.util.List;

/**
 * 目录的内存实现：把仓储里的全量快照排序后切页。
 *
 * <h2>为什么在内存里排序，而不是沿用插入顺序</h2>
 * 分页的稳定性完全依赖"顺序"。{@code ConcurrentHashMap.values()} 的迭代顺序
 * 在容量变化时会变，于是一次下单（触发 rehash）就能让第 2 页的商品跳到第 3 页 ——
 * 用户翻页时会看到重复或漏掉的商品，而这件事在测试里几乎不可能复现（要恰好跨过扩容阈值）。
 * 按 SKU 升序排是<b>唯一与数据本身有关</b>的稳定顺序，而 SKU 是全站唯一且不可变的。
 *
 * <h2>为什么用 {@code snapshot()} 而不是在端口上加"列全表"</h2>
 * 那是内存实现特有的便利方法，不在 {@link com.tradehub.domain.product.ProductRepository} 里
 * （见其类注释）。本类属于装配层，知道"当前用的是内存仓储"是合理的；
 * 而让业务端口去承担一个只有演示环境才成立的能力，则不合理。
 */
public class InMemoryProductCatalog implements ProductCatalog {

    private final List<ProductDetail> ordered;

    public InMemoryProductCatalog(List<ProductDetail> all) {
        // 构造期排一次序：目录在内存装配下是只读的（商品在启动时一次性播种），
        // 每次请求重排 200 条纯属浪费。若将来支持动态上下架，这里要改成每次排。
        this.ordered = (all == null ? List.<ProductDetail>of() : all).stream()
                .sorted(Comparator.comparing(ProductDetail::skuId))
                .toList();
    }

    @Override
    public Page page(int offset, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        int safeOffset = Math.max(0, offset);
        if (safeOffset >= ordered.size()) {
            // 空页是正常结果（前端翻过头了），不抛异常、也不返回 null。
            return new Page(List.of(), safeOffset, safeLimit, ordered.size());
        }
        int to = Math.min(ordered.size(), safeOffset + safeLimit);
        return new Page(ordered.subList(safeOffset, to), safeOffset, safeLimit, ordered.size());
    }
}
