package com.tradehub.app.storage.jdbc;

import com.tradehub.domain.mq.DelayLevel;
import com.tradehub.domain.mq.LocalMessage;
import com.tradehub.domain.mq.LocalMessageState;
import com.tradehub.domain.mq.LocalTransactionLog.RollbackCause;
import com.tradehub.domain.mq.LocalTransactionState;
import com.tradehub.domain.order.OrderRecord;
import com.tradehub.domain.order.OrderStatus;
import com.tradehub.domain.promo.CouponHold;
import com.tradehub.domain.stock.StockDomainService.SkuStock;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * <b>存储层的契约测试</b>（#25-5c 起，2026-09-30 #25-9 改成"一份契约、两种库"）。
 *
 * <h2>为什么是抽象基类，而不是"PG 测试 + 一份抄过来改改的 MySQL 测试"</h2>
 * 存储层有八个仓储、六张表、一套事务语义，而 {@link SqlDialect} 宣称的是
 * "<b>语义只有一份，方言只改写法</b>"。这个宣称要么被"同一组断言在两种库上都跑"
 * 证明，要么就只是一句话。
 *
 * <p>抄一份的代价在一年后显现：PG 那份加了一条断言，MySQL 那份没有，
 * 于是"两种库行为一致"这件事其实没人验过，只是看起来验过。所以这里是**一个类**，
 * 子类只提供四件事（方言、URL、账号、显示名），断言一个字都不重写。
 *
 * <p>子类：{@link PgStorageIntegrationTest}、{@link MySqlStorageIntegrationTest}。
 * 两者跑的是<b>同一份字节码</b>。
 *
 * <h2>为什么它必须"连不上数据库就整类跳过"，而不是"要么绿要么红"</h2>
 * 这份测试需要一台真的 PostgreSQL / MySQL。如果它连不上时直接失败，那么
 * {@code mvn test} 就从"代码健康度"变成了"这台机器上有没有起 docker"的探测 ——
 * 而这两件事的结论完全不能互相替代：一个没装 Docker 的同事会以为自己改坏了代码，
 * 一个 CI 上的失败会看起来像回归。
 * 所以这里在 {@code @BeforeAll} 里探测一次连通性，并且**只在探测失败时**把原因记下来。
 *
 * <h2>⚠️ 为什么探测结果要带到 {@code @BeforeEach} 里再 assume，而不是在 @BeforeAll 里 abort</h2>
 * 最初的写法是 {@code @BeforeAll} 里直接 {@link Assumptions#abort}。实测（2026-09-28，
 * surefire 3.x + JUnit 5，把 URL 指向一个没人监听的端口）它**并没有**变成"整类 skipped"：
 *
 * <pre>
 * [INFO] Running com.tradehub.app.storage.jdbc.PgStorageIntegrationTest
 * [INFO] Tests run: 0, Failures: 0, Errors: 0, Skipped: 0     &lt;-- 注意 Skipped 是 0
 * XML:   &lt;testsuite name="...PgStorageIntegrationTest" tests="0" errors="0" skipped="0" failures="0"&gt;
 * </pre>
 *
 * 报告里既没有跳过计数，也**一个字都没留下**中止原因（XML 里连 {@code <skipped>} 元素都没有）。
 * 那正是本类想避免的"跳过=通过"的暧昧态，甚至更糟：{@code Tests run: 0} 与"这个类本来
 * 就没有测试"无法分辨。
 * 现在改为：{@code @BeforeAll} 只探测、不中止，把原因存进 {@link #unavailableReason}；
 * 每个用例在 {@code @BeforeEach} 里 {@link Assumptions#assumeTrue} 一次。于是 surefire
 * 把每个用例如实计成 Skipped，且原因出现在报告里：
 *
 * <pre>
 * Tests run: 8, Failures: 0, Errors: 0, Skipped: 8
 * &lt;skipped message="PostgreSQL 不可达（jdbc:postgresql://localhost:5499/agenthub），跳过 PG 集成测试。..."&gt;
 * </pre>
 *
 * 代价是每个用例多一次布尔判断；收益是"没条件验"这件事在报告里可检索、不会被误读成通过。
 *
 * <h2>为什么每个用例都 drop 命名空间再重建（而这件事在两种库上写法不同）</h2>
 * 这些用例断言的是"表里到底是什么"，而上一个用例留下的行会让下一个用例的
 * 计数断言凭空多出一条 —— 于是维护者开始在每个断言里写 {@code +1}，
 * 很快就没人记得那个 1 是从哪来的。每个用例一个干净的命名空间是最便宜的解法。
 *
 * <p>而"删命名空间"正是方言差异表里第 1 条：PG 是
 * {@code DROP SCHEMA IF EXISTS x CASCADE}，MySQL 是 {@code DROP DATABASE IF EXISTS x}
 * （它没有 {@code CASCADE} 关键字，因为 {@code DROP DATABASE} 本身就是级联的）。
 * 所以这一句也必须走 {@link SqlDialect} —— 一个连测试都绕不过去的差异，
 * 就不该在测试里写死。
 *
 * <h2>这套测试与内存实现的那套是"同一份契约的三种执行方式"</h2>
 * {@code InMemoryLocalMessageStoreTest} 里的每一个行为断言，这里都应当有对应的
 * 真库版本 —— 三者对同一条端口契约的答案必须逐字相同。差异只允许出现在
 * <b>实现方式</b>上（{@code FOR UPDATE}、{@code ON CONFLICT} / {@code INSERT IGNORE}），
 * 不允许出现在<b>语义</b>上。
 *
 * <h2>为什么用 {@code PER_CLASS} 生命周期</h2>
 * 因为 {@code @BeforeAll} 要用到子类给的方言与连接串，而 Java 里没有
 * "abstract static"。{@code PER_CLASS} 让 {@code @BeforeAll} 可以是实例方法，
 * 于是"哪个子类"这件事在探测之前就已经确定了。这不是为了少写一个 static ——
 * 用静态字段 + 每个子类自己初始化会退化成"每个子类各写一次探测"，
 * 那正是这个基类要消灭的重复。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("JDBC 存储层契约（#25-5c / #25-9）")
abstract class JdbcStorageContractTest {

    /**
     * 专用命名空间：不碰 {@code tradehub}（那是真机探针要用的，混在一起会让探针的断言受测试影响）。
     *
     * <p>PG 里它是 schema，MySQL 里它是 database —— 由 {@link SqlDialect#createNamespace} /
     * {@link SqlDialect#dropNamespace} 各按各的写法处理。
     */
    static final String NAMESPACE = "tradehub_it";

    /** 固定时钟：消息表的时间戳断言要能写成等式，而不是"大约在某个区间"。 */
    static final Instant T0 = Instant.parse("2026-09-27T10:00:00Z");
    static final Clock CLOCK = Clock.fixed(T0, ZoneOffset.UTC);

    /** 连不上库的原因；{@code null} 表示连得上。见类注释。 */
    private String unavailableReason;

    private HikariDataSource dataSource;
    private JdbcUnitOfWork unitOfWork;

    // ------------------------------------------------------------------
    // 子类只提供这四件事
    // ------------------------------------------------------------------

    /** 被测方言。它同时决定连接串前缀、建表语句、时间列类型与命名空间的删法。 */
    abstract SqlDialect dialect();

    /** 连接的库 URL。⚠️ MySQL 侧这个 URL 要指向一个**已存在**的库（命名空间由 DDL 建）。 */
    abstract String jdbcUrl();

    abstract String username();

    abstract String password();

    // ------------------------------------------------------------------
    // 装配
    // ------------------------------------------------------------------

    @BeforeAll
    void probeDatabaseOnce() {
        // 3 秒上限：库没起时不要去等操作系统的默认连接超时（一分多钟），
        // 那会让"跳过"这件事本身变成一个让人想 Ctrl-C 的体验。
        DriverManager.setLoginTimeout(3);
        try (Connection probe = DriverManager.getConnection(jdbcUrl(), username(), password())) {
            assertThat(probe.isValid(2)).isTrue();
        } catch (SQLException e) {
            unavailableReason = dialect().id() + " 不可达（" + jdbcUrl() + "），跳过该库的契约测试。"
                    + "本机起库的方式见 E:\\Projects\\infra\\README.md。原因：" + e.getMessage();
            return;
        }
        dataSource = pool();
    }

    @AfterAll
    void closePool() {
        if (dataSource != null) {
            dataSource.close();
        }
    }

    @BeforeEach
    void freshNamespace() throws SQLException {
        // 必须在碰 dataSource **之前**：探测失败时它是 null，先 assume 才能停在这里。
        // 每个用例 assume 一次，是为了让 surefire 把"没条件验"如实计成 Skipped（见类注释）。
        Assumptions.assumeTrue(unavailableReason == null, unavailableReason);

        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute(dialect().dropNamespace(NAMESPACE));
        }
        unitOfWork = new JdbcUnitOfWork(dataSource, dialect());
        new TradeSchemaInitializer(dataSource, NAMESPACE, dialect()).initialize();
    }

    /** 装配形态与生产一致：同一个方言同时给工作单元与建表器（#25-9 起它们是配套的）。 */
    private JdbcUnitOfWork newUnitOfWork() {
        return new JdbcUnitOfWork(dataSource, dialect());
    }

    // ------------------------------------------------------------------
    // DDL
    // ------------------------------------------------------------------

    @Test
    @DisplayName("建表 DDL 幂等：连跑两次都成功，七张表都在，且不会清表")
    void ddlIsIdempotent() {
        // @BeforeEach 已经跑过一次 initialize()；这里跑第二次 —— 这正是"新增一条忘了写
        // IF NOT EXISTS 的语句"在真实重启时暴露的地方（而那一刻通常是发布当晚）。
        //
        // ⚠️ 对 MySQL 来说，这次重跑还多验了一件事：CREATE INDEX 没有 IF NOT EXISTS，
        //    重复建索引会以 ER_DUP_KEYNAME(1061) 失败，必须被 SqlDialect 放行。
        //    也就是说这一条用例在两种库上"绿的原因"不同 —— 但断言是同一个。
        TradeSchemaInitializer initializer = new TradeSchemaInitializer(dataSource, NAMESPACE, dialect());
        initializer.initialize();
        initializer.initialize();

        // 这份清单是"命名空间的全量清单"，不是"这篇测试关心的表"。用 containsExactlyInAnyOrder
        // 而不是 contains 是有意的：多出一张表（比如某次实验留下的临时表）必须让测试红，
        // 否则 schema 会悄悄漂移成没人说得清的样子。
        // 加 stock_journal（#25-6 库存流水账）时这条断言变红 —— 正是它该有的表现。
        //
        // ⚠️ 加 product_detail（第十五轮・商品详情读路径）时它<b>本该</b>变红，但那时
        // 本机 PG 没起、本类整类 Skipped，于是这份"过期清单"一直没被照出来 ——
        // 直到 2026-09-29（第十七轮・订单表分片）PG 活着跑全量测试才暴露。
        // 这是"跳过 = 通过"这个暧昧态最典型的代价：断言没有被删，只是长期没被执行；
        // 而它保护的正是"schema 别悄悄漂移"，于是漂移恰好发生在这个断言失效的那段时间里。
        assertThat(tableNames())
                .as("DDL 跑两遍之后，命名空间里应当正好是这七张表")
                .containsExactlyInAnyOrder(TradeSchemaInitializer.TABLE_ORDER,
                        TradeSchemaInitializer.TABLE_STOCK,
                        TradeSchemaInitializer.TABLE_TX_LOG,
                        TradeSchemaInitializer.TABLE_MESSAGE,
                        TradeSchemaInitializer.TABLE_COUPON_HOLD,
                        TradeSchemaInitializer.TABLE_STOCK_JOURNAL,
                        TradeSchemaInitializer.TABLE_PRODUCT);
    }

    @Test
    @DisplayName("重启可见性：换一个连接池/工作单元、DDL 再跑一遍，数据仍在（种子不覆盖、DDL 不清表）")
    void dataSurvivesRestartThenIdempotentDdl() {
        JdbcOrderRepository orders = new JdbcOrderRepository(unitOfWork, NAMESPACE);
        JdbcStockRepository stock = new JdbcStockRepository(unitOfWork, NAMESPACE);
        JdbcLocalMessageStore messages = store(unitOfWork);

        stock.seedIfAbsent("SKU-A", 100);
        stock.save(new SkuStock("SKU-A", 100, 3));
        orders.insert(OrderRecord.created("SO-9", "U-9", "SKU-A", 1, 1L, T0));
        messages.enqueue(LocalMessage.initial("MSG-9", "ORDER_TIMEOUT", "SO-9",
                "{\"orderId\":\"SO-9\"}", DelayLevel.MINUTES_30, 5, T0));

        // 新的连接池 + 新的工作单元 = "进程重启后又连上同一个库"。这是本次改动要证明的
        // 那件事的<b>测试内替身</b>：真进程重启的证据由联调探针给出（见验收报告 §1.10）。
        try (HikariDataSource restartedPool = pool()) {
            JdbcUnitOfWork restarted = new JdbcUnitOfWork(restartedPool, dialect());
            // 重启时建表会再跑一遍。它必须既幂等、又绝不能把行清掉 ——
            // 后者是"重建表"与"建表"一字之差造成的事故。
            new TradeSchemaInitializer(restartedPool, NAMESPACE, dialect()).initialize();

            assertThat(new JdbcOrderRepository(restarted, NAMESPACE).count())
                    .as("重启后订单仍在").isEqualTo(1);
            assertThat(store(restarted).findByBizKey("ORDER_TIMEOUT", "SO-9"))
                    .as("重启后待投递的关单消息仍在（否则这一单永远关不掉）").isPresent();
            SkuStock restartedStock = new JdbcStockRepository(restarted, NAMESPACE).find("SKU-A").orElseThrow();
            assertThat(restartedStock.reserved())
                    .as("重启不得重置预扣量：否则每次发布都会把库存泄漏悄悄'治好'").isEqualTo(3);
            assertThat(new JdbcStockRepository(restarted, NAMESPACE).seedIfAbsent("SKU-A", 999))
                    .as("种子已存在时必须是 DO NOTHING（MySQL 侧靠 INSERT IGNORE 的 affected=0，"
                            + "见 SqlDialect 里记着的那条「为什么不能用 ON DUPLICATE KEY UPDATE」）")
                    .isFalse();
            assertThat(new JdbcStockRepository(restarted, NAMESPACE).find("SKU-A").orElseThrow().total())
                    .as("种子不得覆盖既有总量").isEqualTo(100);
        }
    }

    // ------------------------------------------------------------------
    // 仓储往返
    // ------------------------------------------------------------------

    @Test
    @DisplayName("订单仓储：往返、主键冲突翻译、CAS 三种结局")
    void orderRepositoryRoundTripAndCas() {
        JdbcOrderRepository repository = new JdbcOrderRepository(unitOfWork, NAMESPACE);
        repository.insert(OrderRecord.created("SO-1", "U-1", "SKU-A", 2, 12_345L, T0));

        OrderRecord loaded = repository.find("SO-1").orElseThrow();
        assertThat(loaded.userId()).isEqualTo("U-1");
        assertThat(loaded.skuId()).isEqualTo("SKU-A");
        assertThat(loaded.quantity()).isEqualTo(2);
        assertThat(loaded.amountCents()).isEqualTo(12_345L);
        assertThat(loaded.status()).isEqualTo(OrderStatus.CREATED);
        assertThat(loaded.createdAt())
                .as("时间列存的是 UTC 时刻；若某处误用本地时间，这里会差 8 小时")
                .isEqualTo(T0);
        assertThat(repository.count()).isEqualTo(1);

        assertThatThrownBy(() -> repository.insert(
                OrderRecord.created("SO-1", "U-1", "SKU-A", 1, 1L, T0)))
                .as("主键冲突必须被翻译成领域语义，而不是把库的 SQLState 泄漏到上层 ——"
                        + "PG 认 23505、MySQL 认错误码 1062，判据在 SqlDialect 里")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("订单号已存在");

        // CAS 三种结局：成功 / 状态不匹配（正常的并发裁决）/ 订单不存在（数据异常，必须抛）
        assertThat(repository.compareAndSetStatus("SO-1", OrderStatus.CREATED, OrderStatus.PAID)).isTrue();
        assertThat(repository.compareAndSetStatus("SO-1", OrderStatus.CREATED, OrderStatus.CANCELLED)).isFalse();
        assertThat(repository.find("SO-1").orElseThrow().status()).isEqualTo(OrderStatus.PAID);
        assertThatThrownBy(() -> repository.compareAndSetStatus("SO-NOPE", OrderStatus.CREATED, OrderStatus.PAID))
                .as("0 行到底意味着'我竞争输了'还是'订单不存在'，必须分开 —— 否则后者永远没人发现")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("订单不存在");
    }

    @Test
    @DisplayName("库存仓储：upsert、种子不覆盖、FOR UPDATE 必须在事务内、跨列 CHECK 真的在表上")
    void stockRepositoryRoundTripAndLockRead() {
        JdbcStockRepository repository = new JdbcStockRepository(unitOfWork, NAMESPACE);

        assertThat(repository.seedIfAbsent("SKU-A", 100)).isTrue();
        assertThat(repository.seedIfAbsent("SKU-A", 999)).isFalse();
        assertThat(repository.find("SKU-A").orElseThrow().total()).isEqualTo(100);

        repository.save(new SkuStock("SKU-A", 100, 7));
        SkuStock reserved = repository.find("SKU-A").orElseThrow();
        assertThat(reserved.reserved()).isEqualTo(7);
        assertThat(reserved.available()).isEqualTo(93);

        // save 的端口语义是"整快照覆盖写"，对不存在的 SKU 也成立（否则第一次下单会静默改 0 行）
        repository.save(new SkuStock("SKU-NEW", 5, 0));
        assertThat(repository.find("SKU-NEW").orElseThrow().total()).isEqualTo(5);

        assertThatThrownBy(() -> repository.findForUpdate("SKU-A"))
                .as("事务外加锁读会立刻释放锁（等于没加），必须直接拒绝而不是静默放行")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("必须在事务内调用");
        SkuStock locked = unitOfWork.inTransaction(() -> repository.findForUpdate("SKU-A").orElseThrow());
        assertThat(locked.total()).isEqualTo(100);

        // ★ 表级跨列 CHECK 存在且在生效（缺陷 98 的回归网），这里要分两层验 ——
        //   第一版这条断言只写了下面那一句 `repository.save(new SkuStock("SKU-A", 10, 11))`，
        //   它在两种库上都红了，而且红得很有说服力：抛出来的是<b>领域层</b>的
        //     IllegalArgumentException: 已预扣大于总量: reserved=11, total=10
        //   也就是说"数据库 CHECK 在不在"这件事根本没被碰到 —— 断言绿了也只能证明
        //   领域对象构造器拒绝非法快照。这正是"断言写错了层"的典型：它看起来在验数据库，
        //   实际验的是另一处的守卫。所以要<b>绕过领域层</b>直接写库才能碰到那条约束。
        assertThatThrownBy(() -> new SkuStock("SKU-A", 10, 11))
                .as("第一道防线在领域层：非法快照连对象都造不出来（这道防线与库无关）")
                .isInstanceOf(IllegalArgumentException.class);

        // 第二道防线在数据库里。绕过领域层直接改库，等价于"另一个不走本工程的程序动了这张表" ——
        // 那种情况下只剩数据库自己的 CHECK。
        // ⚠️ 为什么必须是表级：原先把 reserved<=total 写成**列级**，PG 接受、MySQL 直接拒绝整个建表：
        //     Column check constraint 'sku_stock_chk_2' references other column.
        //   改成表级后两库都认（缺陷 98）。
        // ⚠️ 为什么是"断言被拒绝"而不是"断言 DDL 里有这行字"：MySQL 8.0.16 之前的版本会
        //   **解析但忽略** CHECK，那种状态最难查。只有让数据库真的拒一次，才排除了它。
        //
        // ⚠️ 这里的第一版写的是 `SET reserved = 11`，结果两种库都<b>没有</b>抛异常 ——
        //   因为此刻这张行的 total 是 100，11 <= 100 根本没越界。断言于是以
        //   "Expecting code to raise a throwable" 的形式红，而那句话完全不指向真正的原因。
        //   要碰到这条跨列约束，必须让<b>本行的两个列一起越过</b>，所以这里同时改 total 与 reserved。
        //   顺带也验了"约束是在整条语句之后按最终行状态判定的"，而不是逐列判定。
        assertThatThrownBy(() -> rawExecute("UPDATE " + NAMESPACE + "." + TradeSchemaInitializer.TABLE_STOCK
                + " SET total = 10, reserved = 11 WHERE sku_id = 'SKU-A'"))
                .as("reserved > total 必须被数据库拒绝（绕过领域层直接改库时只剩这道防线）")
                .isInstanceOf(SQLException.class);
        assertThat(repository.find("SKU-A").orElseThrow().reserved())
                .as("被拒绝的那次写入不得留下任何痕迹").isEqualTo(7);
        assertThat(repository.find("SKU-A").orElseThrow().total())
                .as("同一条语句里改的另一个列也必须一起回滚（整条语句是一个原子单位）").isEqualTo(100);
    }

    @Test
    @DisplayName("本地事务日志：往返、重复同裁决幂等、同键异裁决必须抛")
    void localTransactionLogRoundTrip() {
        JdbcLocalTransactionLog log = new JdbcLocalTransactionLog(unitOfWork, NAMESPACE, CLOCK);

        log.record("SO-1", LocalTransactionState.COMMIT, RollbackCause.NONE, "下单成功");
        assertThat(log.find("SO-1").orElseThrow().state()).isEqualTo(LocalTransactionState.COMMIT);
        assertThat(log.count()).isEqualTo(1);
        assertThat(log.lookup("SO-2")).isEqualTo(LocalTransactionState.UNKNOWN);

        // 回查路径会把同一条记录重复写很多次：同样的裁决必须幂等（不抛、不新增行）
        log.record("SO-1", LocalTransactionState.COMMIT, RollbackCause.NONE, "下单成功");
        assertThat(log.count()).isEqualTo(1);

        // 同一条业务键被记成<b>不同</b>的裁决 = 一致性被破坏，必须炸而不是覆盖
        assertThatThrownBy(() -> log.record("SO-1", LocalTransactionState.ROLLBACK,
                RollbackCause.STOCK_NOT_ENOUGH, "库存不足"))
                .isInstanceOf(IllegalStateException.class);
        assertThat(log.find("SO-1").orElseThrow().state())
                .as("冲突的那次写入不得覆盖既有裁决").isEqualTo(LocalTransactionState.COMMIT);
    }

    @Test
    @DisplayName("券占用仓储：往返与 held 计数（占用没还回去是资损，必须可查）")
    void couponHoldRoundTrip() {
        JdbcCouponHoldRepository repository = new JdbcCouponHoldRepository(unitOfWork, NAMESPACE);

        repository.save(new CouponHold("SO-1", 500L, CouponHold.State.HELD));
        assertThat(repository.find("SO-1")).contains(new CouponHold("SO-1", 500L, CouponHold.State.HELD));
        assertThat(repository.heldCount()).isEqualTo(1);

        repository.save(new CouponHold("SO-1", 500L, CouponHold.State.RELEASED));
        assertThat(repository.heldCount()).isZero();
        assertThat(repository.find("SO-1").orElseThrow().state()).isEqualTo(CouponHold.State.RELEASED);
    }

    // ------------------------------------------------------------------
    // 本地消息表
    // ------------------------------------------------------------------

    @Test
    @DisplayName("消息表：入队幂等、消息 ID 撞车必须抛、未到期不选、CAS 前置条件、判死后不可确认")
    void messageStoreEnqueueSelectionAndFailure() {
        JdbcLocalMessageStore store = store(unitOfWork);

        LocalMessage first = store.enqueue(initial("MSG-1", "SO-1"));
        assertThat(first.messageId()).isEqualTo("MSG-1");
        assertThat(store.countByState().get(LocalMessageState.INIT)).isEqualTo(1L);
        assertThat(store.countOf("ORDER_TIMEOUT", LocalMessageState.INIT)).isEqualTo(1L);

        // 同一条 topic+bizKey 重复入队 = 幂等：返回既有那条，不新建（重放/重试会走到这里）
        assertThat(store.enqueue(initial("MSG-2", "SO-1")).messageId())
                .as("业务键相同必须命中既有记录").isEqualTo("MSG-1");
        assertThat(store.count()).isEqualTo(1);

        // 业务键全新、但消息 ID 撞车 = 编程错误，必须抛（等价于 PK 冲突）
        assertThatThrownBy(() -> store.enqueue(initial("MSG-1", "SO-2")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("消息 ID 已存在");

        // selectDue 的三条判据：待投递 + 已到期 + 还有预算
        assertThat(store.selectDue(T0, 10)).extracting(LocalMessage::messageId).containsExactly("MSG-1");
        assertThat(store.selectDue(T0.minusSeconds(1), 10)).as("还没到期的不能被选中").isEmpty();

        // CAS 的 expected 与现状不符 → false（正常的并发结局），不是异常
        assertThat(store.advance("MSG-1", LocalMessageState.SENT, plain("MSG-1", "SO-1", T0))).isFalse();
        // 记录不存在 → false，同样不是异常
        assertThat(store.advance("MSG-NOBODY", LocalMessageState.INIT, plain("MSG-NOBODY", "SO-X", T0)))
                .as("记录不存在是并发的正常结局，不该炸").isFalse();
        // 写入版本与目标记录不是同一条 → 编程错误，必须炸
        assertThatThrownBy(() -> store.advance("MSG-1", LocalMessageState.INIT, plain("MSG-2", "SO-1", T0)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不是同一条");

        // 判死：重投预算耗尽的记录落 FAILED，之后既不被选中也不能被确认
        store.advance("MSG-1", LocalMessageState.INIT,
                store.find("MSG-1").orElseThrow().deliveryFailed(T0, "不可重试"));
        assertThat(store.countOf(LocalMessageState.FAILED)).isEqualTo(1L);
        assertThat(store.confirm("ORDER_TIMEOUT", "SO-1"))
                .as("FAILED 不是 SENT，确认必须返回 false").isFalse();
        assertThat(store.confirm("ORDER_TIMEOUT", "SO-NOBODY"))
                .as("记录不存在时确认也返回 false，而不是抛").isFalse();
        assertThat(store.selectDue(T0.plusSeconds(3600), 10)).as("判死的记录不再被选中").isEmpty();
    }

    @Test
    @DisplayName("普通消息：受理进 SENT 等下游确认，确认幂等，确认后终态冻结")
    void plainMessageWaitsForConsumerConfirmation() {
        JdbcLocalMessageStore store = store(unitOfWork);
        store.enqueue(plain("MSG-1", "SO-1", T0));

        // 普通消息的"受理"不等于"送达"：必须停在 SENT 等下游确认
        assertThat(store.advance("MSG-1", LocalMessageState.INIT,
                store.find("MSG-1").orElseThrow().acceptedByBroker(T0, T0.plusSeconds(30)))).isTrue();
        assertThat(store.countOf(LocalMessageState.SENT)).isEqualTo(1L);
        assertThat(store.selectDue(T0, 10))
                .as("受理后要等确认截止，不能立刻被重投").isEmpty();

        assertThat(store.confirm("ORDER_TIMEOUT", "SO-1")).isTrue();
        assertThat(store.countOf(LocalMessageState.CONFIRMED)).isEqualTo(1L);
        assertThat(store.confirm("ORDER_TIMEOUT", "SO-1")).as("重复确认幂等返回 true").isTrue();
        assertThat(store.countOf(LocalMessageState.CONFIRMED)).isEqualTo(1L);

        // 第一道闸门在领域对象上：终态不可降级，连"候选版本"都造不出来
        LocalMessage confirmed = store.find("MSG-1").orElseThrow();
        assertThatThrownBy(() -> confirmed.deliveryRejected(T0, T0, "假装失败"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("终态不可降级");

        // 第二道闸门在存储层：手工造一个被外部改写过的版本（等价于有人直接改库），
        // 存储层也必须拒绝，而不是让终态被覆盖
        LocalMessage tampered = plain("MSG-1", "SO-1", T0);
        assertThat(store.advance("MSG-1", LocalMessageState.CONFIRMED, tampered)).isFalse();
        assertThat(store.advance("MSG-1", LocalMessageState.INIT, tampered))
                .as("终态冻结写在 WHERE 里：expected 写什么都改不动 CONFIRMED 的记录").isFalse();
        assertThat(store.find("MSG-1").orElseThrow().state()).isEqualTo(LocalMessageState.CONFIRMED);
    }

    @Test
    @DisplayName("延迟消息：broker 受理即 CONFIRMED，绝不能停在 SENT")
    void delayedMessageIsConfirmedOnBrokerAcceptance() {
        JdbcLocalMessageStore store = store(unitOfWork);
        store.enqueue(initial("MSG-1", "SO-1")); // delayLevel = 30 分钟

        assertThat(store.advance("MSG-1", LocalMessageState.INIT,
                store.find("MSG-1").orElseThrow().acceptedByBroker(T0, T0.plusSeconds(30)))).isTrue();

        assertThat(store.countOf(LocalMessageState.SENT))
                .as("延迟消息若停在 SENT，中继会判它没送达并按退避重投 ——"
                        + "于是'30 分钟后才关单'变成'立刻关单一串'")
                .isZero();
        assertThat(store.countOf(LocalMessageState.CONFIRMED)).isEqualTo(1L);
        assertThat(store.selectDue(T0.plusSeconds(3600), 10))
                .as("已确认的延迟消息不再需要重投").isEmpty();
    }

    // ------------------------------------------------------------------
    // 同一个事务（本次改动真正要证明的东西）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("同事务：订单插入失败 → 库存与关单消息一起回滚（本地消息表机制的立足点）")
    void orderInsertFailureRollsBackStockAndMessageInOneTransaction() {
        JdbcOrderRepository orders = new JdbcOrderRepository(unitOfWork, NAMESPACE);
        JdbcStockRepository stock = new JdbcStockRepository(unitOfWork, NAMESPACE);
        JdbcLocalMessageStore messages = store(unitOfWork);

        stock.seedIfAbsent("SKU-A", 100);
        // 先占掉 SO-1 这个订单号，让事务里的那次插入必然撞主键 ——
        // 用"业务上真会发生"的失败（订单号重复）来触发整体回滚，而不是 new RuntimeException 模拟。
        orders.insert(OrderRecord.created("SO-1", "U-1", "SKU-A", 1, 100L, T0));

        assertThatThrownBy(() -> unitOfWork.inTransaction(() -> {
            // 写入顺序与 OrderTransactionExecutor 的原子路径一致：库存 → 关单消息 → 订单
            SkuStock current = stock.findForUpdate("SKU-A").orElseThrow();
            stock.save(new SkuStock(current.skuId(), current.total(), current.reserved() + 1));
            messages.enqueue(initial("MSG-1", "SO-1"));
            orders.insert(OrderRecord.created("SO-1", "U-1", "SKU-A", 1, 100L, T0)); // ← 撞主键
            return null;
        })).isInstanceOf(IllegalStateException.class).hasMessageContaining("订单号已存在");

        // 三处写入必须"要么都在，要么都不在" —— 这里逐条验尸：前两处必须没留下痕迹
        assertThat(stock.find("SKU-A").orElseThrow().reserved())
                .as("库存预扣必须随事务一起回滚（否则这一单白占一件货）").isZero();
        assertThat(messages.count())
                .as("关单消息必须随事务一起回滚（否则会有一条指向不存在订单的关单消息）").isZero();
        assertThat(orders.count())
                .as("订单表里只该有预置的那一条").isEqualTo(1);
        assertThat(unitOfWork.stats().rollbackAttempts())
                .as("回滚必须真的发生过，而不是'看起来没写进去'").isEqualTo(1L);
    }

    @Test
    @DisplayName("同事务：成功路径三处写入一起提交，且中继下一轮就能捞到那条消息")
    void successfulTransactionCommitsAllThreeWritesTogether() {
        JdbcOrderRepository orders = new JdbcOrderRepository(unitOfWork, NAMESPACE);
        JdbcStockRepository stock = new JdbcStockRepository(unitOfWork, NAMESPACE);
        JdbcLocalMessageStore messages = store(unitOfWork);
        stock.seedIfAbsent("SKU-A", 100);

        unitOfWork.inTransaction(() -> {
            SkuStock current = stock.findForUpdate("SKU-A").orElseThrow();
            stock.save(new SkuStock(current.skuId(), current.total(), current.reserved() + 2));
            return messages.enqueue(initial("MSG-1", "SO-1"));
        });
        orders.insert(OrderRecord.created("SO-1", "U-1", "SKU-A", 2, 100L, T0));

        assertThat(stock.find("SKU-A").orElseThrow().reserved()).isEqualTo(2);
        assertThat(messages.countOf(LocalMessageState.INIT)).isEqualTo(1L);
        assertThat(unitOfWork.stats().committed()).isEqualTo(1L);
        // 提交之后中继才看得到它 —— 投递与业务事务的先后关系由此固定
        assertThat(messages.selectDue(T0, 10)).extracting(LocalMessage::messageId).containsExactly("MSG-1");
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    private JdbcLocalMessageStore store(JdbcUnitOfWork unitOfWork) {
        return new JdbcLocalMessageStore(unitOfWork, NAMESPACE, CLOCK);
    }

    private static LocalMessage initial(String messageId, String bizKey) {
        return LocalMessage.initial(messageId, "ORDER_TIMEOUT", bizKey,
                "{\"orderId\":\"" + bizKey + "\"}", DelayLevel.MINUTES_30, 5, T0);
    }

    /**
     * 普通（不延迟）消息。
     *
     * <p>它与 {@link #initial} 的差别不是"delayLevel 填了几"，而是<b>受理之后去哪</b>：
     * 延迟消息受理即 {@code CONFIRMED}（生效在几十分钟后的消费者那边），
     * 普通消息停在 {@code SENT} 等下游确认。两条分支必须各有一个用例 ——
     * 它们是同一个方法里靠 {@code delayed()} 分出来的两种命运。
     */
    private static LocalMessage plain(String messageId, String bizKey, Instant nextAttemptAt) {
        return new LocalMessage(messageId, "ORDER_TIMEOUT", bizKey,
                "{\"orderId\":\"" + bizKey + "\"}", LocalMessage.NO_DELAY, LocalMessageState.INIT,
                0, 5, nextAttemptAt, null, T0, T0);
    }

    private HikariDataSource pool() {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(jdbcUrl());
        config.setUsername(username());
        config.setPassword(password());
        config.setMaximumPoolSize(4);
        config.setPoolName("tradehub-it-" + dialect().id());
        // 与生产装配同形：隔离级别由方言给（见 SqlDialect#transactionIsolation）。
        config.setTransactionIsolation(dialect().transactionIsolation());
        return new HikariDataSource(config);
    }

    /**
     * 绕过仓储层直接对库执行一条写语句。
     *
     * <p>它存在的唯一理由是<b>碰得到数据库自己的约束</b>：仓储层前面站着领域层，
     * 而契约测试里有一类断言要问的恰恰是"领域层被绕过之后还剩什么"。
     * 走仓储 API 是问不到这个问题的（见 {@code stockRepositoryRoundTripAndLockRead} 里的实测）。
     *
     * <p><b>不吞、也不包异常</b>：调用方要的就是数据库原样抛出的那个 {@link SQLException}。
     * 这里曾经写成"包成 IllegalStateException 再抛"，于是断言只能写成
     * {@code isInstanceOf(IllegalStateException.class)} —— 而那正好和仓储层翻译异常的
     * 行为撞在一起，"是数据库拒的"与"是仓储层翻译的"就分不出来了。
     * 让检查异常原样穿出去（{@code assertThatThrownBy} 的 lambda 允许抛检查异常），
     * 断言里的 {@code SQLException} 才是<b>只可能来自数据库</b>的证据。
     */
    private void rawExecute(String sql) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.executeUpdate(sql);
        }
    }

    /**
     * 命名空间里现有的表。
     *
     * <p>{@code information_schema.tables} 这一句在 PG 与 MySQL 上<b>逐字相同</b>
     * （两边的列名都是 {@code table_schema} / {@code table_name}）——
     * 这是本类里唯一一处"不用方言就能两边跑"的取证语句，所以特意留在这里当对照。
     */
    private Set<String> tableNames() {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(
                     "SELECT table_name FROM information_schema.tables WHERE table_schema = ?")) {
            ps.setString(1, NAMESPACE);
            try (ResultSet rs = ps.executeQuery()) {
                Set<String> names = new HashSet<>();
                while (rs.next()) {
                    names.add(rs.getString(1));
                }
                return names;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("读取 information_schema 失败：" + e.getMessage(), e);
        }
    }
}
