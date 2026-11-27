package com.tradehub.app.storage;

import com.tradehub.domain.product.ProductDetail;
import com.tradehub.domain.product.ProductRepository;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 商品仓储的内存实现。
 *
 * <h2>它是"没有数据库也能把读路径验完"的落点</h2>
 * 多级缓存的每一件行为（命中、回填、逻辑过期、单飞、空值缓存）都与"数据存在哪里"无关，
 * 所以它们都能在内存装配下被钉死（见 {@code CachingProductRepositoryTest}）。
 * 真库上多出来的东西只有一件：回源那次查询真的走了一次网络 —— 而那件事由
 * {@code PgStorageIntegrationTest} 与压测负责，不需要混进缓存逻辑的测试里。
 *
 * <h2>种子为什么是"覆盖写"（与库存的内存实现一致、与真库相反）</h2>
 * 内存表每次启动都是空的，覆盖写没有副作用；而真库上覆盖写会把每次重启
 * 变成一次数据重置（见 {@code JdbcProductRepository#seedIfAbsent}）。
 * 同一份配置在两种装配下语义不同，而这件事必须是刻意的。
 */
public class InMemoryProductRepository implements ProductRepository {

    private final ConcurrentHashMap<String, ProductDetail> bySku = new ConcurrentHashMap<>();

    /** 预置/覆盖一个商品。 */
    public void seed(ProductDetail detail) {
        bySku.put(detail.skuId(), detail);
    }

    /**
     * 列出全部商品。
     *
     * <p>便利方法，<b>不在端口里</b> —— 端口是业务契约，"把全表倒出来"不是。
     * 诊断端点用 {@code instanceof} 探测这个能力，与其它内存仓储的 {@code snapshot()} 同一写法。
     */
    public List<ProductDetail> snapshot() {
        return List.copyOf(bySku.values());
    }

    @Override
    public Optional<ProductDetail> findBySkuId(String skuId) {
        return Optional.ofNullable(bySku.get(skuId));
    }

    @Override
    public long count() {
        return bySku.size();
    }
}
