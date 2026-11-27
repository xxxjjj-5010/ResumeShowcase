package com.tradehub.app.cache;

import com.tradehub.domain.cache.DistributedLock;
import com.tradehub.domain.product.ProductCacheEntry;
import com.tradehub.domain.product.ProductDetail;
import com.tradehub.domain.product.ProductLocalCache;
import com.tradehub.domain.product.ProductRemoteCache;
import com.tradehub.domain.product.ProductRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.LongAdder;
import java.util.random.RandomGenerator;

/**
 * 多级缓存的<b>装饰器</b>：{@code CachingProductRepository implements ProductRepository}。
 *
 * <h2>为什么是装饰器，而不是服务里的 {@code if (cache != null)}</h2>
 * 这是整个设计里最要紧的一个选择。做成装饰器之后：
 * <pre>
 *   读路径的代码                    一行都不用改（Controller 注入的还是 ProductRepository）
 *   "缓存开" vs "缓存关"            = 容器里注册的是装饰器 / 是裸仓储 —— 不是两段代码
 *   于是 A/B 对照实验量出来的差值   只可能来自缓存本身，不可能来自代码路径差异
 * </pre>
 * 反过来（在服务里写 if）会让"关掉缓存"变成"走另一条代码分支"，
 * 而那条分支没人天天跑 —— 它迟早会与缓存分支行为漂移，于是压测量出来的
 * "DB QPS 降幅"里混着两条路径的差异，说不清是谁的功劳。
 *
 * <h2>完整的读取顺序，以及每一步"为什么是这个顺序"</h2>
 * <pre>
 *   1. L1（本地）命中且未逻辑过期   → 直接返回，不碰网络          抗热点：本地命中零往返
 *   1'. L1 命中但逻辑过期          → 返回旧值 + 异步刷新          抗击穿：过期瞬间不打数据库
 *   2. L2（共享）命中              → 回填 L1 后返回               抗回源：多实例只穿透一次
 *   3. 都没命中                    → 拿单飞锁，回源并回填两级      抗并发：N 个并发压成 1 次查询
 * </pre>
 * 第 1' 步是这套设计里唯一"返回了可能过期的数据"的地方，也是它换来抗击穿能力的代价。
 * 所以它必须<b>只作用在 L1</b>：L1 的过期窗口是秒级、每个实例独立；
 * 放到 L2 就变成了"所有实例一起看几十分钟前的数据"（见 {@link ProductCacheEntry}）。
 *
 * <h2>空值缓存（防穿透）与 TTL 抖动（防雪崩）也在这里</h2>
 * 两者都很短，但性质不同：
 * <pre>
 *   空值缓存  DB 说"不存在"，也把这个结论缓存下来（短 TTL）—— 否则不存在的 SKU 会次次打到库里
 *   TTL 抖动  回填 L2 时给 TTL 加一个随机量          —— 否则同一批数据会同时到期、集体回源
 * </pre>
 *
 * <h2>降级策略：任何一层出问题都必须退化成"直接回源"，而不是报错</h2>
 * 锁拿不到、Redis 报错、异步刷新失败 —— 全部只影响"优化有没有生效"，
 * 不影响"能不能读到数据"。这与下单链路的失败策略正好相反（那里宁可不成交也不能脏写），
 * 因为读路径与写路径对"错的代价"的定义本来就不同。
 *
 * <h2>⚠️ 计数器记的是"缓存层自己干了什么"，不是"接口收到了多少请求"</h2>
 * 所以这里的 {@code dbLoads} 是<b>缓存回源的次数</b>，而不是数据库真实承受的查询数 ——
 * 并发回源降级（没拿到锁时）与"L2 命中"都会影响两者的关系。
 * 报数时以数据库侧的统计为准，用这里的数字去<b>解释</b>它，
 * 而不是反过来用接口 QPS 去推算数据库 QPS（那正是"测量装置骗人"的经典形态）。
 */
public class CachingProductRepository implements ProductRepository {

    private static final Logger log = LoggerFactory.getLogger(CachingProductRepository.class);

    private static final String LOCK_PREFIX = "lock:product:";

    private final ProductRepository delegate;
    private final ProductLocalCache local;
    private final ProductRemoteCache remote;
    private final DistributedLock lock;
    private final CacheProperties properties;
    private final Clock clock;
    private final ExecutorService refreshExecutor;

    /** 抖动来源。注入而不是直接 {@code ThreadLocalRandom}：单测要能把 TTL 钉成等式。 */
    private final RandomGenerator random;

