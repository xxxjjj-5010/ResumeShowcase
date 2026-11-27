package com.tradehub.app.storage.jdbc;

import com.tradehub.domain.order.OrderNoGenerator;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 跨引擎搬家（#25-12）：<b>源是 PostgreSQL、目标是 MySQL</b>，一次把分表搬过去。
 *
 * <h2>它推掉的是哪一条边界</h2>
 * #25-11 交付 {@link OrderShardMigrator} 时，如实写着：
 * <i>「本类只对两侧同一种方言负责。跨方言迁移（PG → MySQL）还有类型映射、排序规则、
 * {@code timestamptz} ↔ {@code datetime(6)} 精度这些独立问题」</i>。
 * 本类就是那三个问题的实验场 —— 而实验的结论是：三个里有两个<b>本来就不存在</b>
 * （类型映射在 #25-9 收进 {@link SqlDialect} 时就做完了；排序规则不参与指纹），
 * 只有精度需要真的去量。逐条推导见 {@link OrderShardMigrator} 的类注释。
 *
 * <h2>源侧为什么是"朴素的 PG"，而不是再包一层 ShardingSphere</h2>
 * 本轮<b>唯一</b>要回答的问题是"跨方言对不对"。把 PG 侧也套上分片装配，
 * 失败就无法单独归因了 —— 可能是方言，也可能是 PG 侧的路由。
 * 而"PG 上的分片路由是对的"这件事<b>另有证据</b>（{@code ShardingRoutingIntegrationTest}），
 * 不需要在这里再证一遍。所以源侧刻意只做一件朴素的事：建表、插行、读回来。
 *
 * <h2>两个库都是真的，而且<b>名字刻意不同</b></h2>
 * PG 侧是一个 schema（{@code tradehub_xmig_src}，活在 {@code agenthub} 库里），
 * MySQL 侧是一个 database（{@code tradehub_xmig_dst}）。
 * 这顺带验证了工具那条"不假设两侧库名相同"的性质 —— PG 的 schema 与 MySQL 的 database
 * 在隔离粒度上本来就不是一回事（见 {@link SqlDialect} 差异表第 1 条）。
 *
 * <h2>它需要什么</h2>
 * 一个 PostgreSQL 16（本机 {@code hub-postgres}，5432）与一个 MySQL 8.4
 * （本机 {@code hub-mysql}，3306）。任一侧连不上时整类 Skipped，
 * 原因会落在 surefire 报告里。两个库名都被本类独占（{@code tradehub_xmig_*} 全仓只有这一处引用）。
 */
@DisplayName("跨引擎搬家：真 PG → 真 MySQL（#25-12）")
class OrderShardMigratorCrossEngineIntegrationTest {

    /** 源：PG 里的一个 schema。整个 schema 由本类独占（@BeforeAll 会先把它删掉重来）。 */
    private static final String PG_SCHEMA = "tradehub_xmig_src";

    /** 目标：MySQL 里的一个 database。 */
    private static final String MY_SCHEMA = "tradehub_xmig_dst";

    private static final int TARGET_INDEX = 1;

    /** 与生产装配同规格（见 TradeOrderConfiguration#SHARD_SPEC）。 */
    private static final OrderNoGenerator.ShardSpec SPEC = new OrderNoGenerator.ShardSpec(2, 2);

    private static final String PG_URL = System.getProperty("tradehub.pg.url",
            "jdbc:postgresql://localhost:5432/agenthub");
    private static final String PG_USER = System.getProperty("tradehub.pg.user", "hub");
    private static final String PG_PASSWORD = System.getProperty("tradehub.pg.password", "hub123456");

    private static final String MY_HOST = System.getProperty("tradehub.mysql.host", "localhost");
    private static final int MY_PORT = Integer.parseInt(
            System.getProperty("tradehub.mysql.port", "3306"));
    private static final String MY_USER = System.getProperty("tradehub.mysql.user", "hub");
    private static final String MY_PASSWORD = System.getProperty("tradehub.mysql.password", "hub123456");

    /** 播种的基础时刻：<b>刻意带微秒</b>（微秒是两侧时间列都能存住的最小精度）。 */
    private static final Instant SEED_BASE = Instant.parse("2026-10-08T03:17:09.123456Z");

