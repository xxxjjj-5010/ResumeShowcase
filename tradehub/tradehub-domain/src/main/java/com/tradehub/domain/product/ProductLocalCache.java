package com.tradehub.domain.product;

import com.tradehub.domain.cache.CacheStats;

import java.util.Optional;

/**
 * L1 —— 进程内本地缓存（窄端口）。
 *
 * <h2>为什么必须是端口，而不是"直接用 Caffeine"</h2>
 * 因为"缓存这一层参不参与"必须能在一处被换掉。直接依赖 Caffeine 的类型之后，
 * 单测里就没有办法构造"一个已经逻辑过期、但还没被物理淘汰"的条目 ——
 * 而<b>那正是热点隔离唯一要处理的状态</b>。有了端口，测试可以塞一个自己造的条目进去，
 * 不必靠 {@code Thread.sleep(逻辑TTL)} 这种慢且不稳的写法。
 *
 * <h2>它与 L2 的分工</h2>
 * <pre>
 *   L1（这里）  进程内、每实例一份、可返回逻辑过期后的旧值 —— 抗<b>热点</b>（本地命中不碰网络）
 *   L2         共享、跨实例一致、物理 TTL 说话      —— 抗<b>回源</b>（多实例只穿透一次）
 * </pre>
 * 所以 L1 的命中率高不代表整个缓存有效：多实例下每个实例各存一份，
 * 单实例命中率会随着实例数上升而下降。这不是缺陷，是本地缓存的固有形状。
 */
public interface ProductLocalCache {

    /**
     * 读一条。
     *
     * <p>⚠️ 返回的条目<b>可能是逻辑过期的</b>：读取方要自己判
     * {@link ProductCacheEntry#logicallyExpiredAt(long)}，过期时先返回旧值再异步刷新。
     * 端口刻意<b>不</b>在这里偷偷过滤掉过期条目 —— 过滤掉的后果是"过期就等于未命中"，
     * 于是逻辑过期整套机制静默退化成普通 TTL，而现象只在热点 key 到期的毫秒级窗口里出现，
     * 平时完全看不出来。
     */
    Optional<ProductCacheEntry> get(String skuId);

    /**
     * 读一条，但<b>不算作一次"面向调用方的读取"</b>。
     *
     * <h2>为什么非要有第二个读方法</h2>
     * 因为"这一层交出了一条旧值"这句话，只有<b>调用方</b>才知道成立不成立。
     * 异步刷新线程也会读 L1（它要判断"别人是否已经把它刷好了"），
     * 但那次读<b>没有把任何数据交给任何人</b> —— 它只是一次内部探针。
     * 如果它走 {@link #get}，实现里的 {@code staleServed} 就会把探针也算进去，
     * 于是那个数不再是"有多少次响应是旧的"，而变成"这一层被读到了几次旧条目"——
     * 一个<b>看起来仍然合理、但回答不了它原本要回答的问题</b>的数字。
     * 排障时最贵的不是没有指标，而是一个会引导人做出错误结论的指标。
     *
     * <h2>为什么是 {@code default} 方法而不是抽象方法</h2>
     * 新增一个抽象方法会让所有既有实现当场编译失败 —— 而它们里的每一个都是对的
     * （它们的 {@code get} 也就是最朴素的读）。给一个"与 get 同义"的默认实现，
     * 让"需要区分"的实现（{@code CaffeineProductCache}）自己覆盖即可。
     */
    default Optional<ProductCacheEntry> peek(String skuId) {
        return get(skuId);
    }

    /** 写入一条（真实商品或空值记录）。 */
    void put(String skuId, ProductCacheEntry entry);

    /** 失效一条。商品信息变更时必须调用它 —— 否则改动要等到 TTL 到期才被看见。 */
    void invalidate(String skuId);

    /** 命中/未命中/淘汰等计数，供自检端点判读。 */
    CacheStats stats();
}
