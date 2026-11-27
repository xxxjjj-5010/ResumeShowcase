package com.tradehub.app.storage;

import com.tradehub.domain.stock.StockDomainService.SkuStock;
import com.tradehub.domain.stock.StockRepository;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 库存仓储的内存实现（默认装配）。
 *
 * <h2>为什么 {@code save} 是"覆盖写"而不是"加减"</h2>
 * 因为领域层算出来的 {@link SkuStock} 已经是<b>最终快照</b>：
 * <pre>
 *   SkuStock after = StockDomainService.reserve(before, qty) 的结果
 *   save(after)
 * </pre>
 * 如果这里设计成 {@code increaseReserved(skuId, qty)}，那么"预扣多少"这个规则就
 * 从领域层漏到了仓储层，库存规则就有了两个实现点 —— 而超卖几乎总是这么来的。
 *
 * <p>{@code save} 用 {@code put} 而不是 {@code putIfAbsent}：库存是"持续被更新的记录"，
 * 与订单的"一次性插入"语义不同。SKU 不存在时 {@code save} 会先初始化再写入，
 * 这样种子数据不需要在构造期预置全部 SKU。
 */
public class InMemoryStockRepository implements StockRepository {

    private final Map<String, SkuStock> bySku = new ConcurrentHashMap<>();

    /** 预置/重置某个 SKU 的库存（供初始化与测试使用）。 */
    public void seed(String skuId, int total, int reserved) {
        bySku.put(skuId, new SkuStock(skuId, total, reserved));
    }

    @Override
    public Optional<SkuStock> find(String skuId) {
        return Optional.ofNullable(bySku.get(skuId));
    }

    @Override
    public void save(SkuStock stock) {
        bySku.put(stock.skuId(), stock);
    }

    /** 全量快照，仅供观测接口与测试断言使用。 */
    public List<SkuStock> snapshot() {
        return bySku.values().stream().sorted((a, b) -> a.skuId().compareTo(b.skuId())).toList();
    }
}
