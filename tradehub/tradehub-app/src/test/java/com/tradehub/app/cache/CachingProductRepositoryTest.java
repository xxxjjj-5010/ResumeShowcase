package com.tradehub.app.cache;

import com.tradehub.domain.cache.CacheStats;
import com.tradehub.domain.product.ProductCacheEntry;
import com.tradehub.domain.product.ProductDetail;
import com.tradehub.domain.product.ProductLocalCache;
import com.tradehub.domain.product.ProductRemoteCache;
import com.tradehub.domain.product.ProductRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 商品读路径多级缓存的行为测试。
 *
 * <h2>这套测试要回答的问题，与"缓存能跑"无关</h2>
 * "第一次读回源、第二次读命中"这种用例证明不了任何东西 —— 它太容易碰巧成立。
 * 真正值得钉死的是四条，而它们每一条都对应一个<b>只在压力下才暴露</b>的失效方式：
 * <ol>
 *   <li><b>单飞</b>：N 个并发未命中必须合并成 1 次回源。失效时功能完全正常，
 *       只是数据库承受了 N 倍压力 —— 这正好是缓存存在与否的全部差别，所以它必须被测到；</li>
 *   <li><b>逻辑过期是"返回旧值 + 异步刷新"</b>，不是"过期即未命中"。后者会让整套机制
 *       静默退化成普通 TTL，而现象只出现在热点 key 到期的那几毫秒里；</li>
 *   <li><b>空值缓存（防穿透）</b>：不存在的 SKU 必须也被缓存。没有它，一个不存在的 ID
 *       就能把缓存整体绕开，缓存越厚越没用；</li>
 *   <li><b>降级</b>：任何一层出问题都只能让"优化失效"，不能让读路径失败。</li>
 * </ol>
 *
 * <h2>三个替身，都是为了把"时间"和"并发"变成可断言的东西</h2>
 * <pre>
 *   MutableClock     逻辑过期与 TTL 都要判时间。用真时钟测就只能 sleep，既慢又随机变红
 *   ManualExecutor   异步刷新必须能被"精确地跑一次"，否则断言只能写成"等一会儿再看"
 *   CountingRepository  回源次数是这套测试的核心观测量，必须自己数（且能按需阻塞）
 * </pre>
 * 它们都是测试内部的类，不进主代码 —— 替身只服务于"让判据确定"，不该被产品代码依赖。
 *
 * <h2>为什么这里不用 Spring 上下文</h2>
 * 装配（哪个开关装哪个 Bean）已经由 {@code ProductCacheWiringTest} 在真上下文里验。
 * 这里只验行为，不起容器 —— 否则一条"等了 200ms 锁超时"的断言会因为上下文启动慢而变成玄学。
 */
@DisplayName("商品读路径多级缓存：命中 / 回源 / 逻辑过期 / 单飞 / 空值缓存 / 降级")
class CachingProductRepositoryTest {

    private static final String SKU = "SKU-P0001";
    private static final Instant BASE = Instant.parse("2026-01-01T00:00:00Z");

    private MutableClock clock;
    private CountingRepository delegate;
    private CaffeineProductCache local;
    private InMemoryProductCache remote;
    private InProcessLockRegistry lock;
    private ManualExecutor refreshExecutor;
    private CacheProperties properties;
    private CachingProductRepository caching;

    @BeforeEach
    void setUp() {
        clock = new MutableClock(BASE.toEpochMilli());
        delegate = new CountingRepository();
        local = new CaffeineProductCache(clock, 1000, Duration.ofMinutes(5));
        remote = new InMemoryProductCache(clock);
        lock = new InProcessLockRegistry();
        refreshExecutor = new ManualExecutor();
        properties = properties(Duration.ofSeconds(2), Duration.ofMillis(20));
        caching = newDecorator(delegate, local, remote, lock, properties, new Random(20260929L));
    }

    // ------------------------------------------------------------------
    // 命中与回源
    // ------------------------------------------------------------------

