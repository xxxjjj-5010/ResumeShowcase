package com.tradehub.app.storage.jdbc;

import com.tradehub.app.config.TradeStorageProperties;
import com.tradehub.domain.order.OrderNoGenerator;
import com.tradehub.domain.order.OrderRecord;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DriverManager;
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

/**
 * 双库数据迁移（#25-11）：把「默认形态」的存量订单按库下标搬到第二个真实例上。
 *
 * <h2>它验的是一条被明确记为「未做」的边界</h2>
 * 第二十八轮把真分库跑通了，但当时如实写着：分库形态的数据是<b>从空库开始由测试写进去的</b>，
 * 存量怎么办没做。本类就是那条边界的实验。
 *
 * <h2>★ 源侧是<b>真装配</b>，不是手写 INSERT</h2>
 * 「源」这个角色由生产代码自己扮演：{@code buildShardedDataSource(srcPool, null, ...)}
 * ——也就是 {@code second-url} 没配时的<b>默认形态</b>：ShardingSphere 包着一个数据源，
 * 4 张分表都在它里面。于是"源长什么样"这件事不是测试声明出来的，
 * 而是由 {@code tablesOn(srcPool)} 当场取证（见 {@link #migrationMovesOnlyTheNonZeroShardIndexTables}）。
 * 如果源不是默认形态，迁移的前提就不成立，而那必须是在库里读出来的事实。
 *
 * <h2>★ 迁移期间的写入：不是模拟，是在迁移<b>还没返回</b>的时候真的写进去一行</h2>
 * {@link OrderShardMigrator#migrate(OrderShardMigrator.ProgressListener)} 的回调
 * 在"某张表复制完、连接已归还"之后触发。本类在那个时刻往<b>刚复制完的那张表</b>里
 * 插一行新的 —— 于是这次写入落在"已经扫过"的范围之外，而校验阶段还没开始。
 * 这就是一个双写窗口的确定形状：它不依赖线程调度的运气，但也不是"我让它失败"，
 * 写入是真的走仓储落进真库的。
 *
 * <p>工具在这里<b>必须报漂移</b>，而不是假装成功。接下去那次重跑必须正好补上那一行 ——
 * 而且是"补 1 行、跳过 3 行"，不是"全表重搬"。这两条数字对得上，
 * 才说明幂等与校验是同一个设计的两半，而不是两段互不相干的代码。
 *
 * <h2>它需要什么</h2>
 * 两个 MySQL 8.4 实例（本机：{@code hub-mysql} 在 3306、{@code hub-mysql-shard1} 在 3308，
 * 见 {@code E:\Projects\infra\docker-compose.shard1.yml}）。任一台连不上时整类 Skipped。
 */
@DisplayName("双库数据迁移：两个真 MySQL 实例之间（#25-11）")
class OrderShardMigrationIntegrationTest {

    /** 源：默认形态（4 张分表全在一个库）。这个库由本类独占。 */
    private static final String SRC_SCHEMA = "tradehub_migr_src";

    /** 目标：真分库形态里库下标 1 的那台实例。与源<b>刻意不同名</b>，理由见迁移工具类注释。 */
    private static final String DST_SCHEMA = "tradehub_migr_dst";

    private static final int TARGET_INDEX = 1;

    /** 与生产装配同规格（见 TradeOrderConfiguration#SHARD_SPEC）。 */
    private static final OrderNoGenerator.ShardSpec SPEC = new OrderNoGenerator.ShardSpec(2, 2);

    private static final String HOST = System.getProperty("tradehub.mysql.host", "localhost");
    private static final int PORT_PRIMARY = Integer.parseInt(
            System.getProperty("tradehub.mysql.port", "3306"));
    private static final int PORT_SECOND = Integer.parseInt(
            System.getProperty("tradehub.mysql.secondPort", "3308"));
    private static final String USER = System.getProperty("tradehub.mysql.user", "hub");
    private static final String PASSWORD = System.getProperty("tradehub.mysql.password", "hub123456");

    /** 本次运行的订单号时间戳前缀（17 位），见 {@code OrderNoGenerator}：订单号必须是 22 位纯数字。 */
    private static final String ORDER_ID_RUN_STAMP = DateTimeFormatter.ofPattern("yyyyMMddHHmmssSSS")
            .format(Instant.now().atZone(ZoneId.of("Asia/Shanghai")));

