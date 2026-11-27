package com.agenthub.app.redis;

import com.agenthub.app.cache.CacheProperties;
import com.agenthub.app.cache.QuestionSignature;
import com.agenthub.app.cache.RedisSemanticCache;
import com.agenthub.app.cache.SemanticCache;
import com.agenthub.app.memory.MemoryProperties;
import com.agenthub.app.memory.RedisMemoryStore;
import com.agenthub.app.quota.InMemoryRateLimiter;
import com.agenthub.app.quota.RateLimiter;
import com.agenthub.app.quota.RedisRateLimiter;
import com.agenthub.app.quota.RedisTokenQuota;
import com.agenthub.app.quota.TokenQuota;
import com.agenthub.core.memory.ConversationMemory;
import com.agenthub.core.memory.TokenEstimator;
import com.agenthub.core.memory.Turn;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 真 Redis 上的四个存储实现 —— 限流、配额、语义缓存、会话记忆。
 *
 * <h2>为什么整类在 Redis 不可达时跳过，而不是失败</h2>
 * 本工程有一条贯穿始终的铁律：<b>没有中间件也必须能起进程、能跑测试</b>
 * （见 {@code QuotaConfiguration} 的类注释）。如果这个测试在没 Docker 的环境里 FAIL，
 * 铁律就被破坏了 —— 而它保护的恰恰是"clone 下来就能验证"这件事。
 *
 * <p>所以这里用 {@link Assumptions#assumeTrue} 而不是断言：没 Redis 时这类会在 surefire 汇总里
 * 显示为 <b>{@code Tests run: 17, Skipped: 17}</b>。跳过与静默消失的区别就在这里 ——
 * 前者看得见，后者会让"用例总数"这个数字慢慢变得没有人能解释。
 *
 * <h2>为什么探测放在 {@code @BeforeAll}，而"跳过"必须放在每个用例上（实测纠正）</h2>
 * 最初的写法是在 {@code @BeforeAll} 里直接 {@link Assumptions#abort}。看起来更简洁，
 * 但实测（{@code E:\Projects\_tmp\skip31.log}）它在 surefire 里的报告是
 * <b>{@code Tests run: 0, ... Skipped: 0}</b> —— 一个用例都没登记，
 * 于是"整类因为没 Redis 而跳过"与"这个类被删了 / 被 {@code -Dtest} 过滤掉了"
 * 在报告上<b>完全无法区分</b>。容器级 abort 只保证了"不失败"，没有保证"看得见"，
 * 而本注释上一段要的恰恰是后者。
 *
 * <p>改成：{@code @BeforeAll} 只负责探测并把失败原因记下来（不再 abort），
 * 由外层 {@code @BeforeEach} 对<b>每一个</b>用例（含 {@code @Nested} 内的）
 * 执行 {@code assumeTrue}。这样 surefire 会如实写出跳过数。
 *
 * <h2>这里的用例回答的是一个进程内实现回答不了的问题</h2>
 * 算法层面的行为（补桶、边界、幂等）已经由 {@code InMemoryRateLimiterTest} 等
 * 在纯单测里钉死了 —— 那些不依赖 Redis，跑得快且确定。本类只验四件
 * <b>只有真 Redis 才能验</b>的事：
 * <ol>
 *   <li><b>跨实例共享</b>：两个独立的连接工厂（模拟两个 JVM）打同一个桶 key，
 *       总放行量必须仍等于容量 —— 这是 Redis 限流存在的全部理由；</li>
 *   <li><b>原子性</b>：并发下不超发（Lua 脚本的"读-算-写"不被插入）；</li>
 *   <li><b>键的物理形态</b>：配额 key 里的窗口起点、TTL 钉在窗口边界；</li>
 *   <li><b>进程外可达</b>：新起一个存储实例能读到别的实例写的数据 = "重启不失忆"。</li>
 * </ol>
 *
 * <h2>连接方式</h2>
 * 直接用 {@link LettuceConnectionFactory} 而不是起 Spring 上下文：
 * 这里要验的是存储实现与 Redis 的交互，不是装配。起上下文会把
 * "配置读没读对"混进来，而那已经由 {@code application.yml} 与启动日志负责。
 *
 * <p>Redis 地址默认 {@code 127.0.0.1:6379}，可用系统属性覆盖：
 * {@code -Dagenthub.it.redis.host=... -Dagenthub.it.redis.port=... -Dagenthub.it.redis.password=...}
 */
@DisplayName("真 Redis：跨实例共享 / 并发原子性 / 键形态 / 进程外可达")
class RedisBackedComponentsTest {

    private static final String HOST = System.getProperty("agenthub.it.redis.host", "127.0.0.1");
    private static final int PORT = Integer.getInteger("agenthub.it.redis.port", 6379);
    private static final String PASSWORD =
            System.getProperty("agenthub.it.redis.password", "hub123456");

    /**
     * 本次测试专属的 key 前缀。
     *
     * <p>带 UUID 而不是写死 {@code hub:}：万一真机上同时跑着 AgentHub 实例，
     * 写死的 key 会让测试把生产数据清掉 —— 而"跑测试把线上缓存清了"
     * 是那种一年后才会有人追查的事故。带随机段之后，清理天然只影响自己。
     */
    private static final String PREFIX = "hub:it:" + UUID.randomUUID().toString().substring(0, 8) + ":";

    private static final List<LettuceConnectionFactory> FACTORIES = new ArrayList<>();
    private static StringRedisTemplate redis;

    /**
     * Redis 不可用的原因；{@code null} 表示探测通过。
     *
     * <p>刻意用"记原因"而不是在 {@code @BeforeAll} 里直接 abort —— 原因见类注释：
     * 容器级 abort 会让整类在 surefire 里退化成 {@code Tests run: 0}，看不出是跳过了。
     */
    private static String unavailableReason;

    @BeforeAll
    static void probeRedis() {
        try {
            redis = template();
            String pong = redis.execute((RedisCallback<String>) connection -> connection.ping());
            if (!"PONG".equalsIgnoreCase(pong)) {
                unavailableReason = "Redis 未应答 PING，跳过真 Redis 用例";
            }
        } catch (Exception e) {
            unavailableReason = "Redis " + HOST + ":" + PORT + " 不可达（"
                    + e.getClass().getSimpleName() + "），跳过真 Redis 用例：" + e.getMessage();
        }
    }

    /**
     * 每个用例（含 {@code @Nested} 内的）执行前统一判一次可用性。
     *
     * <p>外层 {@code @BeforeEach} 对嵌套类同样生效，所以这一处就够，不需要在 17 个用例里各写一遍。
     */
    @BeforeEach
    void requireRedis() {
        Assumptions.assumeTrue(unavailableReason == null, unavailableReason);
    }

    @AfterAll
    static void cleanUp() {
        if (redis != null) {
            try {
                // 只删本前缀。KEYS 在生产是禁用命令，这里 key 数是个位数、且前缀唯一，
                // 用它换"清理逻辑本身不需要被信任"是划算的。
                var keys = redis.keys(PREFIX + "*");
                if (keys != null && !keys.isEmpty()) {
                    redis.delete(keys);
                }
            } catch (RuntimeException ignored) {
                // 清理失败不该让一次已经跑完的测试变成失败。
            }
        }
        for (LettuceConnectionFactory factory : FACTORIES) {
            try {
                factory.destroy();
            } catch (RuntimeException ignored) {
                // 同上。
            }
        }
        FACTORIES.clear();
    }

    /** 每次调用建一个独立连接工厂 —— 两个实例的"独立性"必须是真的，不能共用连接池。 */
    private static StringRedisTemplate template() {
        LettuceConnectionFactory factory = new LettuceConnectionFactory(HOST, PORT);
        factory.setPassword(PASSWORD);
        // 刻意不设连接超时：目标是 127.0.0.1，没有监听时 TCP 会立即 ECONNREFUSED，
        // 探测本身就是"快失败"的；而 setTimeout 在不同版本上的重载签名不一致
        // （long / Duration 来回换过），依赖它只会让测试与 Spring 版本耦合。
        factory.afterPropertiesSet();
        FACTORIES.add(factory);

        StringRedisTemplate template = new StringRedisTemplate(factory);
        template.afterPropertiesSet();
        return template;
    }

    // ==================================================================
    //  一、限流
    // ==================================================================

    @Nested
    @DisplayName("限流：令牌桶")
    class RateLimiting {

        /**
         * 40 个并发请求抢容量 10 的桶，其中一半走实例 A、一半走实例 B。
         *
         * <p>补充速率取 0.001/s —— 比测试本身的耗时小三个数量级。
         * 这不是为了"让测试好过"，而是为了让断言可以是<b>等号</b>：
         * 若速率取 1/s，断言只能写成 {@code allowed <= 11}（那 1 个是补充出来的），
         * 而"不超发"这条结论就永远带着一个模糊的余量。
         */
        @Test
        @DisplayName("两个实例共享一个桶：并发 40 次取容量 10 的桶，放行恰好 10 次")
        void twoInstancesShareOneBucket() throws Exception {
            RateLimiter instanceA = new RedisRateLimiter(template(), PREFIX);
            RateLimiter instanceB = new RedisRateLimiter(template(), PREFIX);
            RateLimiter.Policy policy = new RateLimiter.Policy(10, 0.001d);
            String bucket = "tenant-a:user-1";

            int[] counts = concurrentAcquire(bucket, policy, 40, instanceA, instanceB);

            assertThat(counts[0])
                    .as("放行数必须等于容量：多一个就说明两个实例各扣了各的桶状态")
                    .isEqualTo(10);
            assertThat(counts[1]).as("其余全部拒绝").isEqualTo(30);
        }

        /**
         * 对照实验 —— 同一个压测跑在进程内实现上会放行 20 次。
         *
         * <p>这条用例断言的不是"有个 bug"，而是<b>钉住一个有意的语义差异</b>：
         * 内存实现是单实例语义，多副本部署时放行量会被放大到实例数倍。
         * 它不会以任何形式报错，只会让线上限流"看起来没生效" ——
         * 所以这个行为必须被测试记录在案，而不是靠注释提醒。
         */
        @Test
        @DisplayName("对照：进程内实现两个实例各持一份桶，放行量放大到 2 倍")
        void inMemoryDoublesTheQuotaUnderTwoInstances() throws Exception {
            RateLimiter instanceA = new InMemoryRateLimiter();
            RateLimiter instanceB = new InMemoryRateLimiter();
            RateLimiter.Policy policy = new RateLimiter.Policy(10, 0.001d);

            int[] counts = concurrentAcquire("tenant-a:user-1", policy, 40, instanceA, instanceB);

            assertThat(counts[0])
                    .as("进程内实现下放行量 = 容量 × 实例数，这正是它只能用于单实例的原因")
                    .isEqualTo(20);
        }

        /**
         * 令牌随时间补充 —— 分成两段，分别用"极慢桶"和"快桶"验。
         *
         * <h2>为什么不能用同一个桶验完两件事（实测换来的）</h2>
         * 最初的写法是 {@code Policy(10, 6/s)}：先取空 10 个，再"立即"取 1 个断言被拒。
         * 它需要<b>两条相邻语句之间流逝 < 167ms</b>（1 个令牌 ÷ 6/s），而这在真机上并不成立：
         * 实测两次调用之间隔了 <b>约 312ms</b> —— 第一个 {@code assertThat} 触发了
         * AssertJ 的首次类加载与初始化，这段开销恰好落在两次 Redis 调用之间。
         * 于是桶里已经补回了 1.87 个令牌，"立即再取被拒"必然失败。
         *
         * <p>教训与 {@code ToolInvoker} 那几条一样：<b>把断言建立在"两行代码之间的墙钟间隔"上，
         * 就是在测 JVM 的启动开销，不是测限流器</b>。所以这里改成本身就带余量的参数：
         * <ul>
         *   <li>空桶必拒 —— 速率取 0.001/s（1 个令牌要 1000 秒），
         *       就算中间停顿 1 秒也补不回 1 个令牌，断言与停顿无关；</li>
         *   <li>按速率补充 —— 速率 4/s、容量 20，睡满 1 秒后只可能补回约 4 个（远大于 3），
         *       而取 15 个需要再等 3.5 秒（远大于任何可想象的停顿）。</li>
         * </ul>
         * 两个方向的余量都刻意留大，同时又都比原来更严：<b>新增的"取 15 必须被拒"能抓到
         * "桶状态压根没落盘、每次都当成新桶"这种退化</b> —— 那种情况下每次调用都会看到
         * 满桶，取 15 个照样放行，而原来的断言对它是完全无感的。
         */
        @Test
        @DisplayName("令牌随时间补充：桶取空后按速率恢复")
        void refillsOverTime() throws Exception {
            RateLimiter limiter = new RedisRateLimiter(template(), PREFIX);

            // ---- 一、空桶立即再取必须被拒（用极慢桶，让断言不受停顿影响）----
            RateLimiter.Policy slow = new RateLimiter.Policy(10, 0.001d);
            String slowBucket = "tenant-a:refill-slow";

            RateLimiter.Result emptied = limiter.tryAcquire(slowBucket, slow, 10);
            assertThat(emptied.allowed())
                    .as("先把整桶取空，实际返回 " + emptied).isTrue();

            RateLimiter.Result denied = limiter.tryAcquire(slowBucket, slow, 1);
            assertThat(denied.allowed())
                    .as("桶已空，立即再取必须被拒，实际返回 " + denied
                            + "，桶内状态 " + redis.opsForHash().entries(PREFIX + "rl:" + slowBucket))
                    .isFalse();
            assertThat(denied.remaining()).as("被拒时可用令牌应为 0").isZero();
            // 0.001/s 下攒够 1 个令牌要 1000 秒；即便中间停顿 1 分钟也远攒不够，
            // 所以"retryAfter 很大"这条断言同样与停顿无关。
            assertThat(denied.retryAfterMillis())
                    .as("告警里必须带上'还要等多久'，且应当真实反映 0.001/s 的补充速率")
                    .isGreaterThan(60_000L);

            // ---- 二、令牌确实按速率补回来（用快桶，睡 1 秒后看具体数量）----
            RateLimiter.Policy fast = new RateLimiter.Policy(20, 4d);
            String fastBucket = "tenant-a:refill-fast";

            assertThat(limiter.tryAcquire(fastBucket, fast, 20).allowed())
                    .as("先取空 20 个").isTrue();

            Thread.sleep(1000);

            // 睡满 1s ⇒ 至少补回 4 个（sleep 只保证不早于 1s，实际只会更多），取 3 个必须放行。
            assertThat(limiter.tryAcquire(fastBucket, fast, 3).allowed())
                    .as("1s 后按 4/s 至少补回 4 个令牌，取 3 个必须放行").isTrue();
            // 若 3 个被拒，说明根本没补桶；若 15 个被放行，说明桶被当成了满桶
            // （即状态没落盘 / ts 没被记住），两个退化方向各有一条断言兜住。
            assertThat(limiter.tryAcquire(fastBucket, fast, 15).allowed())
                    .as("补充必须是有界的：1s 只能补回约 4 个，取 15 个必须被拒").isFalse();
        }

        @Test
        @DisplayName("桶状态真的落在 Redis 里（不是内存里的错觉）")
        void bucketStateLivesInRedis() {
            RateLimiter limiter = new RedisRateLimiter(template(), PREFIX);
            RateLimiter.Policy policy = new RateLimiter.Policy(5, 1d);
            String bucket = "tenant-a:physical";

            limiter.tryAcquire(bucket, policy, 2);

            String key = PREFIX + "rl:" + bucket;
            assertThat(redis.opsForHash().entries(key))
                    .as("桶必须是 Redis hash（tokens + ts 两个字段），否则原子性无从谈起")
                    .containsKeys("tokens", "ts");
            assertThat(redis.getExpire(key)).as("桶要有 TTL，补满后等价于不存在").isGreaterThan(0L);
        }
    }

    // ==================================================================
    //  二、配额
    // ==================================================================

    @Nested
    @DisplayName("配额：固定长度窗口")
    class Quota {

        @Test
        @DisplayName("累加、预检、超限：用量跨实例可见")
        void accumulatesAcrossInstances() {
            TokenQuota instanceA = new RedisTokenQuota(template(), PREFIX);
            TokenQuota instanceB = new RedisTokenQuota(template(), PREFIX);
            TokenQuota.Policy policy = new TokenQuota.Policy(1000, Duration.ofDays(30));
            String scope = "tenant-a:user-1";

            assertThat(instanceA.record(scope, 100, policy)).isEqualTo(100);
            assertThat(instanceB.record(scope, 150, policy))
                    .as("实例 B 必须看到实例 A 记的 100").isEqualTo(250);

            TokenQuota.Decision decision = instanceB.check(scope, policy);
            assertThat(decision.used()).isEqualTo(250);
            assertThat(decision.remaining()).isEqualTo(750);
            assertThat(decision.allowed()).isTrue();
        }

        @Test
        @DisplayName("用尽即拒绝：used == limit 时 allowed 为 false")
        void exhaustedIsRejected() {
            TokenQuota quota = new RedisTokenQuota(template(), PREFIX);
            TokenQuota.Policy policy = new TokenQuota.Policy(100, Duration.ofDays(30));
            String scope = "tenant-a:exhausted";

            quota.record(scope, 100, policy);

            TokenQuota.Decision decision = quota.check(scope, policy);
            assertThat(decision.used()).isEqualTo(100);
            assertThat(decision.remaining()).isZero();
            assertThat(decision.allowed()).isFalse();
        }

        /**
         * 键里带窗口起点 —— 这是"换窗口 = 换 key"这个设计能否成立的物理证据。
         *
         * <p>同时验 TTL 钉在窗口边界：若哪天有人把它改成"从现在起 30 天"，
         * key 会无限续期、旧窗口的计数永不淘汰 —— 这个 bug 不报错，只涨内存。
         */
        @Test
        @DisplayName("配额键里含窗口起点，且 TTL 钉在窗口边界")
        void keyCarriesWindowStartAndTtl() {
            TokenQuota quota = new RedisTokenQuota(template(), PREFIX);
            TokenQuota.Policy policy = new TokenQuota.Policy(100, Duration.ofDays(30));
            String scope = "tenant-a:window";

            quota.record(scope, 7, policy);

            var keys = redis.keys(PREFIX + "quota:" + scope + ":*");
            assertThat(keys).as("键形如 quota:<scope>:<窗口起点>").hasSize(1);

            String key = keys.iterator().next();
            String windowStart = key.substring(key.lastIndexOf(':') + 1);
            long startSeconds = Long.parseLong(windowStart) / 1000L;
            assertThat(startSeconds % Duration.ofDays(30).toSeconds())
                    .as("窗口起点在纪元上对齐 —— 固定长度窗口的全部意义就在这里，"
                            + "不对齐的话「这个周期还剩多少额度」在测试里不可复现")
                    .isZero();

            long ttl = redis.getExpire(key);
            assertThat(ttl)
                    .as("TTL 是「距本窗口结束还剩多久」这个绝对值（钉在窗口边界），"
                            + "而不是固定 30 天续期 —— 后者会让旧窗口的计数永不淘汰、内存只涨不降")
                    .isBetween(1L, Duration.ofDays(30).toSeconds());
        }
    }

    // ==================================================================
    //  三、语义缓存
    // ==================================================================

    @Nested
    @DisplayName("语义缓存：命中 / 隔离 / 跨实例")
    class Caching {

        private RedisSemanticCache cache() {
            return new RedisSemanticCache(template(), PREFIX, CacheProperties.defaults());
        }

        @Test
        @DisplayName("存取往返：同一 scope 同一问题命中")
        void roundTrip() {
            RedisSemanticCache cache = cache();
            QuestionSignature signature = QuestionSignature.of("差旅报销的住宿费上限是多少？");

            cache.store("tenant-a", signature, "一线城市 600 元每晚");

            Optional<SemanticCache.Hit> hit = cache.lookup("tenant-a", signature);
            assertThat(hit).isPresent();
            assertThat(hit.get().answer()).isEqualTo("一线城市 600 元每晚");
            assertThat(hit.get().similarity()).isGreaterThan(0.99d);
            assertThat(cache.stats().hits()).isEqualTo(1);
        }

        @Test
        @DisplayName("改写问法仍命中（标点与空格差异）")
        void paraphraseHits() {
            RedisSemanticCache cache = cache();

            cache.store("tenant-a", QuestionSignature.of("年假上限是多少天？"), "15 天");

            assertThat(cache.lookup("tenant-a", QuestionSignature.of("年假上限是多少天")))
                    .as("只差一个问号，归一化后应逐字相同").isPresent();
        }

        @Test
        @DisplayName("数字不一致：硬否决，余弦再高也不命中")
        void differentNumbersAreRejected() {
            RedisSemanticCache cache = cache();

            cache.store("tenant-a", QuestionSignature.of("5000 元以上的报销需要复核吗？"), "需要，法务与财务双签");

            assertThat(cache.lookup("tenant-a", QuestionSignature.of("2000 元以上的报销需要复核吗？")))
                    .as("制度类问答里数字就是答案本身，换了数字必须当作另一个问题")
                    .isEmpty();
            assertThat(cache.stats().guardRejections()).isPositive();
        }

        /**
         * 本项目评测集里 {@code iso-001} / {@code iso-002} 的真实场景：
         * 两句话<b>逐字相同</b>、余弦相似度恒为 1.0，答案却相反（600 元 vs 350 元）。
         *
         * <p>相似度拦不住这个，阈值也拦不住 —— 只能靠 scope 隔离。
         * 少一个租户维度就是把 A 租户的制度条文发给 B 租户。
         */
        @Test
        @DisplayName("跨租户隔离：逐字相同的提问，两租户答案相反且互不串号")
        void tenantIsolationWithIdenticalQuestions() {
            RedisSemanticCache cache = cache();
            QuestionSignature question = QuestionSignature.of("出差住宿费标准是多少？");

            cache.store("tenant-a", question, "一线城市 600 元每晚");
            cache.store("tenant-b", question, "统一上限 350 元每晚");

            assertThat(cache.lookup("tenant-a", question).orElseThrow().answer())
                    .isEqualTo("一线城市 600 元每晚");
            assertThat(cache.lookup("tenant-b", question).orElseThrow().answer())
                    .isEqualTo("统一上限 350 元每晚");
        }

        @Test
        @DisplayName("另一个实例（模拟重启）能读到已写入的缓存 = 多实例共享")
        void secondInstanceSeesTheCache() {
            RedisSemanticCache writer = cache();
            RedisSemanticCache reader = cache();
            QuestionSignature signature = QuestionSignature.of("法务与财务双签的金额门槛是多少？");

            writer.store("tenant-a", signature, "10 万元以上");

            Optional<SemanticCache.Hit> hit = reader.lookup("tenant-a", signature);
            assertThat(hit).as("reader 实例的内存里什么都没有，命中只能来自 Redis").isPresent();
            assertThat(hit.get().answer()).isEqualTo("10 万元以上");
        }

        @Test
        @DisplayName("清空只影响自己的 key（依赖 scopes 集合记账）")
        void clearRemovesOnlyOwnScopes() {
            RedisSemanticCache cache = cache();
            cache.store("tenant-a", QuestionSignature.of("年假上限是多少天？"), "15 天");
            cache.store("tenant-b", QuestionSignature.of("年假上限是多少天？"), "10 天");

            cache.clear();

            assertThat(cache.lookup("tenant-a", QuestionSignature.of("年假上限是多少天？"))).isEmpty();
            assertThat(cache.lookup("tenant-b", QuestionSignature.of("年假上限是多少天？"))).isEmpty();
        }
    }

    // ==================================================================
    //  四、会话记忆
    // ==================================================================

    @Nested
    @DisplayName("会话记忆：持久化与隔离")
    class Memory {

        private static final Duration TTL = Duration.ofDays(7);

        private RedisMemoryStore store() {
            return new RedisMemoryStore(template(), PREFIX, TTL);
        }

        private ConversationMemory.State state(String question) {
            Turn turn = Turn.of(Turn.Role.USER, question, 1_700_000_000_000L, TokenEstimator.defaults());
            return new ConversationMemory.State(null, List.of(turn), List.of(), List.of(), 0, 0);
        }

        @Test
        @DisplayName("进程外可达：新实例能读到旧实例写的会话（= 重启不失忆）")
        void survivesInstanceRecreation() {
            RedisMemoryStore before = store();
            before.save("tenant-a/s1", state("年假上限是多少天？"));

            RedisMemoryStore afterRestart = store();

            Optional<ConversationMemory.State> loaded = afterRestart.load("tenant-a/s1");
            assertThat(loaded).isPresent();
            assertThat(loaded.get().window()).hasSize(1);
            assertThat(loaded.get().window().get(0).content()).isEqualTo("年假上限是多少天？");
        }

        @Test
        @DisplayName("键里带租户维度：两个租户的同名会话 ID 互不覆盖")
        void tenantScopedKeys() {
            RedisMemoryStore store = store();

            store.save("tenant-a/s1", state("租户 A 的历史"));
            store.save("tenant-b/s1", state("租户 B 的历史"));

            assertThat(store.load("tenant-a/s1").orElseThrow().window().get(0).content())
                    .isEqualTo("租户 A 的历史");
            assertThat(store.load("tenant-b/s1").orElseThrow().window().get(0).content())
                    .isEqualTo("租户 B 的历史");
        }

        @Test
        @DisplayName("TTL 与删除：写入带过期时间，删除幂等")
        void ttlAndIdempotentDelete() {
            RedisMemoryStore store = store();
            store.save("tenant-a/s1", state("年假上限是多少天？"));

            long ttl = redis.getExpire(PREFIX + "mem:tenant-a/s1");
            assertThat(ttl).as("每次写入刷新空闲 TTL").isBetween(TTL.toSeconds() - 60, TTL.toSeconds());

            store.delete("tenant-a/s1");
            store.delete("tenant-a/s1");
            store.delete(null);

            assertThat(store.load("tenant-a/s1")).isEmpty();
        }

        @Test
        @DisplayName("未知字段容忍：灰度期新旧版本共用 key 不丢历史")
        void toleratesUnknownFields() {
            MemoryProperties properties = MemoryProperties.defaults();
            assertThat(properties.ttl()).isPositive();

            // 手工塞一个多出字段的 JSON —— 模拟新版本写了旧版本不认识的字段。
            String key = PREFIX + "mem:tenant-a/forward";
            redis.opsForValue().set(key, "{\"window\":[],\"summaries\":[],\"archived\":[],"
                    + "\"pendingSummaryTurns\":0,\"totalDropped\":0,\"futureField\":\"x\"}");

            assertThat(store().load("tenant-a/forward"))
                    .as("解析失败等于丢用户历史，代价与缓存不同，必须容忍未知字段")
                    .isPresent();
        }
    }

    // ==================================================================

    /**
     * 40 个虚拟线程在同一个起跑线上抢桶，返回 {@code [放行数, 拒绝数]}。
     *
     * <p>用 {@link CountDownLatch} 做真并发：如果只是 for 循环里依次调用，
     * 无论实现有没有原子性都会"不超发"—— 测出来的绿是假的。
     * 限流器的缺陷只在并发交错时暴露，所以测试必须制造交错。
     */
    private static int[] concurrentAcquire(String bucket,
                                           RateLimiter.Policy policy,
                                           int threads,
                                           RateLimiter instanceA,
                                           RateLimiter instanceB) throws Exception {
        AtomicInteger allowed = new AtomicInteger();
        AtomicInteger denied = new AtomicInteger();
        CountDownLatch startLine = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(threads);

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < threads; i++) {
                RateLimiter limiter = (i % 2 == 0) ? instanceA : instanceB;
                executor.submit(() -> {
                    try {
                        startLine.await();
                        if (limiter.tryAcquire(bucket, policy, 1).allowed()) {
                            allowed.incrementAndGet();
                        } else {
                            denied.incrementAndGet();
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        finished.countDown();
                    }
                });
            }
            startLine.countDown();
            assertThat(finished.await(30, TimeUnit.SECONDS)).as("并发任务应在 30 秒内跑完").isTrue();
        }
        return new int[]{allowed.get(), denied.get()};
    }
}
