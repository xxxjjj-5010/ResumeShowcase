package com.tradehub.domain.product;

import java.util.Optional;

/**
 * 商品详情仓储（窄端口）。
 *
 * <h2>端口上为什么只有"按 SKU 查一条"和"数一下总数"</h2>
 * 这与 {@code StockRepository} 的取舍理由相同：端口是业务契约，不是存储能力清单。
 * 而这里还有一条更强的理由 —— <b>缓存是一个装饰器</b>：
 * 多级缓存实现 {@link ProductRepository} 并包住真实现（见 {@code CachingProductRepository}），
 * 于是"读路径有没有缓存"对调用方完全不可见。
 *
 * <p>这个形状是刻意的：如果缓存写成服务里的 {@code if (cache.contains(...))}，
 * 那么"缓存开着"和"缓存关着"会变成两段不同的代码，A/B 对照实验就不再是"同一个程序换一个开关"，
 * 而是"两个程序"。而后者量出来的差值里混着代码路径差异，说不清是缓存的功劳。
 *
 * <p>端口上没有"列全表"：那不是一个可用的业务动作（商品表会长到几十万行），
 * 诊断需要的是"表里有没有东西"（{@link #count()}），明细请在库里按条件查。
 * 内存实现额外提供 {@code snapshot()} 作为便利方法，但它不在端口里。
 */
public interface ProductRepository {

    /** 按 SKU 读取商品详情；SKU 不存在时返回空。 */
    Optional<ProductDetail> findBySkuId(String skuId);

    /**
     * 商品总数。
     *
     * <p>唯一读者是自检端点（"表里到底有没有东西"）。它<b>不走缓存</b>：
     * 一个会被缓存的计数在排障时是最坏的东西 —— 你问"库里有多少条"，它回答的是
     * "缓存里记着多少条"，而你想知道的恰恰是"缓存有没有骗我"。
     */
    long count();
}