    /** 本次运行的订单号时间戳前缀（17 位）：订单号必须是 22 位纯数字。 */
    private static final String ORDER_ID_RUN_STAMP = DateTimeFormatter.ofPattern("yyyyMMddHHmmssSSS")
            .format(Instant.now().atZone(ZoneId.of("Asia/Shanghai")));

    private static final AtomicInteger SEQ = new AtomicInteger();

    private static HikariDataSource pgPool;
    private static HikariDataSource myPool;

    private static String unavailableReason;

    // ------------------------------------------------------------------
    // 装配
    // ------------------------------------------------------------------

    @BeforeAll
    static void probeAndPrepare() throws SQLException {
        DriverManager.setLoginTimeout(3);

        try (Connection ignored = DriverManager.getConnection(PG_URL, PG_USER, PG_PASSWORD)) {
            // 只为探测可达性；下面的连接池会重新连。
            assertThat(ignored.isClosed()).isFalse();
        } catch (SQLException e) {
            unavailableReason = "PostgreSQL 不可达（" + PG_URL + "），跳过跨引擎搬家集成测试。"
                    + "本机起库方式见 E:\\Projects\\infra\\README.md。原因：" + e.getMessage();
            return;
        }

        try (Connection admin = DriverManager.getConnection(mysqlAdminUrl(), MY_USER, MY_PASSWORD);
             Statement statement = admin.createStatement()) {
            // 目标库：删掉重来，保证"源是干净的、目标也是干净的"这条基准不靠记忆。
            // （建库语句由方言给，字符集与排序规则因此是钉死的 utf8mb4_bin —— 见用例 3。）
            statement.execute(SqlDialect.MYSQL.dropNamespace(MY_SCHEMA));
            statement.execute(SqlDialect.MYSQL.createNamespace(MY_SCHEMA));
        } catch (SQLException e) {
            unavailableReason = "MySQL 不可达（" + mysqlAdminUrl() + "），跳过跨引擎搬家集成测试。"
                    + "本机起库方式见 E:\\Projects\\infra\\README.md（第十一节）。原因：" + e.getMessage();
            return;
        }

        pgPool = pool(SqlDialect.POSTGRES, PG_URL, "xmig-pg");
        myPool = pool(SqlDialect.MYSQL, mysqlUrl(MY_SCHEMA), "xmig-mysql");

        try (Connection connection = pgPool.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute(SqlDialect.POSTGRES.dropNamespace(PG_SCHEMA));
        }
    }

    private static String mysqlAdminUrl() {
        return "jdbc:mysql://" + MY_HOST + ":" + MY_PORT + "/";
    }

    private static String mysqlUrl(String schema) {
        return "jdbc:mysql://" + MY_HOST + ":" + MY_PORT + "/" + schema;
    }

    private static HikariDataSource pool(SqlDialect dialect, String jdbcUrl, String name) {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(jdbcUrl);
        config.setUsername(dialect == SqlDialect.POSTGRES ? PG_USER : MY_USER);
        config.setPassword(dialect == SqlDialect.POSTGRES ? PG_PASSWORD : MY_PASSWORD);
        // 迁移时一张表上会同时借源/目标各一条连接；池上限 4 是留给这段重叠的。
        config.setMaximumPoolSize(4);
        config.setPoolName(name);
        config.setTransactionIsolation(dialect.transactionIsolation());
        return new HikariDataSource(config);
    }

    private static TradeSchemaInitializer pgInitializer() {
        // 不给库下标 = 不分库：4 张分表全在这一个 PG schema 里（源侧的默认形态）。
        return new TradeSchemaInitializer(pgPool, PG_SCHEMA, SPEC, SqlDialect.POSTGRES);
    }

    private static TradeSchemaInitializer myInitializer() {
        // 库下标 1 = 只建属于它的那两张分表（目标侧的真分库形态）。
        return new TradeSchemaInitializer(myPool, MY_SCHEMA, SPEC, SqlDialect.MYSQL, TARGET_INDEX);
    }

    @AfterAll
    static void closePools() {
        // Arrays.asList 而不是 List.of —— 见 §3.36 缺陷 127（List.of 不收 null）。
        for (HikariDataSource p : java.util.Arrays.asList(myPool, pgPool)) {
            if (p != null) {
                p.close();
            }
        }
    }