    private static final AtomicInteger SEQ = new AtomicInteger();

    private static HikariDataSource srcPool;
    private static HikariDataSource dstPool;

    /** 源侧的写入通道：经过 ShardingSphere 的<b>默认形态</b>装配，与生产同一段代码。 */
    private static Harness srcSharded;

    private static String unavailableReason;

    // ------------------------------------------------------------------
    // 装配
    // ------------------------------------------------------------------

    @BeforeAll
    static void probeAndPrepare() throws SQLException {
        DriverManager.setLoginTimeout(3);
        try {
            ensureDatabaseExists(PORT_PRIMARY, SRC_SCHEMA);
            ensureDatabaseExists(PORT_SECOND, DST_SCHEMA);
        } catch (SQLException e) {
            unavailableReason = "MySQL 不可达（" + HOST + ":" + PORT_PRIMARY + " 或 :" + PORT_SECOND
                    + "），跳过双库迁移集成测试。本机起库方式见 E:\\Projects\\infra\\README.md（第十一节）。"
                    + "原因：" + e.getMessage();
            return;
        }

        srcPool = pool(PORT_PRIMARY, SRC_SCHEMA, "migr-src");
        dstPool = pool(PORT_SECOND, DST_SCHEMA, "migr-dst");

        // 源：**默认形态** —— 4 张分表 + 6 张规则之外的表，全在这一个库里。
        // 用四参构造（不给库下标）正是"不分库"的建表形态。
        new TradeSchemaInitializer(srcPool, SRC_SCHEMA, SPEC, SqlDialect.MYSQL).initialize();
        // 目标：真分库形态里库下标 1 的那台 —— 只有属于它的两张分表。
        new TradeSchemaInitializer(dstPool, DST_SCHEMA, SPEC, SqlDialect.MYSQL, TARGET_INDEX).initialize();

        DataSource srcShardedDataSource = new ShardingDataSourceConfiguration().buildShardedDataSource(
                srcPool, null, SPEC, storageProperties(), SqlDialect.MYSQL,
                new TradeSchemaInitializer(srcPool, SRC_SCHEMA, SPEC, SqlDialect.MYSQL, 0));
        srcSharded = harness(srcShardedDataSource, SRC_SCHEMA);
    }

    private static void ensureDatabaseExists(int port, String schema) throws SQLException {
        try (Connection admin = DriverManager.getConnection(url(port, ""), USER, PASSWORD);
             Statement statement = admin.createStatement()) {
            statement.execute("CREATE DATABASE IF NOT EXISTS " + schema
                    + " DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin");
        }
    }

    private static String url(int port, String schema) {
        return "jdbc:mysql://" + HOST + ":" + port + "/" + schema;
    }

    private static HikariDataSource pool(int port, String schema, String name) {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(url(port, schema));
        config.setUsername(USER);
        config.setPassword(PASSWORD);
        // 迁移工具在一张表上会同时借源/目标各一条连接，而回调里还要再借一条来写入 ——
        // 池上限 4 是留给这段重叠的，不是随手写的。
        config.setMaximumPoolSize(4);
        config.setPoolName(name);
        config.setTransactionIsolation(SqlDialect.MYSQL.transactionIsolation());
        return new HikariDataSource(config);
    }

    private static TradeStorageProperties storageProperties() {
        return new TradeStorageProperties(true, url(PORT_PRIMARY, SRC_SCHEMA), USER, PASSWORD,
                SRC_SCHEMA, 4, true);
    }

    private static Harness harness(DataSource dataSource, String schema) {
        JdbcUnitOfWork unitOfWork = new JdbcUnitOfWork(dataSource, SqlDialect.MYSQL);
        return new Harness(unitOfWork, new JdbcOrderRepository(unitOfWork, schema));
    }

    @AfterAll
    static void closePools() {
        // Arrays.asList 而不是 List.of —— 见 §3.36 缺陷 127（List.of 不收 null）。
        for (HikariDataSource p : java.util.Arrays.asList(srcPool, dstPool)) {
            if (p != null) {
                p.close();
            }
        }
    }