    @Test
    @DisplayName("首读回源一次，之后由 L1 挡住：回源次数不随读取次数增长")
    void firstReadLoadsOnceThenServesFromLocal() {
        delegate.put(detail(SKU, "v1"));

        assertThat(caching.findBySkuId(SKU)).contains(detail(SKU, "v1"));
        assertThat(caching.findBySkuId(SKU)).contains(detail(SKU, "v1"));
        assertThat(caching.findBySkuId(SKU)).contains(detail(SKU, "v1"));

        assertThat(delegate.finds()).as("回源只能发生一次").isEqualTo(1);
        assertThat(caching.stats().dbLoads()).isEqualTo(1);
        assertThat(local.stats().hits()).as("后两次读取应当是 L1 命中").isEqualTo(2);
        assertThat(remote.stats().hits()).as("L1 命中之后不该再问 L2").isZero();
    }

    @Test
    @DisplayName("L2 命中时直接回填 L1 并返回，一次都不碰数据库")
    void remoteHitFillsLocalWithoutTouchingDb() {
        remote.put(SKU, ProductCacheEntry.unexpiring(detail(SKU, "v1"), clock.millis()),
                Duration.ofMinutes(5));

        assertThat(caching.findBySkuId(SKU)).contains(detail(SKU, "v1"));
        assertThat(delegate.finds()).as("L2 命中不该回源").isZero();
        assertThat(caching.findBySkuId(SKU)).contains(detail(SKU, "v1"));
        assertThat(delegate.finds()).isZero();

        assertThat(remote.stats().hits()).isEqualTo(1);
        assertThat(local.stats().hits()).as("第二次读取由 L1 接住（说明 L2 确实回填了 L1）").isEqualTo(1);
    }

    @Test
    @DisplayName("count() 永远透传到真仓储：一个被缓存的计数在排障时是最坏的东西")
    void countAlwaysGoesToTheDelegate() {
        delegate.put(detail(SKU, "v1"));
        caching.findBySkuId(SKU);

        assertThat(caching.count()).isEqualTo(1);
        delegate.put(detail("SKU-P0002", "v1"));
        assertThat(caching.count())
                .as("计数不走缓存：你问「库里有多少条」，它必须回答库里，而不是缓存里")
                .isEqualTo(2);
    }

    // ------------------------------------------------------------------
    // 单飞
    // ------------------------------------------------------------------

