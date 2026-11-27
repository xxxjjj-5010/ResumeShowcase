package com.tradehub.domain.product;

import com.tradehub.domain.cache.CacheStats;

import java.time.Duration;
import java.util.Optional;

/**
 * L2 —— 跨实例共享缓存（窄端口）。真实现是 Redis，替身是进程内的带 TTL 表。
 *
 * <h2>{@code put} 带 TTL 参数，而不是实现里读配置</h2>
 * 因为有两个 TTL 语义完全不同的场景要写同一张表：
 * <pre>
 *   命中真实商品  → 正常 TTL（可能加抖动，防雪崩）
 *   确认不存在    → 短 TTL（空值缓存，防穿透；长了会把"刚上架"判成不存在）
 * </pre>
 * 若把 TTL 藏在实现内部，这第二种就只能靠"实现里再读一个配置项"表达，
 * 于是"写一条空值"这件事在调用点看不出来，而它恰恰是最容易写错的一条。
 *
 * <h2>过期的条目必须表现为"未命中"，而不是"返回旧值"</h2>
 * 与 L1 相反（见 {@link ProductLocalCache}）。L2 是多实例共享的：在这里返回旧值，
 * 等于让所有实例一起长期看到一个过期快照，而"它到底过期多久了"没有任何人能回答。
 * L2 的新鲜度只有一个旋钮 —— 物理 TTL。
 */
public interface ProductRemoteCache {

    /** 读一条；已过期视为未命中。条目上的 {@code logicalExpireAtMillis} 一律是 NO_LOGICAL_EXPIRY。 */
    Optional<ProductCacheEntry> get(String skuId);

    /** 写入一条并指定 TTL（见类注释里两种 TTL 的区别）。 */
    void put(String skuId, ProductCacheEntry entry, Duration ttl);

    /** 失效一条。 */
    void invalidate(String skuId);

    /** 命中/未命中/错误计数。{@code errors} 不为 0 表示 Redis 侧有问题（此时读路径会退化成直连 DB）。 */
    CacheStats stats();
}