    @BeforeEach
    void cleanUp() throws SQLException {
        Assumptions.assumeTrue(unavailableReason == null, unavailableReason);
        clearAllOrders(srcPool, SRC_SCHEMA);
        clearAllOrders(dstPool, DST_SCHEMA);

        // ★ 基准必须是零，而且这件事要**当场断言**，不能靠"我记得清过了"。
        //   本类的断言全是绝对行数（2 / 3 / 4 行），而"上一次运行留下的行"会让它们
        //   变成一个假基准：第一次跑绿、第二次跑红，而红的原因与迁移毫无关系。
        //   本工程的纪律是"基准不稳，差值就没有意义"—— 这里把基准本身变成一条断言。
        assertThat(orderCounts(srcPool, SRC_SCHEMA))
                .as("清理之后源库必须是空的（残留会让后面的绝对行数断言失去意义）")
                .containsOnly(0L);
        assertThat(orderCounts(dstPool, DST_SCHEMA))
                .as("清理之后目标库必须是空的").containsOnly(0L);
    }

    /**
     * 清空源/目标库里<b>全部</b>订单行（不是"只清本次运行写的那批"）。
     *
     * <h2>为什么这里不能用「本次运行的时间戳前缀」那一招</h2>
     * 同一个包里的 {@code ShardingTwoDataSourceIntegrationTest} 用的是按运行前缀删，
     * 而且那里是对的 —— 因为它的断言几乎全是「<b>某一行</b>在不在」，
     * 上一次运行留下的行不会影响结论。
     *
     * <p>本类的断言是<b>绝对行数</b>（"扫过 2 行"、"插入 1 行"），于是"只清本次运行"
     * 就留下了一个跨运行的漏洞：{@code ORDER_ID_RUN_STAMP} <b>每次 JVM 启动都不同</b>，
     * 所以上一次运行写在库里的行永远不会被清掉，而这次的行数是"上次的 + 这次的"。
     * <b>这条不是推测</b>：本类第二次运行就是这么红的（源库 5 行、目标库 3 行，
     * 而这次只播了 2 行）—— 那是上一轮留下的 3 行叠上来的。所以这里改为清空整表，
     * 它的前提是两个库<b>由本类独占</b>（库名 {@code tradehub_migr_*} 全仓只有这一处引用）。
     */
    private static void clearAllOrders(HikariDataSource pool, String schema) throws SQLException {
        for (String table : TradeSchemaInitializer.orderTableNames(SPEC)) {
            try (Connection connection = pool.getConnection();
                 Statement statement = connection.createStatement()) {
                statement.executeUpdate("DELETE FROM " + schema + "." + table);
            } catch (SQLException e) {
                if (e.getErrorCode() != 1146) {
                    throw e;
                }
                // 表不存在 → 这个库本来就没有这张表（两个库上的分表清单本来就不一样，
                // 由 migrationMovesOnlyTheNonZeroShardIndexTables 取证）。
            }
        }
    }

    /** 两个库里"实际存在的那几张订单分表"的行数（不存在的表不计入）。 */
    private static List<Long> orderCounts(HikariDataSource pool, String schema) throws SQLException {
        List<Long> counts = new ArrayList<>();
        for (String table : TradeSchemaInitializer.orderTableNames(SPEC)) {
            try {
                counts.add(countAll(pool, schema, table));
            } catch (SQLException e) {
                if (e.getErrorCode() != 1146) {
                    throw e;
                }
            }
        }
        return counts;
    }

    // ------------------------------------------------------------------
    // 1. 搬什么：只有库下标 >= 1 的表
    // ------------------------------------------------------------------