    private final LongAdder dbLoads = new LongAdder();
    private final LongAdder dbLoadsWithoutLock = new LongAdder();
    private final LongAdder lockAcquired = new LongAdder();
    private final LongAdder lockMissed = new LongAdder();
    private final LongAdder asyncRefreshes = new LongAdder();
    private final LongAdder asyncRefreshSkipped = new LongAdder();
    private final LongAdder asyncRefreshFailures = new LongAdder();

    public CachingProductRepository(ProductRepository delegate,
                                    ProductLocalCache local,
                                    ProductRemoteCache remote,
                                    DistributedLock lock,
                                    CacheProperties properties,
                                    Clock clock,
                                    ExecutorService refreshExecutor,
                                    RandomGenerator random) {
        this.delegate = java.util.Objects.requireNonNull(delegate, "delegate");
        this.local = java.util.Objects.requireNonNull(local, "local");
        this.remote = java.util.Objects.requireNonNull(remote, "remote");
        this.lock = java.util.Objects.requireNonNull(lock, "lock");
        this.properties = java.util.Objects.requireNonNull(properties, "properties");
        this.clock = java.util.Objects.requireNonNull(clock, "clock");
        this.refreshExecutor = java.util.Objects.requireNonNull(refreshExecutor, "refreshExecutor");
        this.random = java.util.Objects.requireNonNull(random, "random");
    }

    @Override
    public Optional<ProductDetail> findBySkuId(String skuId) {
        if (skuId == null || skuId.isBlank()) {
            throw new IllegalArgumentException("skuId must not be blank");
        }
        long now = clock.millis();

        // ---- 1 / 1'：本地缓存 ----
        Optional<ProductCacheEntry> fromLocal = safeLocalGet(skuId);
        if (fromLocal.isPresent()) {
            ProductCacheEntry entry = fromLocal.get();
            if (entry.logicallyExpiredAt(now)) {
                scheduleRefresh(skuId, entry.writtenAtMillis());
            }
            return valueOf(entry);
        }

        // ---- 2：共享缓存 ----
        Optional<ProductCacheEntry> fromRemote = safeRemoteGet(skuId);
        if (fromRemote.isPresent()) {
            fillLocal(skuId, fromRemote.get(), now);
            return valueOf(fromRemote.get());
        }

        // ---- 3：回源（单飞）----
        return loadThroughSingleFlight(skuId);
    }

    /**
     * 计数<b>不走缓存</b>。
     *
     * <p>一个会被缓存的计数在排障时是最坏的东西：你问"库里有多少条"，它回答的是
     * "缓存里记着多少条"，而你想知道的恰恰是"缓存有没有骗我"。
     */
    @Override
    public long count() {
        return delegate.count();
    }

    // ------------------------------------------------------------------
    // 回源
    // ------------------------------------------------------------------

    private Optional<ProductDetail> loadThroughSingleFlight(String skuId) {
        String key = LOCK_PREFIX + skuId;
        boolean acquired;
        try {
            acquired = lock.tryLock(key, properties.singleFlightWait());
        } catch (RuntimeException e) {
            // 锁本身不可用（Redis 挂了）。退化成不加锁回源 —— 见类注释的降级策略。
            log.warn("单飞取锁失败，本次退化为直接回源：sku={} err={}", skuId, e.toString());
            acquired = false;
        }

        if (acquired) {
            lockAcquired.increment();
            try {
                // 双检 L2：等锁的这段时间里，持锁者可能已经回填好了。
                // 少了这一句，N 个并发会变成"N 次串行的数据库查询" ——
                // 单飞就成了"排队",而不是"合并"。
                Optional<ProductCacheEntry> second = safeRemoteGet(skuId);
                if (second.isPresent()) {
                    fillLocal(skuId, second.get(), clock.millis());
                    return valueOf(second.get());
                }
                return loadFromDbAndFill(skuId);
            } finally {
                releaseQuietly(key, skuId);
            }
        }

        lockMissed.increment();
        sleepQuietly(properties.singleFlightRetryBackoff());
        Optional<ProductCacheEntry> late = safeRemoteGet(skuId);
        if (late.isPresent()) {
            fillLocal(skuId, late.get(), clock.millis());
            return valueOf(late.get());
        }
        // 持锁者还没填上（或它失败了）。继续等就是把"一次慢回源"放大成"一串排队"，
        // 而用户等的是响应 —— 所以这里直接回源：单飞的目标是把并发回源压小，不是让它等死。
        dbLoadsWithoutLock.increment();
        return delegate.findBySkuId(skuId);
    }