    /**
     * 每一例开始前都把两侧<b>重建 + 清空</b>，并<b>当场断言基准是零</b>。
     *
     * <p>重建这一步不只是"清数据"：用例 5 会 {@code DROP TABLE}，
     * 而幂等 DDL（{@code CREATE TABLE IF NOT EXISTS}）正好能把它们建回来。
     * 用同一份生产 DDL 做恢复，比在测试里另写一遍 CREATE 更不容易漂移。
     *
     * <p>基准断言的理由与本工程其它集成测试一致：本类的断言全是<b>绝对行数</b>（2 / 1 / 3 行），
     * 而残留会让它们变成一个假基准 —— 第一次跑绿、第二次跑红，且红的原因与迁移无关。
     */
    @BeforeEach
    void resetBothSides() throws SQLException {
        Assumptions.assumeTrue(unavailableReason == null, unavailableReason);

        pgInitializer().initialize();
        myInitializer().initialize();

        clearOrders(pgPool, PG_SCHEMA, SqlDialect.POSTGRES);
        clearOrders(myPool, MY_SCHEMA, SqlDialect.MYSQL);

        assertThat(orderCounts(pgPool, PG_SCHEMA, SqlDialect.POSTGRES))
                .as("清理之后源库必须是空的（残留会让后面的绝对行数断言失去意义）")
                .containsOnly(0L);
        assertThat(orderCounts(myPool, MY_SCHEMA, SqlDialect.MYSQL))
                .as("清理之后目标库必须是空的").containsOnly(0L);
    }

    // ------------------------------------------------------------------
    // 1. ★ 核心：搬得对，而且判据跨方言成立
    // ------------------------------------------------------------------

    @Test
    @DisplayName("★ 跨引擎只搬库下标 1 的两张表，两侧行数与 SHA-256 指纹都相同；源侧一行不少")
    void crossEngineMoveKeepsRowCountsAndFingerprints() throws SQLException {
        // 前提取证：源是 PG 上的默认形态（4 张分表都在一个 schema 里），
        // 目标是 MySQL 上只剩库下标 1 的两张。这两句话若只写在注释里，就是假设而不是事实。
        assertThat(tablesOn(pgPool, PG_SCHEMA))
                .as("源（PG）必须是默认形态：4 张分表全在这一个 schema 里")
                .contains("trade_order_0_0", "trade_order_0_1", "trade_order_1_0", "trade_order_1_1");
        assertThat(tablesOn(myPool, MY_SCHEMA))
                .as("目标（MySQL）必须只有库下标 1 的两张表")
                .containsExactlyInAnyOrder("trade_order_1_0", "trade_order_1_1");

        seedAllGenes(2);

        // 页大小 1：故意让每张表都要翻好几页 —— keyset 分页的连续性因此真的被走到。
        OrderShardMigrator.MigrationReport report = migrator(1).migrate();
        System.out.println("[跨引擎实测] 读侧方言=" + SqlDialect.POSTGRES.id()
                + "，写侧方言=" + SqlDialect.MYSQL.id());
        System.out.println("[跨引擎实测] " + report.describe());

        assertThat(report.clean()).as("跨引擎搬迁必须通过校验：%s", report.describe()).isTrue();
        assertThat(report.copies()).extracting(OrderShardMigrator.CopyCounts::table)
                .containsExactly("trade_order_1_0", "trade_order_1_1");

        // ★ 指纹"相同"这件事必须被断言到<b>形状</b>上。
        //   若某一侧返回 null、或返回空串，"两个字串相等"也可能成立 ——
        //   那是一个看起来通过的假绿，而它会把整条跨方言结论一起变成假的。
        assertThat(report.verifications()).allSatisfy(verification -> {
            assertThat(verification.sourceFingerprint())
                    .as("%s 源侧（PG）指纹必须是 64 位十六进制", verification.table())
                    .hasSize(64).matches("[0-9a-f]{64}");
            assertThat(verification.targetFingerprint())
                    .as("%s：跨方言的两个指纹必须相同 —— 这是本轮唯一的核心结论", verification.table())
                    .isEqualTo(verification.sourceFingerprint());
        });

        assertThat(countAll(myPool, MY_SCHEMA, "trade_order_1_0")).isEqualTo(2L);
        assertThat(countAll(myPool, MY_SCHEMA, "trade_order_1_1")).isEqualTo(2L);

        // 源侧一行不少（"切应用之前可以随时回滚"的物质基础）；库下标 0 的表没被碰。
        assertThat(countAll(pgPool, PG_SCHEMA, "trade_order_0_0")).isEqualTo(2L);
        assertThat(countAll(pgPool, PG_SCHEMA, "trade_order_0_1")).isEqualTo(2L);
        assertThat(countAll(pgPool, PG_SCHEMA, "trade_order_1_0")).isEqualTo(2L);
        assertThat(countAll(pgPool, PG_SCHEMA, "trade_order_1_1")).isEqualTo(2L);

        // 目标库上不存在库下标 0 的表 —— 不是"表在但没搬"，是连表都没有：
        // 没有影子表可以让人从库侧误读。
        assertThat(tablesOn(myPool, MY_SCHEMA)).containsExactlyInAnyOrder(
                "trade_order_1_0", "trade_order_1_1");
    }