    @Test
    @DisplayName("★ 只搬库下标 1 的两张表；库下标 0 的行一行不动，源表也一行不少（可回滚）")
    void migrationMovesOnlyTheNonZeroShardIndexTables() throws SQLException {
        // 前提取证：源库上真的有 4 张分表。这句话若只是写在文档里，
        // 「源是默认形态」就成了一个假设 —— 而整条迁移的合法性都压在它上面。
        assertThat(tablesOn(srcPool, SRC_SCHEMA))
                .as("源库必须是默认形态：4 张分表全在这一个库里")
                .contains("trade_order_0_0", "trade_order_0_1", "trade_order_1_0", "trade_order_1_1");
        assertThat(tablesOn(dstPool, DST_SCHEMA))
                .as("目标库必须只有库下标 1 的两张表")
                .containsExactlyInAnyOrder("trade_order_1_0", "trade_order_1_1");

        seedAllGenes(2);

        OrderShardMigrator migrator = migrator(1); // 页大小 1：故意让每张表都要翻好几页
        assertThat(migrator.tablesToMove()).containsExactly("trade_order_1_0", "trade_order_1_1");

        OrderShardMigrator.MigrationReport report = migrator.migrate();
        System.out.println("[迁移实测] " + report.describe());

        assertThat(report.clean()).as("搬迁必须通过校验：%s", report.describe()).isTrue();
        // 复制计数只认那两张表 —— 若实现顺手把库下标 0 的表也搬了，这里会多出两条。
        assertThat(report.copies()).extracting(OrderShardMigrator.CopyCounts::table)
                .containsExactly("trade_order_1_0", "trade_order_1_1");
        assertThat(report.copies()).allSatisfy(copy ->
                assertThat(copy.inserted()).as("%s 的插入行数", copy.table()).isEqualTo(2L));

        // 目标库：两张表各 2 行。
        assertThat(countAll(dstPool, DST_SCHEMA, "trade_order_1_0")).isEqualTo(2L);
        assertThat(countAll(dstPool, DST_SCHEMA, "trade_order_1_1")).isEqualTo(2L);
        // ★ 库下标 0 的订单号在目标库上必须是 0 —— 而且不是"表在但没搬"，
        //   是那两张表<b>根本不存在</b>：没有影子表可以让人从库侧误读。
        assertThat(dstOrdersWithPrefix("trade_order_0_")).isZero();

        // ★ 源表一行不少：这是"切应用之前可以随时回滚"的物质基础。
        //   代价同样要认：搬完之后主库上留着两张已经搬走的表（见工具类注释 ④）。
        assertThat(countAll(srcPool, SRC_SCHEMA, "trade_order_0_0")).isEqualTo(2L);
        assertThat(countAll(srcPool, SRC_SCHEMA, "trade_order_0_1")).isEqualTo(2L);
        assertThat(countAll(srcPool, SRC_SCHEMA, "trade_order_1_0")).isEqualTo(2L);
        assertThat(countAll(srcPool, SRC_SCHEMA, "trade_order_1_1")).isEqualTo(2L);
    }

    // ------------------------------------------------------------------
    // 2. 校验可以单独跑：它不是 migrate 的返回值的一部分
    // ------------------------------------------------------------------

    @Test
    @DisplayName("★ 只跑校验也能判：没搬之前报漂移，搬完之后报干净（全是 SELECT，可在生产随时跑）")
    void verificationAloneDetectsAnUnmigratedSource() throws SQLException {
        seedAllGenes(2);

        List<OrderShardMigrator.TableVerification> before = migrator(100).verify();
        System.out.println("[迁移实测-只校验] " + before.get(0).describe() + " / " + before.get(1).describe());

        assertThat(before).allSatisfy(verification -> {
            assertThat(verification.consistent()).as("%s 还没搬，不该判一致", verification.table()).isFalse();
            assertThat(verification.sourceRows()).as("源侧有 2 行").isEqualTo(2L);
            assertThat(verification.targetRows()).as("目标侧还是空的").isZero();
            // 表在、只是空 —— 与"表不存在"是两件事，这里必须是前者。
            assertThat(verification.targetExists()).as("目标表是建好的，只是没有数据").isTrue();
        });

        assertThat(migrator(100).migrate().clean()).isTrue();
        assertThat(migrator(100).verify()).allSatisfy(verification ->
                assertThat(verification.consistent()).isTrue());
    }

    // ------------------------------------------------------------------
    // 3. 幂等：重跑不写第二遍
    // ------------------------------------------------------------------