    /** 回源并回填两级缓存。空值也回填（防穿透），用更短的 TTL。 */
    private Optional<ProductDetail> loadFromDbAndFill(String skuId) {
        dbLoads.increment();
        Optional<ProductDetail> fromDb = delegate.findBySkuId(skuId);
        long writtenAt = clock.millis();
        if (fromDb.isPresent()) {
            ProductCacheEntry entry = ProductCacheEntry.unexpiring(fromDb.get(), writtenAt);
            safeRemotePut(skuId, entry, jittered(properties.l2Ttl()));
            fillLocal(skuId, entry, writtenAt);
        } else {
            ProductCacheEntry entry = ProductCacheEntry.absentUnexpiring(writtenAt);
            safeRemotePut(skuId, entry, properties.l2NegativeTtl());
            fillLocal(skuId, entry, writtenAt);
        }
        return fromDb;
    }

    // ------------------------------------------------------------------
    // 逻辑过期的异步刷新
    // ------------------------------------------------------------------

    /**
     * 逻辑过期后触发的后台刷新。返回给用户的仍然是旧值，所以这一步失败是可容忍的：
     * 下一次逻辑过期会再试一次。
     */
    private void scheduleRefresh(String skuId, long staleWrittenAt) {
        asyncRefreshes.increment();
        String key = LOCK_PREFIX + skuId;
        try {
            refreshExecutor.execute(() -> {
                try {
                    if (!lock.tryLock(key, properties.singleFlightWait())) {
                        // 别人正在刷 —— 这正是单飞要的效果：一次过期对应一次回源，不是一千次。
                        asyncRefreshSkipped.increment();
                        return;
                    }
                    try {
                        long now = clock.millis();
                        // ⚠️ 用 peek 而不是 get：这一次读是<b>内部探针</b>，不面向任何调用方，
                        // 因此不能计入 L1 的 staleServed —— 否则那个指标会把"探测到旧条目"
                        // 和"把旧条目交给了调用方"混成一个数，而后者才是它要回答的问题。
                        Optional<ProductCacheEntry> current = safeLocalPeek(skuId);
                        if (current.isPresent() && !current.get().logicallyExpiredAt(now)) {
                            asyncRefreshSkipped.increment();
                            return;
                        }
                        Optional<ProductCacheEntry> shared = safeRemoteGet(skuId);
                        if (shared.isPresent() && shared.get().writtenAtMillis() > staleWrittenAt) {
                            // 共享层里已经是更新的一版（别的实例刚刷过）：只回填 L1，不打数据库。
                            // 少了这一步，多实例部署下每个实例都会各回源一次 —— 单飞的收益没了。
                            fillLocal(skuId, shared.get(), now);
                            asyncRefreshSkipped.increment();
                            return;
                        }
                        loadFromDbAndFill(skuId);
                    } finally {
                        releaseQuietly(key, skuId);
                    }
                } catch (RuntimeException e) {
                    asyncRefreshFailures.increment();
                    log.warn("异步刷新商品缓存失败（旧值继续可用，下次逻辑过期再试）：sku={} err={}",
                            skuId, e.toString());
                }
            });
        } catch (RejectedExecutionException e) {
            // 执行器已关闭（应用正在停止）。不是问题，但别让它静默成"刷新从来没发生过"。
            asyncRefreshFailures.increment();
        }
    }

    // ------------------------------------------------------------------
    // 两级缓存的读写包装：任何一层失败都只影响优化，不影响正确性
    // ------------------------------------------------------------------

    private Optional<ProductCacheEntry> safeLocalGet(String skuId) {
        try {
            return local.get(skuId);
        } catch (RuntimeException e) {
            log.debug("读 L1 失败（按未命中处理）：sku={} err={}", skuId, e.toString());
            return Optional.empty();
        }
    }

    /**
     * 与 {@link #safeLocalGet} 同义，但走 {@link ProductLocalCache#peek}（不计入 staleServed）。
     * 只给异步刷新的内部探针用 —— 它读到的条目不会交给任何调用方。
     */
    private Optional<ProductCacheEntry> safeLocalPeek(String skuId) {
        try {
            return local.peek(skuId);
        } catch (RuntimeException e) {
            log.debug("探测 L1 失败（按未命中处理）：sku={} err={}", skuId, e.toString());
            return Optional.empty();
        }
    }