    // ------------------------------------------------------------------
    // 2. ★ 精度：跨得过，而且真的进指纹
    // ------------------------------------------------------------------

    @Test
    @DisplayName("★ 微秒原样越过 PG → MySQL；而把目标那一行的时刻改掉 1 微秒，必须报「行数相同但指纹不同」")
    void oneMicrosecondDifferenceIsCaughtEvenThoughRowCountsMatch() throws SQLException {
        String table = "trade_order_1_0";
        String orderId = orderNo(2, 0);
        insertPgOrder(table, orderId, "u-precision", "SKU-P", 1, 100L, SEED_BASE);

        assertThat(migrator(100).migrate().clean())
                .as("微秒必须原样越过：若在写 MySQL 时被截成毫秒，这一次就已经不一致了")
                .isTrue();

        // 反例：只改目标库那一行的时刻，改 1 微秒。行数一点没变。
        try (Connection connection = myPool.getConnection();
             Statement statement = connection.createStatement()) {
            int updated = statement.executeUpdate("UPDATE " + MY_SCHEMA + "." + table
                    + " SET created_at = DATE_SUB(created_at, INTERVAL 1 MICROSECOND)"
                    + " WHERE order_id = '" + orderId + "'");
            assertThat(updated).as("必须真的改到 1 行，否则这条用例什么也没验").isEqualTo(1);
        }

        OrderShardMigrator.TableVerification verification = verificationOf(migrator(100).verify(), table);
        System.out.println("[跨引擎实测-1 微秒] " + verification.describe());

        assertThat(verification.sourceRows()).isEqualTo(verification.targetRows());
        assertThat(verification.rowDelta())
                .as("行数一模一样 —— 所以这 1 微秒<b>只能</b>靠指纹发现").isZero();
        assertThat(verification.consistent()).isFalse();
        assertThat(verification.sourceFingerprint()).isNotEqualTo(verification.targetFingerprint());
    }

    // ------------------------------------------------------------------
    // 3. ★ 排序规则：判据不受它影响，但"被抹平"必须被断言看见
    // ------------------------------------------------------------------

    @Test
    @DisplayName("★ 大小写不同的两个 sku_id 原样落地，且目标库仍是逐字节比较（大小写不会被抹平）")
    void caseDifferenceSurvivesAndTheTargetIsStillByteWise() throws SQLException {
        String table = "trade_order_1_0";
        insertPgOrder(table, orderNo(2, 0), "u-case", "SKU-Abc", 1, 100L, SEED_BASE);
        insertPgOrder(table, orderNo(2, 1), "u-case", "SKU-ABC", 1, 100L, SEED_BASE.plusNanos(1_000));

        assertThat(migrator(100).migrate().clean()).isTrue();

        // ★ 这条断言必须直接落在"库里读出来的值"上，因为指纹抓不到这种错：
        //   若中间某层把大小写抹平了，两侧都会被同样地抹平 → 指纹<b>照样相同</b>。
        //   这正是一个"判据看不见的静默错误"，所以只能直接看值。
        assertThat(skuIds(myPool, MY_SCHEMA, table))
                .as("两个 sku_id 必须逐字节原样落到 MySQL")
                .containsExactly("SKU-Abc", "SKU-ABC");

        // 并且目标库自己的比较行为仍必须是逐字节的：
        // 落到 utf8mb4_0900_ai_ci（大小写不敏感）时，这一句会命中 2 行。
        assertThat(countWhereSkuEquals(myPool, MY_SCHEMA, table, "SKU-ABC"))
                .as("utf8mb4_bin 下只该命中 1 行；命中 2 行说明目标库落到了 _ai_ci —— "
                        + "而那会把「SKU 不存在」变成「命中」")
                .isEqualTo(1L);
    }