    @Test
    @DisplayName("★ 重跑幂等：第二遍扫过同样的行，插入 0 行、忽略全部 —— 所以「重跑」永远是个安全动作")
    void rerunIsIdempotentAndCopiesNothingNew() throws SQLException {
        seedAllGenes(2);

        assertThat(migrator(100).migrate().clean()).isTrue();
        OrderShardMigrator.MigrationReport second = migrator(100).migrate();
        System.out.println("[迁移实测-重跑] " + second.describe());

        assertThat(second.clean()).as("重跑之后仍然必须是一致，%s", second.describe()).isTrue();
        assertThat(second.copies()).allSatisfy(copy -> {
            assertThat(copy.scanned()).as("%s 第二遍仍会扫过全部行", copy.table()).isEqualTo(2L);
            assertThat(copy.inserted()).as("%s 第二遍不该插入任何一行", copy.table()).isZero();
            assertThat(copy.ignored()).as("%s 第二遍应当把 2 行都判为已存在", copy.table()).isEqualTo(2L);
        });
        assertThat(countAll(dstPool, DST_SCHEMA, "trade_order_1_0")).as("重跑不该把行数翻倍").isEqualTo(2L);
    }

    // ------------------------------------------------------------------
    // 4. ★ 迁移期间的写入
    // ------------------------------------------------------------------

    @Test
    @DisplayName("★ 迁移期间的写入会被校验抓到；重跑正好补上那一行（补 1 行、跳过 3 行）")
    void aWriteDuringMigrationIsCaughtByVerificationAndPickedUpByTheRerun() throws SQLException {
        seedAllGenes(2);
        List<String> lateIds = new ArrayList<>();

        // 回调在「trade_order_1_0 复制完、连接已归还」之后触发 —— 此刻那 2 行已经在
        // 目标库上躺好了，而这次写入落在扫描范围之外。校验还没开始。
        //
        // 这里<b>不</b>把仓储的失败包成另一种异常：仓储本来就不抛受检异常
        // （JdbcOrderRepository#insert 内部把 SQLException 包成运行时异常），
        // 让它原样穿出去，测试会带着真实栈失败 —— 比包一层「注入写入失败」更好查。
        OrderShardMigrator.ProgressListener lateWriter = (table, scanned, inserted) -> {
            if (!"trade_order_1_0".equals(table) || !lateIds.isEmpty()) {
                return;
            }
            String orderId = orderNo(2, SEQ.getAndIncrement());
            srcSharded.orders().insert(OrderRecord.created(
                    orderId, "u-late", "SKU-LATE", 1, 100L, Instant.now()));
            lateIds.add(orderId);
        };

        OrderShardMigrator.MigrationReport first = migrator(100).migrate(lateWriter);
        System.out.println("[迁移实测-迁移期间的写入] " + first.describe());

        assertThat(lateIds).as("回调必须真的触发过一次，否则这条用例什么也没验").hasSize(1);
        assertThat(first.clean())
                .as("迁移期间写入的一行必须在校验里现形，而不是被算进「搬完了」").isFalse();
        assertThat(first.driftedTables()).containsExactly("trade_order_1_0");
        assertThat(first.copies()).allSatisfy(copy ->
                assertThat(copy.inserted()).as("第一次复制只搬了它当时看得见的 2 行").isEqualTo(2L));

        // 写完之后再跑一次 —— 这正是"把写停掉、再跑一遍直到干净"的那个动作。
        OrderShardMigrator.MigrationReport second = migrator(100).migrate();
        System.out.println("[迁移实测-重跑补漏] " + second.describe());

        assertThat(second.clean()).as("补完之后必须干净：%s", second.describe()).isTrue();
        OrderShardMigrator.CopyCounts pickedUp = second.copies().stream()
                .filter(copy -> "trade_order_1_0".equals(copy.table()))
                .findFirst()
                .orElseThrow();
        // ★ 这一对数字是整条链路自洽的判据：扫过 3 行 = 2 行老的 + 1 行漏的，
        //   插入 1 行 = 恰好把漏的那一行补上，忽略 2 行 = 老的没被重写。
        //   若幂等与校验不是同一个设计的两半，这三个数不可能同时对上。
        assertThat(pickedUp.scanned()).isEqualTo(3L);
        assertThat(pickedUp.inserted()).isEqualTo(1L);
        assertThat(pickedUp.ignored()).isEqualTo(2L);

        OrderShardMigrator.CopyCounts untouched = second.copies().stream()
                .filter(copy -> "trade_order_1_1".equals(copy.table()))
                .findFirst()
                .orElseThrow();
        assertThat(untouched.inserted()).as("没被动过的表不该补出任何行").isZero();
        assertThat(untouched.ignored()).isEqualTo(2L);

        assertThat(countAll(dstPool, DST_SCHEMA, "trade_order_1_0")).isEqualTo(3L);
        assertThat(countAll(srcPool, SRC_SCHEMA, "trade_order_1_0")).isEqualTo(3L);
    }