    private void fillLocal(String skuId, ProductCacheEntry entry, long now) {
        // ⚠️ 逻辑过期时刻必须在这里<b>按 L1 自己的 TTL 重算</b>，不能沿用来源的。
        // L2 的条目一律带 NO_LOGICAL_EXPIRY（它不参与逻辑过期），
        // 直接塞进 L1 会让 L1 永不逻辑过期 —— 热点隔离静默失效，而平时完全看不出来。
        long logicalTtl = entry.absent()
                ? properties.l2NegativeTtl().toMillis()
                : properties.l1LogicalTtl().toMillis();
        try {
            local.put(skuId, entry.receivedByLocalAt(now, logicalTtl));
        } catch (RuntimeException e) {
            log.debug("写 L1 失败（本次不回填）：sku={} err={}", skuId, e.toString());
        }
    }

    private Optional<ProductCacheEntry> safeRemoteGet(String skuId) {
        try {
            return remote.get(skuId);
        } catch (RuntimeException e) {
            log.debug("读 L2 失败（按未命中处理）：sku={} err={}", skuId, e.toString());
            return Optional.empty();
        }
    }

    private void safeRemotePut(String skuId, ProductCacheEntry entry, Duration ttl) {
        try {
            remote.put(skuId, entry, ttl);
        } catch (RuntimeException e) {
            log.debug("写 L2 失败（本次不回填）：sku={} err={}", skuId, e.toString());
        }
    }

    // ------------------------------------------------------------------

    /** TTL 抖动（防雪崩）：让同一批数据的到期时刻散开，避免它们在同一秒集体回源。 */
    private Duration jittered(Duration base) {
        long jitterMillis = properties.l2TtlJitter().toMillis();
        if (jitterMillis <= 0) {
            return base;
        }
        // nextLong(bound) 的上界是开区间，所以要 +1 才能取到 jitterMillis 这个右端点。
        return base.plusMillis(random.nextLong(jitterMillis + 1));
    }

    private void releaseQuietly(String key, String skuId) {
        try {
            lock.unlock(key);
        } catch (RuntimeException e) {
            // 释放失败的最坏后果是"这个 key 在 lease 到期前无法单飞"，
            // 读路径会退化成直接回源 —— 不该把一次成功的读取变成失败。
            log.warn("释放单飞锁失败（锁会在 lease 到期后自动释放）：sku={} err={}", skuId, e.toString());
        }
    }

    private void sleepQuietly(Duration duration) {
        long millis = duration.toMillis();
        if (millis <= 0) {
            return;
        }
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static Optional<ProductDetail> valueOf(ProductCacheEntry entry) {
        return entry.absent() ? Optional.empty() : Optional.of(entry.value());
    }

    /**
     * 缓存层的自检计数。
     *
     * <p>{@code dbLoadsWithoutLock} 与 {@code lockMissed} 是这一组里最有诊断价值的一对：
     * 它们不为 0 说明单飞<b>没完全生效</b>（拿锁超时的请求直接回源了）。
     * 只看"命中率"是看不出这件事的 —— 命中率会很好看，因为重复查询都被缓存挡住了，
     * 而压力全都落在"第一次回源"那批请求上。
     *
     * @param dbLoads               拿锁回源（含双检后仍回源）的次数
     * @param dbLoadsWithoutLock    没拿到锁、短等后仍无结果、被迫直接回源的次数
     * @param lockAcquired          成功取到单飞锁的次数
     * @param lockMissed            取锁超时的次数
     * @param asyncRefreshes        逻辑过期触发的异步刷新次数（含被跳过的）
     * @param asyncRefreshSkipped   异步刷新发现"已经有人刷过"而跳过的次数（越高说明单飞越有效）
     * @param asyncRefreshFailures  异步刷新失败次数（旧值仍然可用）
     */
    public record LookupStats(long dbLoads,
                              long dbLoadsWithoutLock,
                              long lockAcquired,
                              long lockMissed,
                              long asyncRefreshes,
                              long asyncRefreshSkipped,
                              long asyncRefreshFailures) {
    }

    public LookupStats stats() {
        return new LookupStats(dbLoads.sum(), dbLoadsWithoutLock.sum(), lockAcquired.sum(),
                lockMissed.sum(), asyncRefreshes.sum(), asyncRefreshSkipped.sum(),
                asyncRefreshFailures.sum());
    }
}