    // ------------------------------------------------------------------
    // 4. 幂等：跨引擎同样成立，而且两侧方言的返回值语义一致
    // ------------------------------------------------------------------

    @Test
    @DisplayName("★ 跨引擎重跑幂等：第二遍扫过同样的行、插入 0 行、忽略全部（INSERT IGNORE 与 ON CONFLICT 同语义）")
    void rerunAcrossEnginesIsIdempotent() throws SQLException {
        seedAllGenes(2);
        assertThat(migrator(100).migrate().clean()).isTrue();

        OrderShardMigrator.MigrationReport second = migrator(100).migrate();
        System.out.println("[跨引擎实测-重跑] " + second.describe());

        assertThat(second.clean()).as("重跑之后仍必须一致：%s", second.describe()).isTrue();
        // ★ 这三个数同时成立，说明两侧的"忽略冲突"在本工具眼里是同一个语义：
        //   写侧是 MySQL 的 INSERT IGNORE，而它报告的 affected=0 与 PG 的
        //   ON CONFLICT DO NOTHING 一致 —— 于是"被忽略"这个计数跨方言仍然读得懂。
        //   如果它报 1（Connector/J 设了 CLIENT_FOUND_ROWS 时会那样），
        //   这里会变成 inserted=2，而校验仍然"通过" —— 一个数字上看起来搬了两遍的假象。
        assertThat(second.copies()).allSatisfy(copy -> {
            assertThat(copy.scanned()).as("%s 第二遍仍会扫过全部行", copy.table()).isEqualTo(2L);
            assertThat(copy.inserted()).as("%s 第二遍不该插入任何一行", copy.table()).isZero();
            assertThat(copy.ignored()).as("%s 第二遍应当把 2 行都判为已存在", copy.table()).isEqualTo(2L);
        });
        assertThat(countAll(myPool, MY_SCHEMA, "trade_order_1_0")).as("重跑不该把行数翻倍").isEqualTo(2L);
    }

    // ------------------------------------------------------------------
    // 5. ★ 缺表判据：两个错误码在这一次运行里各被真实走到一次
    // ------------------------------------------------------------------

