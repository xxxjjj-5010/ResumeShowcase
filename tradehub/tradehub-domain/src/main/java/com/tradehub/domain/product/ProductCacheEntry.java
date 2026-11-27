package com.tradehub.domain.product;

/**
 * 缓存里的一条商品记录。
 *
 * <h2>三个字段各回答一个问题，缺一个就会有一类故障说不清</h2>
 * <pre>
 *   value                 是谁   —— null 表示"已确认不存在"（空值缓存，防穿透）
 *   logicalExpireAtMillis 还能用多久 —— L1（本地热点缓存）的逻辑过期时刻
 *   writtenAtMillis       这一版是什么时候写进去的 —— "L2 里的是不是比我手里这份新"
 * </pre>
 *
 * <h2>为什么是"空值缓存"而不是"查不到就不缓存"</h2>
 * 不缓存空结果时，一个不存在的 SKU 会被每一个请求原样打到数据库上 —— 这就是穿透：
 * 攻击者用一个不存在的 ID 就能把缓存整体绕开，缓存越厚越没用。
 * 把"确认不存在"也当成一条缓存记录，穿透就退化成一次普通的缓存命中。
 * 代价是"商品刚上架但在空值 TTL 内"会被误判为不存在，所以空值必须用<b>更短的 TTL</b>
 * （见 {@code CacheProperties.l2NegativeTtl()}），而不是复用正常 TTL。
 *
 * <h2>为什么 {@code logicalExpireAtMillis} 对 L2 没有意义</h2>
 * 逻辑过期是 <b>L1 的抗热点击穿策略</b>：过了逻辑过期时刻，L1 <b>仍然返回旧值</b>，
 * 只触发一次异步刷新。它换来的东西很具体 —— 热点 key 到期的瞬间，
 * 一千个并发请求不会同时转向数据库，而是同时拿到一份"稍微旧一点但肯定有"的答案。
 *
 * <p>L2 不做这件事：它是共享的、物理 TTL 由 Redis / 进程内表自己管，
 * 而"返回过期数据"这个让步在多实例共享层上含义完全不同（谁会看到旧值、看多久，都说不清）。
 * 所以 L2 读写一律用 {@link #NO_LOGICAL_EXPIRY}，由 L1 在回填时<b>按自己的 TTL 重算</b>。
 * 这不是细节：直接把 L2 的条目原样塞进 L1，会让 L1 永不逻辑过期，
 * 于是"热点隔离"这件事在小流量下看起来完全正常、一到大促就失效。
 */
public record ProductCacheEntry(ProductDetail value, long logicalExpireAtMillis, long writtenAtMillis) {

    /** 永不逻辑过期。L2 的条目一律用它（见类注释）。 */
    public static final long NO_LOGICAL_EXPIRY = Long.MAX_VALUE;

    public ProductCacheEntry {
        if (logicalExpireAtMillis <= 0) {
            throw new IllegalArgumentException("logicalExpireAtMillis 必须为正（用 NO_LOGICAL_EXPIRY 表示不判）");
        }
        if (writtenAtMillis < 0) {
            throw new IllegalArgumentException("writtenAtMillis 不能为负");
        }
    }

    /** 命中一条真实商品，并指定它的逻辑过期时刻。 */
    public static ProductCacheEntry of(ProductDetail value, long logicalExpireAtMillis, long writtenAtMillis) {
        if (value == null) {
            throw new IllegalArgumentException("value 为 null 时请用 absent()：两者的语义不同");
        }
        return new ProductCacheEntry(value, logicalExpireAtMillis, writtenAtMillis);
    }

    /** L2 里的真实商品：不参与逻辑过期。 */
    public static ProductCacheEntry unexpiring(ProductDetail value, long writtenAtMillis) {
        return of(value, NO_LOGICAL_EXPIRY, writtenAtMillis);
    }

    /** 一条"已确认不存在"的空值记录（防穿透）。 */
    public static ProductCacheEntry absent(long logicalExpireAtMillis, long writtenAtMillis) {
        return new ProductCacheEntry(null, logicalExpireAtMillis, writtenAtMillis);
    }

    /** L2 里的空值记录：不参与逻辑过期。 */
    public static ProductCacheEntry absentUnexpiring(long writtenAtMillis) {
        return new ProductCacheEntry(null, NO_LOGICAL_EXPIRY, writtenAtMillis);
    }

    /** 空值缓存命中（"这个 SKU 确实不存在"），与"没缓存"必须能分辨。 */
    public boolean absent() {
        return value == null;
    }

    /** 到逻辑过期时刻了没有。过期的条目<b>仍然可用</b>（返回旧值 + 异步刷新）。 */
    public boolean logicallyExpiredAt(long nowMillis) {
        return nowMillis >= logicalExpireAtMillis;
    }

    /** L1 回填：按 L1 自己的逻辑 TTL 重算过期时刻，但保留来源的写入时间。 */
    public ProductCacheEntry receivedByLocalAt(long receivedAtMillis, long logicalTtlMillis) {
        return new ProductCacheEntry(value,
                ProductCacheEntry.saturatedAdd(receivedAtMillis, logicalTtlMillis),
                writtenAtMillis);
    }

    /** 防溢出：{@code now + ttl} 溢出成负数会让"永不逻辑过期"变成"立刻过期"，正好反了。 */
    private static long saturatedAdd(long base, long delta) {
        long sum = base + delta;
        return sum < 0 ? NO_LOGICAL_EXPIRY : sum;
    }
}