    // ------------------------------------------------------------------
    // 5. 目标缺表：如实报「不存在」，不是「0 行」
    // ------------------------------------------------------------------

    @Test
    @DisplayName("★ 目标库上没这张表时，校验报 exists=false（1146 的判定必须真的成立）")
    void missingTargetTableIsReportedAsMissingNotAsZeroRows() throws SQLException {
        seedAllGenes(2);
        try (Connection connection = dstPool.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("DROP TABLE " + DST_SCHEMA + ".trade_order_1_1");
        }
        try {
            OrderShardMigrator.TableVerification verification = migrator(100).verify().stream()
                    .filter(v -> "trade_order_1_1".equals(v.table()))
                    .findFirst()
                    .orElseThrow();
            System.out.println("[迁移实测-目标缺表] " + verification.describe());

            assertThat(verification.targetExists())
                    .as("这是对 MySQL 1146 判定的真库验证：认不出来就会退化成「0 行」").isFalse();
            assertThat(verification.targetRows()).isZero();
            assertThat(verification.consistent()).isFalse();
            assertThat(verification.describe()).contains("表不存在");
        } finally {
            // 恢复：后面（以及别的测试类复用这套库时）还得看到完整的形态。
            new TradeSchemaInitializer(dstPool, DST_SCHEMA, SPEC, SqlDialect.MYSQL, TARGET_INDEX)
                    .initialize();
        }

        assertThat(migrator(100).verify()).allSatisfy(verification ->
                assertThat(verification.targetExists()).as("%s 应当已被恢复", verification.table()).isTrue());
    }

    // ------------------------------------------------------------------
    // 装置
    // ------------------------------------------------------------------

    private static OrderShardMigrator migrator(int pageSize) {
        return new OrderShardMigrator(srcPool, SRC_SCHEMA, dstPool, DST_SCHEMA, TARGET_INDEX,
                SPEC, SqlDialect.MYSQL, pageSize);
    }

    /**
     * 往源库的<b>4 张分表</b>各写 {@code perGeneTable} 行。
     *
     * <p>走的是真装配（ShardingSphere 默认形态 + {@link JdbcOrderRepository}），
     * 所以"基因 2 的行落进 {@code trade_order_1_0}"这件事是由生产路由算出来的，
     * 不是测试自己挑的表名。
     */
    private static void seedAllGenes(int perGeneTable) throws SQLException {
        for (int gene = 0; gene < SPEC.shardCount(); gene++) {
            for (int i = 0; i < perGeneTable; i++) {
                srcSharded.orders().insert(OrderRecord.created(
                        orderNo(gene, SEQ.getAndIncrement()),
                        "u" + gene, "SKU-" + gene, 1, 100L, Instant.now()));
            }
        }
    }

    /** 22 位订单号，基因位精确可控。 */
    private static String orderNo(int gene, int seq) {
        return ORDER_ID_RUN_STAMP + String.format("%02d", gene) + String.format("%03d", seq);
    }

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

    private static long countAll(HikariDataSource pool, String schema, String table) throws SQLException {
        try (Connection connection = pool.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SELECT count(*) FROM " + schema + "." + table)) {
            return rs.next() ? rs.getLong(1) : 0L;
        }
    }

    /** 目标库上"库下标 0 的订单号"有几行 —— 它只能是 0。 */
    private static long dstOrdersWithPrefix(String tablePrefix) throws SQLException {
        long total = 0;
        for (String table : List.of(tablePrefix + "0", tablePrefix + "1")) {
            try {
                total += countAll(dstPool, DST_SCHEMA, table);
            } catch (SQLException e) {
                if (e.getErrorCode() != 1146) {
                    throw e;
                }
                // 表不存在 → 记 0 行。这正是要证的那件事：目标库上连表都没有。
            }
        }
        return total;
    }

    /** 一个数据源 + 它上面的订单仓储（与被测迁移共用同一个实例）。 */
    private record Harness(JdbcUnitOfWork unitOfWork, JdbcOrderRepository orders) {
    }
}