    @Test
    @DisplayName("★ 源缺表走 PG 的 42P01、目标缺表走 MySQL 的 1146；且「源缺表」绝不能被读成校验通过")
    void missingTableIsDetectedOnBothSidesWithTheirOwnErrorCodes() throws SQLException {
        seedAllGenes(2);
        try {
            // ---- 第一步：只删源侧（PG）的那一张 ----
            // 这一步刻意只删一边，因为"假的校验通过"正是这个形状：
            // 源缺表扫出 0 行 + 空摘要，而目标表建好了、也还没搬（0 行 + 同一份空摘要）——
            // 只看行数与指纹的话，两者逐字段一模一样。
            execute(pgPool, "DROP TABLE " + PG_SCHEMA + ".trade_order_1_1");

            // 顺带钉住两个入口的行为差别：migrate() 要先复制，所以源表不存在时它会直接抛。
            // 也就是说"假的校验通过"只可能从 verify() 这个<b>只读</b>入口来 ——
            // 而 verify() 恰恰是文档里写着"全是 SELECT，可以在生产上随时跑"的那一个。
            assertThatThrownBy(() -> migrator(100).migrate()).isInstanceOf(SQLException.class);
            OrderShardMigrator.TableVerification sourceMissing =
                    verificationOf(migrator(100).verify(), "trade_order_1_1");
            System.out.println("[跨引擎实测-源缺表（PG 42P01）] " + sourceMissing.describe());

            assertThat(sourceMissing.sourceExists())
                    .as("PG 的 42P01 必须被<b>源侧</b>方言认出来；认不出就会以异常形式炸掉整次校验")
                    .isFalse();
            assertThat(sourceMissing.sourceRows()).isZero();

            // ★ 本轮真正的发现（缺陷 113）：这个组合里行数与指纹<b>都分辨不出来</b> ——
            //   只有"表存在性"能挡住它。挡不住的话，verify() 会对一张源库里根本不存在的表
            //   报出「一致（0 行）」，而读的人会以为"这张表搬好了"。
            assertThat(sourceMissing.rowDelta()).as("行数差是 0 —— 这正是它骗人的地方").isZero();
            assertThat(sourceMissing.sourceFingerprint())
                    .as("空摘要也一样").isEqualTo(sourceMissing.targetFingerprint());
            assertThat(sourceMissing.consistent())
                    .as("两侧逐字段相同的两个「0 行」，唯一差别是源表在不在 —— 必须判不一致")
                    .isFalse();
            assertThat(sourceMissing.describe()).contains("表不存在");

            // ---- 第二步：把源恢复，改为删目标侧（MySQL）的那一张 ----
            pgInitializer().initialize();
            execute(myPool, "DROP TABLE " + MY_SCHEMA + ".trade_order_1_0");

            OrderShardMigrator.TableVerification targetMissing =
                    verificationOf(migrator(100).verify(), "trade_order_1_0");
            System.out.println("[跨引擎实测-目标缺表（MySQL 1146）] " + targetMissing.describe());
            assertThat(targetMissing.targetExists())
                    .as("MySQL 的 1146 必须被<b>目标侧</b>方言认出来").isFalse();
            assertThat(targetMissing.targetRows()).isZero();
        } finally {
            // 显式恢复，而不是"指望下一个测试的 setup 来收尾"—— 那种耦合看不见。
            pgInitializer().initialize();
            myInitializer().initialize();
        }

        assertThat(migrator(100).verify()).allSatisfy(verification -> {
            assertThat(verification.sourceExists())
                    .as("%s 源表应当已被恢复", verification.table()).isTrue();
            assertThat(verification.targetExists())
                    .as("%s 目标表应当已被恢复", verification.table()).isTrue();
        });
    }

    // ------------------------------------------------------------------
    // 装置
    // ------------------------------------------------------------------

    /**
     * 被测对象：<b>读侧 PG、写侧 MySQL</b>。
     *
     * <p>写法与 #25-11 的集成测试<b>只差这一个参数</b> —— 九参构造的两个方言。
     * 其余（源池/源 schema/目标池/目标 schema/库下标/规格/页大小）逐字相同，
     * 于是"跨方言"这件事在测试代码里也是单独可指的。
     */
    private static OrderShardMigrator migrator(int pageSize) {
        return new OrderShardMigrator(pgPool, PG_SCHEMA, myPool, MY_SCHEMA, TARGET_INDEX,
                SPEC, SqlDialect.POSTGRES, SqlDialect.MYSQL, pageSize);
    }

    /**
     * 往源（PG）的 4 张分表各写 {@code perGeneTable} 行。
     *
     * <p>表名由分片算术给出（{@code SPEC.locate(gene).tableName(...)}），
     * 订单号里的两位基因与之一致 —— 这样播种出来的数据与生产路由的结果<b>同形</b>，
     * 而不是"随便往某张表里塞了几行"。
     */
    private static void seedAllGenes(int perGeneTable) throws SQLException {
        for (int gene = 0; gene < SPEC.shardCount(); gene++) {
            String table = SPEC.locate(gene).tableName(TradeSchemaInitializer.TABLE_ORDER);
            for (int i = 0; i < perGeneTable; i++) {
                insertPgOrder(table, orderNo(gene, SEQ.getAndIncrement()),
                        "u" + gene, "SKU-" + gene, 1, 100L, SEED_BASE.plusNanos(i * 1_000L));
            }
        }
    }