    @Test
    @DisplayName("8 个并发未命中合并成 1 次回源（单飞），且每个调用方都拿到正确的值")
    void concurrentMissesCollapseIntoOneDbLoad() throws Exception {
        delegate.put(detail(SKU, "v1"));
        // 让临界区有宽度：等锁者才有机会走到"双检 L2"那一步。
        // 没有这个宽度，"合并成 1 次"会是碰巧成立 —— 而不是被验到。
        delegate.onFind = () -> sleep(120);

        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Optional<ProductDetail>>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return caching.findBySkuId(SKU);
                }));
            }
            start.countDown();
            for (Future<Optional<ProductDetail>> future : futures) {
                assertThat(future.get(20, TimeUnit.SECONDS)).contains(detail(SKU, "v1"));
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(delegate.finds())
                .as("8 个并发未命中只能回源一次 —— 这就是单飞的唯一判据")
                .isEqualTo(1);
        assertThat(caching.stats().lockMissed())
                .as("没有请求应当因为等不到锁而退化（等锁上限配的是 2 秒）").isZero();
        assertThat(caching.stats().lockAcquired()).isGreaterThanOrEqualTo(1);
    }

    @Test
    @DisplayName("等锁超时退化为直接回源：请求仍然成功，但这次退化必须被记下来")
    void lockTimeoutFallsBackToDirectDbRead() throws Exception {
        // 刻意用极短的等锁上限，把"等锁超时"这条路强制走出来 —— 它是单飞最重要的一条降级路径。
        CachingProductRepository repo = newDecorator(delegate, local, remote, lock,
                properties(Duration.ofMillis(30), Duration.ofMillis(5)), new Random(7L));
        delegate.put(detail(SKU, "v1"));

        CountDownLatch insideCritical = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        // 只让第一次回源阻塞：持锁者卡在临界区里，第二个请求才有机会等到超时。
        delegate.onFind = () -> {
            if (delegate.finds() == 1) {
                insideCritical.countDown();
                await(release);
            }
        };

        ExecutorService pool = Executors.newFixedThreadPool(1);
        try {
            Future<Optional<ProductDetail>> holder = pool.submit(() -> repo.findBySkuId(SKU));
            assertThat(insideCritical.await(10, TimeUnit.SECONDS))
                    .as("持锁者应当已经进入回源").isTrue();

            // 反复读直到超时那条路被走出来（30ms 等锁 + 5ms 退避 ≈ 几十毫秒内必然发生）。
            long deadline = System.currentTimeMillis() + 10_000;
            while (System.currentTimeMillis() < deadline && repo.stats().lockMissed() == 0) {
                repo.findBySkuId(SKU);
            }
            release.countDown();
            assertThat(holder.get(10, TimeUnit.SECONDS)).contains(detail(SKU, "v1"));
        } finally {
            release.countDown();
            pool.shutdownNow();
        }

        assertThat(repo.stats().lockMissed())
                .as("等锁超时必须被记下来：它正是「单飞没完全生效」的证据").isGreaterThanOrEqualTo(1);
        assertThat(repo.stats().dbLoadsWithoutLock())
                .as("超时之后必须有个降级动作 —— 直接回源，而不是继续等").isGreaterThanOrEqualTo(1);
    }

    // ------------------------------------------------------------------
    // 逻辑过期（热点隔离）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("逻辑过期后先返回旧值、再异步刷新；刷新完成前不碰数据库")
    void logicalExpiryServesStaleValueAndRefreshesAsynchronously() {
        delegate.put(detail(SKU, "v1"));
        assertThat(caching.findBySkuId(SKU)).contains(detail(SKU, "v1"));

        // 越过 L1 的逻辑过期（30s），但远远不到物理 TTL（5m）——
        // 条目还在，这正是"能返回旧值"的前提。
        delegate.put(detail(SKU, "v2"));
        clock.advance(Duration.ofSeconds(31));

        assertThat(caching.findBySkuId(SKU))
                .as("逻辑过期后应当先返回旧值 —— 这正是抗热点击穿换来的东西")
                .contains(detail(SKU, "v1"));
        assertThat(delegate.finds())
                .as("刷新是异步的：把旧值返回给调用方时，回源还没发生").isEqualTo(1);
        assertThat(caching.stats().asyncRefreshes()).isEqualTo(1);
        assertThat(refreshExecutor.pending()).isEqualTo(1);

        assertThat(refreshExecutor.runAll()).isEqualTo(1);

        assertThat(delegate.finds()).as("刷新跑完之后才真的回源了一次").isEqualTo(2);
        assertThat(caching.findBySkuId(SKU))
                .as("刷新之后应当看到新值").contains(detail(SKU, "v2"));
        assertThat(local.stats().staleServed())
                .as("交出一条逻辑过期的记录这件事必须被计数（它同时算 hits，只记命中会掩盖「响应在变旧」）")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("物理 TTL 必须明显大于逻辑 TTL：否则条目先被淘汰，逻辑过期整套失效")
    void physicalTtlMustExceedLogicalTtl() {
        CacheProperties bad = new CacheProperties(true, false,
                new CacheProperties.L1(100, Duration.ofSeconds(30), Duration.ofSeconds(30)),
                new CacheProperties.L2(Duration.ofMinutes(5), Duration.ofSeconds(30), Duration.ofSeconds(30)),
                new CacheProperties.SingleFlight(Duration.ofMillis(200), Duration.ofMillis(20)),
                new CacheProperties.Redis("hub:it:pc:"));

        org.assertj.core.api.Assertions.assertThatThrownBy(bad::l1PhysicalTtl)
                .as("这条关系必须在启动期就被拦住：它出错时的现象只是「命中率偏低」，没人会想到是参数关系")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("l1.physical-ttl");
    }

    @Test
    @DisplayName("异步刷新发现 L2 里已经是更新的一版时，只回填 L1、不再回源（多实例下的关键优化）")
    void asyncRefreshSkipsDbWhenSharedLayerIsAlreadyNewer() {
        delegate.put(detail(SKU, "v1"));
        caching.findBySkuId(SKU);
        long staleWrittenAt = clock.millis();

        // 模拟"另一个实例刚刚刷过共享层"：它写了一个写入时间更晚的新版本。
        clock.advance(Duration.ofSeconds(31));
        remote.put(SKU, ProductCacheEntry.unexpiring(detail(SKU, "v2"), clock.millis()),
                Duration.ofMinutes(5));

        // 本条实例的 L1 已经逻辑过期 —— 它会触发异步刷新。
        assertThat(caching.findBySkuId(SKU)).contains(detail(SKU, "v1"));
        assertThat(refreshExecutor.runAll()).isEqualTo(1);

        assertThat(delegate.finds())
                .as("共享层里那份比手里的新 ⇒ 没必要再打数据库")
                .isEqualTo(1);
        assertThat(caching.stats().asyncRefreshSkipped()).isEqualTo(1);
        assertThat(caching.findBySkuId(SKU)).contains(detail(SKU, "v2"));
        assertThat(staleWrittenAt).isLessThan(clock.millis());
    }

    @Test
    @DisplayName("异步刷新时若 L1 已被别人刷好，则直接跳过，不产生重复回源")
    void asyncRefreshSkipsWhenLocalIsAlreadyFresh() {
        delegate.put(detail(SKU, "v1"));
        caching.findBySkuId(SKU);

        clock.advance(Duration.ofSeconds(31));
        assertThat(caching.findBySkuId(SKU)).contains(detail(SKU, "v1"));
        assertThat(refreshExecutor.pending()).isEqualTo(1);

        // 在刷新真正跑之前，别处（例如另一条并发读取触发的刷新）已经把 L1 刷好了。
        local.put(SKU, ProductCacheEntry.of(detail(SKU, "v2"),
                clock.millis() + Duration.ofSeconds(30).toMillis(), clock.millis()));

        assertThat(refreshExecutor.runAll()).isEqualTo(1);
        assertThat(delegate.finds()).as("L1 已经是新的 ⇒ 这一次刷新什么都不用做").isEqualTo(1);
        assertThat(caching.stats().asyncRefreshSkipped()).isEqualTo(1);
    }

    // ------------------------------------------------------------------
    // 空值缓存（防穿透）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("不存在的 SKU 也会被缓存（防穿透）：重复查询不再打到数据库，换一个实例也一样")
    void unknownSkuIsNegativeCached() {
        assertThat(caching.findBySkuId("SKU-MISSING")).isEmpty();
        assertThat(caching.findBySkuId("SKU-MISSING")).isEmpty();
        assertThat(delegate.finds()).as("第二次应当被 L1 的空值记录接住").isEqualTo(1);

        // "另一个实例"：自己的 L1 是空的，只能靠 L2 —— 空值必须也进了 L2 才有防穿透意义。
        CachingProductRepository another = newDecorator(delegate, new CaffeineProductCache(clock, 1000,
                Duration.ofMinutes(5)), remote, new InProcessLockRegistry(), properties, new Random(3L));
        assertThat(another.findBySkuId("SKU-MISSING")).isEmpty();
        assertThat(delegate.finds())
                .as("空值缓存命中 ⇒ 一个不存在的 ID 不能把缓存整体绕开")
                .isEqualTo(1);
        assertThat(another.stats().dbLoads()).isZero();
    }

    @Test
    @DisplayName("空值用的是更短的 TTL：混用会把「刚上架」长期判成「不存在」")
    void negativeEntryUsesShorterTtl() {
        RecordingRemoteCache recording = new RecordingRemoteCache();
        CachingProductRepository repo = newDecorator(delegate, local, recording, lock, properties,
                new Random(11L));

        delegate.put(detail(SKU, "v1"));
        repo.findBySkuId(SKU);
        // ⚠️ 不能断言"等于基础 TTL"：正常条目的 TTL 是**带抖动**的（防雪崩）。
        // 这是刻意的取舍 —— 抖动让"到期时刻"不再能从配置算出，所以正常条目的 TTL
        // 只能断言落在区间内；而返回码/值这类不受抖动影响的量仍然用精确断言。
        assertThat(recording.lastTtl())
                .as("正常条目：TTL = 基础 TTL + [0, jitter] —— 抖动的意义就是让它不等于基础值")
                .isBetween(properties.l2Ttl(), properties.l2Ttl().plus(properties.l2TtlJitter()));

        repo.findBySkuId("SKU-MISSING");
        assertThat(recording.lastTtl())
                .as("空值 TTL 必须与正常 TTL 分开，且明显更短")
                .isEqualTo(properties.l2NegativeTtl())
                .isLessThan(properties.l2Ttl());
    }

    // ------------------------------------------------------------------
    // TTL 抖动（防雪崩）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("共享层的 TTL 带抖动且落在配置区间内（防雪崩）")
    void remoteTtlIsJitteredWithinConfiguredBound() {
        RecordingRemoteCache recording = new RecordingRemoteCache();
        CachingProductRepository repo = newDecorator(delegate, local, recording, lock, properties,
                new Random(20260929L));
        delegate.put(detail(SKU, "v1"));

        for (int i = 0; i < 20; i++) {
            delegate.put(detail("SKU-J" + i, "v1"));
            repo.findBySkuId("SKU-J" + i);
            assertThat(recording.lastTtl())
                    .as("抖动必须落在 [ttl, ttl + jitter] 内：加多了等于缩短缓存寿命，加少了等于没防雪崩")
                    .isBetween(properties.l2Ttl(), properties.l2Ttl().plus(properties.l2TtlJitter()));
        }
    }

    // ------------------------------------------------------------------
    // 降级
    // ------------------------------------------------------------------

    @Test
    @DisplayName("共享缓存整层坏掉时，读路径只退化不失败（L1 仍然挡得住）")
    void brokenRemoteCacheDegradesInsteadOfFailing() {
        ProductRemoteCache broken = new BrokenRemoteCache();
        CachingProductRepository repo = newDecorator(delegate, local, broken, lock, properties,
                new Random(5L));
        delegate.put(detail(SKU, "v1"));

        assertThat(repo.findBySkuId(SKU))
                .as("缓存坏了不该把一条只读接口打成 500").contains(detail(SKU, "v1"));
        assertThat(repo.findBySkuId(SKU)).contains(detail(SKU, "v1"));
        assertThat(delegate.finds())
                .as("L2 读不到 ⇒ 首读回源；但 L1 是好的，第二次不必再回源")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("两级缓存同时坏掉时，每次都回源但请求仍然全部成功")
    void everythingBrokenStillServesFromDb() {
        ProductLocalCache brokenLocal = new BrokenLocalCache();
        CachingProductRepository repo = newDecorator(delegate, brokenLocal, new BrokenRemoteCache(),
                lock, properties, new Random(6L));
        delegate.put(detail(SKU, "v1"));

        assertThat(repo.findBySkuId(SKU)).contains(detail(SKU, "v1"));
        assertThat(repo.findBySkuId(SKU)).contains(detail(SKU, "v1"));
        assertThat(delegate.finds()).as("缓存层整体不可用 ⇒ 退化成直连数据库").isEqualTo(2);
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private CachingProductRepository newDecorator(ProductRepository repo,
                                                  ProductLocalCache l1,
                                                  ProductRemoteCache l2,
                                                  InProcessLockRegistry singleFlightLock,
                                                  CacheProperties props,
                                                  Random random) {
        return new CachingProductRepository(repo, l1, l2, singleFlightLock, props, clock,
                refreshExecutor, random);
    }

    private static CacheProperties properties(Duration wait, Duration backoff) {
        return new CacheProperties(true, false,
                new CacheProperties.L1(1000, Duration.ofSeconds(30), Duration.ofMinutes(5)),
                new CacheProperties.L2(Duration.ofMinutes(5), Duration.ofSeconds(30), Duration.ofSeconds(30)),
                new CacheProperties.SingleFlight(wait, backoff),
                new CacheProperties.Redis("hub:it:pc:"));
    }

    private static ProductDetail detail(String skuId, String title) {
        return new ProductDetail(skuId, title, 19_900L, "phone", "描述-" + title, BASE);
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 可拨动的时钟：逻辑过期与 TTL 的判据都要能被精确控制。 */
    private static final class MutableClock extends Clock {

        private final AtomicLong now;

        MutableClock(long startMillis) {
            this.now = new AtomicLong(startMillis);
        }

        void advance(Duration duration) {
            now.addAndGet(duration.toMillis());
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(now.get());
        }

        @Override
        public long millis() {
            return now.get();
        }
    }

    /**
     * 手动执行器：异步刷新必须能被"精确地跑一次"。
     *
     * <p>换成真线程池的后果是断言只能写成"等一会儿再看它有没有生效"——
     * 那类断言在负载高的机器上会随机变红，而变红的次数多了就会被加上 {@code @Disabled}。
     */
    private static final class ManualExecutor extends AbstractExecutorService {

        private final List<Runnable> tasks = new CopyOnWriteArrayList<>();
        private volatile boolean stopped;

        @Override
        public void execute(Runnable command) {
            tasks.add(command);
        }

        int pending() {
            return tasks.size();
        }

        int runAll() {
            List<Runnable> snapshot = new ArrayList<>(tasks);
            tasks.clear();
            snapshot.forEach(Runnable::run);
            return snapshot.size();
        }

        @Override
        public void shutdown() {
            stopped = true;
        }

        @Override
        public List<Runnable> shutdownNow() {
            stopped = true;
            List<Runnable> snapshot = new ArrayList<>(tasks);
            tasks.clear();
            return snapshot;
        }

        @Override
        public boolean isShutdown() {
            return stopped;
        }

        @Override
        public boolean isTerminated() {
            return stopped;
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return true;
        }
    }

    /** 会数回源次数、且能按需阻塞的仓储替身：回源次数是这套测试的核心观测量。 */
    private static final class CountingRepository implements ProductRepository {

        private final Map<String, ProductDetail> rows = new ConcurrentHashMap<>();
        private final AtomicLong finds = new AtomicLong();
        private volatile Runnable onFind = () -> {
        };

        void put(ProductDetail detail) {
            rows.put(detail.skuId(), detail);
        }

        long finds() {
            return finds.get();
        }

        @Override
        public Optional<ProductDetail> findBySkuId(String skuId) {
            finds.incrementAndGet();
            onFind.run();
            return Optional.ofNullable(rows.get(skuId));
        }

        @Override
        public long count() {
            return rows.size();
        }
    }

    /** 记录最后一次写入 TTL 的 L2 替身：TTL 抖动与空值 TTL 都要能被精确断言。 */
    private static final class RecordingRemoteCache implements ProductRemoteCache {

        private final Map<String, ProductCacheEntry> table = new ConcurrentHashMap<>();
        private volatile Duration lastTtl;

        Duration lastTtl() {
            return lastTtl;
        }

        @Override
        public Optional<ProductCacheEntry> get(String skuId) {
            return Optional.ofNullable(table.get(skuId));
        }

        @Override
        public void put(String skuId, ProductCacheEntry entry, Duration ttl) {
            lastTtl = ttl;
            table.put(skuId, entry);
        }

        @Override
        public void invalidate(String skuId) {
            table.remove(skuId);
        }

        @Override
        public CacheStats stats() {
            return CacheStats.empty();
        }
    }

    /** 每次访问都抛异常的 L2：验"缓存层故障不能让读路径失败"。 */
    private static final class BrokenRemoteCache implements ProductRemoteCache {

        @Override
        public Optional<ProductCacheEntry> get(String skuId) {
            throw new IllegalStateException("共享缓存不可用（测试注入）");
        }

        @Override
        public void put(String skuId, ProductCacheEntry entry, Duration ttl) {
            throw new IllegalStateException("共享缓存不可用（测试注入）");
        }

        @Override
        public void invalidate(String skuId) {
            throw new IllegalStateException("共享缓存不可用（测试注入）");
        }

        @Override
        public CacheStats stats() {
            return CacheStats.empty();
        }
    }

    /** 每次访问都抛异常的 L1。 */
    private static final class BrokenLocalCache implements ProductLocalCache {

        @Override
        public Optional<ProductCacheEntry> get(String skuId) {
            throw new IllegalStateException("本地缓存不可用（测试注入）");
        }

        @Override
        public void put(String skuId, ProductCacheEntry entry) {
            throw new IllegalStateException("本地缓存不可用（测试注入）");
        }

        @Override
        public void invalidate(String skuId) {
            throw new IllegalStateException("本地缓存不可用（测试注入）");
        }

        @Override
        public CacheStats stats() {
            return CacheStats.empty();
        }
    }
}