    /**
     * 一行订单写进 PG 的某张分表。
     *
     * <p>时刻走 {@link SqlDialect#toDbInstant} 绑定 —— 与生产写入是同一句，
     * 也就是<b>不让驱动做隐式时区换算</b>。若这里手写一个字符串时间，
     * "写入侧的方言对不对"就被测试自己绕过去了。
     */
    private static void insertPgOrder(String table, String orderId, String userId, String skuId,
                                      int quantity, long amountCents, Instant createdAt) throws SQLException {
        String sql = "INSERT INTO " + PG_SCHEMA + "." + table
                + " (order_id, user_id, sku_id, quantity, amount_cents, status, created_at)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?)";
        try (Connection connection = pgPool.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, orderId);
            statement.setString(2, userId);
            statement.setString(3, skuId);
            statement.setInt(4, quantity);
            statement.setLong(5, amountCents);
            statement.setString(6, "CREATED");
            statement.setObject(7, SqlDialect.POSTGRES.toDbInstant(createdAt));
            statement.executeUpdate();
        }
    }

    /** 22 位订单号，基因位精确可控（第 18~19 位）。 */
    private static String orderNo(int gene, int seq) {
        return ORDER_ID_RUN_STAMP + String.format("%02d", gene) + String.format("%03d", seq);
    }

    private static void clearOrders(HikariDataSource pool, String schema, SqlDialect dialect)
            throws SQLException {
        for (String table : TradeSchemaInitializer.orderTableNames(SPEC)) {
            try (Connection connection = pool.getConnection();
                 Statement statement = connection.createStatement()) {
                statement.executeUpdate("DELETE FROM " + schema + "." + table);
            } catch (SQLException e) {
                // 表不存在是正常的（两个库上的分表清单本来就不一样）。
                // ★ 这里用的正是本轮新挪进方言的那条判据 —— 于是它连测试装置都在被使用。
                if (!dialect.isMissingTable(e)) {
                    throw e;
                }
            }
        }
    }

    /** 两侧"实际存在的那几张订单分表"的行数（不存在的表不计入）。 */
    private static List<Long> orderCounts(HikariDataSource pool, String schema, SqlDialect dialect)
            throws SQLException {
        List<Long> counts = new ArrayList<>();
        for (String table : TradeSchemaInitializer.orderTableNames(SPEC)) {
            try {
                counts.add(countAll(pool, schema, table));
            } catch (SQLException e) {
                if (!dialect.isMissingTable(e)) {
                    throw e;
                }
            }
        }
        return counts;
    }

    /** 一个 schema / database 里实际有哪些基本表（PG 与 MySQL 的 information_schema 这段是同形的）。 */
    private static List<String> tablesOn(HikariDataSource pool, String schema) throws SQLException {
        List<String> tables = new ArrayList<>();
        try (Connection connection = pool.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(
                     "SELECT table_name FROM information_schema.tables"
                             + " WHERE table_schema = '" + schema + "' AND table_type = 'BASE TABLE'"
                             + " ORDER BY table_name")) {
            while (rs.next()) {
                tables.add(rs.getString(1));
            }
        }
        return tables;
    }

    /** 按 {@code order_id} 顺序读出某张表的 sku_id 列。 */
    private static List<String> skuIds(HikariDataSource pool, String schema, String table)
            throws SQLException {
        List<String> skuIds = new ArrayList<>();
        try (Connection connection = pool.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(
                     "SELECT sku_id FROM " + schema + "." + table + " ORDER BY order_id")) {
            while (rs.next()) {
                skuIds.add(rs.getString(1));
            }
        }
        return skuIds;
    }

    private static long countWhereSkuEquals(HikariDataSource pool, String schema, String table,
                                            String skuId) throws SQLException {
        try (Connection connection = pool.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SELECT count(*) FROM " + schema + "." + table
                     + " WHERE sku_id = '" + skuId + "'")) {
            return rs.next() ? rs.getLong(1) : 0L;
        }
    }

    private static long countAll(HikariDataSource pool, String schema, String table) throws SQLException {
        try (Connection connection = pool.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SELECT count(*) FROM " + schema + "." + table)) {
            return rs.next() ? rs.getLong(1) : 0L;
        }
    }

    private static void execute(HikariDataSource pool, String sql) throws SQLException {
        try (Connection connection = pool.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static OrderShardMigrator.TableVerification verificationOf(
            List<OrderShardMigrator.TableVerification> verifications, String table) {
        return verifications.stream()
                .filter(verification -> table.equals(verification.table()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("校验里没有 " + table + "：" + verifications));
    }
}
