package com.tradehub.app.storage.jdbc;

import com.tradehub.app.config.TradeStorageProperties;
import com.tradehub.domain.mq.LocalMessage;
import com.tradehub.domain.order.OrderNoGenerator;
import com.tradehub.domain.order.OrderRecord;
import com.tradehub.domain.stock.StockDomainService;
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
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 真分库：把订单分片拆到<b>两个独立的 MySQL 实例</b>上之后，事务边界发生了什么（#25-10）。
 *
 * <h2>它验的是一句已经被论证过、但从没被测过的话</h2>
 * {@code ShardingDataSourceConfiguration} 从 #25-7 起就在类注释里写着：
 * 跨库写会让 {@link JdbcUnitOfWork} 的原子性失效、本地消息表跟着退化。
 * 那是<b>推理</b>，不是测量 —— 而本工程对"推理"的一贯要求是：把它变成可复现的实验，
 * 或者明说它是推理。本类就是那个实验。
 *
 * <h2>★ 故障注入用的是<b>真失败</b>，不是打桩</h2>
 * 手段只有一条：把被测数据源的 JDBC URL 加上
 * {@code sessionVariables=wait_timeout=2}，然后在事务体内、全部写入完成之后
 * 静默 3 秒。于是 <b>MySQL 服务端自己</b>把那条空闲连接掐掉（这是它的正常职责），
 * 随后 ShardingSphere 提交时会撞上一条已经死掉的连接。
 *
 * <p>为什么不用代理/桩把 {@code commit()} 改成抛异常：那是"我让它失败"，
 * 而这里要的是"它自己失败"。差别在于前者只证明了"我的替身会抛异常"，
 * 后者证明的是"真发生这种故障时会发生什么"。代价是它慢 3 秒 —— 值得。
 *
 * <h2>★ 为什么两个方向都要跑</h2>
 * 一次逻辑提交会变成"几条物理连接各自提交"。真相不是"顺序提交、遇错中断"——
 * 那个说法是本文档<b>第一版</b>写的，并且被本轮实测推翻了（见下）。实测的机制是：
 *
 * <pre>
 *   DriverDatabaseConnectionManager.cachedConnections 是 LinkedHashMultimap
 *     → 遍历顺序 = 插入顺序 = 首次使用顺序（本测试恒为 ds0 → ds1，**固定**）
 *   ForceExecuteTemplate.execute(collection, callback):
 *     逐个回调 → 捕捉 SQLException 后**继续下一个**（没有 break）
 *     → 全部跑完，再把收集到的异常聚合成一条 SQLException 抛出
 * </pre>
 *
 * （上面三段不是从源码猜的：{@code javap -p -c} 出来就是"catch → add 到 LinkedList → goto 循环头"，
 * 见 {@code infra/README.md} 第十一节。）
 *
 * <p>所以：<b>提交顺序是固定的，但失败的那一侧不会阻止另一侧提交</b>。
 * 残骸因此<b>必然落在"没失败的那一侧"</b>，而不是"落在先提交的那一侧"。
 * 两个方向都要跑，不是为了探索顺序，而是因为<b>换个方向就换了一个幸存者</b> ——
 * 只跑一个方向，报告里就会出现一句"残骸在主库"（或"残骸在第二个库"），
 * 而那只是这一次的幸存者，不是规律。
 *
 * <h2>★ 对照臂：同一段事务、同一个故障，跑到单库形态上</h2>
 * {@link #singleDatabaseControlRollsBackEverything()} 用的是引入分片之前的形态
 * （一张 {@code trade_order}、一条连接），故障注入与分库臂逐字相同。
 * 两条臂的差别<b>只有</b>"几个物理数据源"。没有这条对照，"残骸是分库造成的"
 * 就只是本文档的一句主张。
 *
 * <h2>它需要什么</h2>
 * 两个 MySQL 8.4 实例（本机：{@code hub-mysql} 在 3306、{@code hub-mysql-shard1} 在 3308，
 * 见 {@code E:\Projects\infra\docker-compose.shard1.yml}）。
 * 任一台连不上时整类 Skipped 并给出原因 —— 与本工程其它真库集成测试同一机制。
 */
@DisplayName("真分库：两个物理数据源的跨库事务（#25-10）")
class ShardingTwoDataSourceIntegrationTest {

    /**
     * 两个实例上各自的库名 —— <b>刻意相同</b>。
     *
     * <p>仓储发出的语句一律带 {@code <schema>.} 前缀，而 ShardingSphere 在 MySQL 上
     * 把这个前缀当<b>库名</b>去问 {@code containsDatabase}（见 {@link SqlDialect#checkShardingSchema}）。
     * 两边同名之后，路由层完全不必知道它们其实是两台机器 ——
     * 这也正是"扩到真分库只需要把表按库下标搬过去、表名一个都不用改"这句话能兑现的原因。
     */
    private static final String SCHEMA = "tradehub_shard_it2";

    /** 对照臂（单库形态）自己的库，只建在实例 0 上。 */
    private static final String CONTROL_SCHEMA = "tradehub_shard_it2c";

    private static final String HOST = System.getProperty("tradehub.mysql.host", "localhost");
    private static final int PORT_PRIMARY = Integer.parseInt(
            System.getProperty("tradehub.mysql.port", "3306"));
    private static final int PORT_SECOND = Integer.parseInt(
            System.getProperty("tradehub.mysql.secondPort", "3308"));
    private static final String USER = System.getProperty("tradehub.mysql.user", "hub");
    private static final String PASSWORD = System.getProperty("tradehub.mysql.password", "hub123456");

    /** 与生产装配同规格（见 TradeOrderConfiguration#SHARD_SPEC）。 */
    private static final OrderNoGenerator.ShardSpec SPEC = new OrderNoGenerator.ShardSpec(2, 2);

    /** 注入用的空闲上限（秒）与静默时长（毫秒）：静默必须明显大于上限。 */
    private static final int VICTIM_WAIT_TIMEOUT_SECONDS = 2;
    private static final long IDLE_MILLIS = 3000L;

    /** 延迟关单消息（30 分钟档），只是为了让这条本地消息长得像真的。 */
    private static final String TOPIC = "TRADE_ORDER_TIMEOUT";
    private static final int DELAY_LEVEL_30M = 16;

    /**
     * 本次运行的订单号时间戳前缀（17 位）。
     *
     * <p>订单号<b>必须是 22 位纯数字</b>（第 18~19 位是分片基因，见 {@code OrderNoGenerator}），
     * 所以它<b>不能</b>像库存/消息的 id 那样带一个文本前缀来做"本次运行"的标记。
     * 用运行时刻当时间戳前缀，就同时得到三个东西：跨运行不撞车、可被 {@code LIKE} 批量清理、
     * 以及仍然是一条格式合法的订单号。
     */
    private static final String ORDER_ID_RUN_STAMP = DateTimeFormatter.ofPattern("yyyyMMddHHmmssSSS")
            .format(Instant.now().atZone(ZoneId.of("Asia/Shanghai")));

    private static HikariDataSource poolPrimary;
    private static HikariDataSource poolPrimaryVictim;
    private static HikariDataSource poolSecond;
    private static HikariDataSource poolSecondVictim;
    private static HikariDataSource controlPoolVictim;

    /** 分库臂：第二轮（victim = 第二个库）与第三轮（victim = 主库）各一套装配。 */
    private static Harness crossDatabaseVictimIsSecond;
    private static Harness crossDatabaseVictimIsPrimary;

    /** 对照臂：单库形态（不分片），只有一个数据源。 */
    private static Harness singleDatabaseControl;

    private static String unavailableReason;

    // ------------------------------------------------------------------
    // 装配
    // ------------------------------------------------------------------

    @BeforeAll
    static void probeAndPrepare() throws SQLException {
        DriverManager.setLoginTimeout(3);
        try {
            ensureDatabaseExists(PORT_PRIMARY, SCHEMA);
            ensureDatabaseExists(PORT_SECOND, SCHEMA);
            ensureDatabaseExists(PORT_PRIMARY, CONTROL_SCHEMA);
        } catch (SQLException e) {
            unavailableReason = "MySQL 不可达（" + HOST + ":" + PORT_PRIMARY + " 或 :" + PORT_SECOND
                    + "），跳过真分库集成测试。本机起库方式见 E:\\Projects\\infra\\README.md（第十一节）。"
                    + "原因：" + e.getMessage();
            return;
        }

        poolPrimary = pool(PORT_PRIMARY, SCHEMA, false);
        poolPrimaryVictim = pool(PORT_PRIMARY, SCHEMA, true);
        poolSecond = pool(PORT_SECOND, SCHEMA, false);
        poolSecondVictim = pool(PORT_SECOND, SCHEMA, true);
        controlPoolVictim = pool(PORT_PRIMARY, CONTROL_SCHEMA, true);

        // 建表：两个库各自只建属于自己库下标的那几张（见 TradeSchemaInitializer#ddlForShard）。
        // 这里显式各建一次，是为了让"每个人手里有什么表"这件事在装配阶段就确定下来 ——
        // 而不是靠 buildShardedDataSource 顺带做掉（那样下面的表清单断言就没有独立的基线了）。
        new TradeSchemaInitializer(poolPrimary, SCHEMA, SPEC, SqlDialect.MYSQL, 0).initialize();
        new TradeSchemaInitializer(poolSecond, SCHEMA, SPEC, SqlDialect.MYSQL, 1).initialize();
        // 对照臂：不加规格 = 订单表就是一张 trade_order（引入分片之前的形态）。
        new TradeSchemaInitializer(controlPoolVictim, CONTROL_SCHEMA, SqlDialect.MYSQL).initialize();

        TradeSchemaInitializer initializer0 =
                new TradeSchemaInitializer(poolPrimary, SCHEMA, SPEC, SqlDialect.MYSQL, 0);

        // ★ 两种方向各装配一次：差别只在"哪一个数据源的连接会被服务端掐掉"。
        //   数据源名与路由规则完全一致（都走生产代码），所以两个方向的结果差异
        //   只可能来自"提交顺序"，不可能来自装配差异。
        crossDatabaseVictimIsSecond = harness(new ShardingDataSourceConfiguration().buildShardedDataSource(
                poolPrimary, poolSecondVictim, SPEC, storageProperties(), SqlDialect.MYSQL, initializer0));
        crossDatabaseVictimIsPrimary = harness(new ShardingDataSourceConfiguration().buildShardedDataSource(
                poolPrimaryVictim, poolSecond, SPEC, storageProperties(), SqlDialect.MYSQL, initializer0));

        singleDatabaseControl = harness(new JdbcUnitOfWork(controlPoolVictim, SqlDialect.MYSQL),
                CONTROL_SCHEMA);
    }

    private static void ensureDatabaseExists(int port, String schema) throws SQLException {
        // 不带库名的连接：库还不存在时只能这样连（"维护连接"）。
        try (Connection admin = DriverManager.getConnection(url(port, ""), USER, PASSWORD);
             Statement statement = admin.createStatement()) {
            statement.execute("CREATE DATABASE IF NOT EXISTS " + schema
                    + " DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin");
        }
    }

    private static String url(int port, String schema) {
        return "jdbc:mysql://" + HOST + ":" + port + "/" + schema;
    }

    /**
     * 构造一个连接池。
     *
     * @param victim {@code true} = 这个池的连接空闲超过 {@value #VICTIM_WAIT_TIMEOUT_SECONDS}
     *               秒就会被服务端掐掉。这是本类**唯一**的故障注入手段，
     *               它不改变任何一行被测代码。
     */
    private static HikariDataSource pool(int port, String schema, boolean victim) {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(url(port, schema) + (victim
                ? "?sessionVariables=wait_timeout=" + VICTIM_WAIT_TIMEOUT_SECONDS
                : ""));
        config.setUsername(USER);
        config.setPassword(PASSWORD);
        config.setMaximumPoolSize(4);
        config.setPoolName("shardit-" + port + "-" + schema + (victim ? "-victim" : ""));
        config.setTransactionIsolation(SqlDialect.MYSQL.transactionIsolation());
        // 池上限压到 1 会让"被掐掉的正好是事务持有的那条连接"变得依赖借用顺序；
        // 保持与生产同规格（4）而不是"为了测试改小"，这条注入才是对生产形态说的。
        return new HikariDataSource(config);
    }

    private static Harness harness(DataSource dataSource) {
        return harness(new JdbcUnitOfWork(dataSource, SqlDialect.MYSQL), SCHEMA);
    }

    private static Harness harness(JdbcUnitOfWork unitOfWork, String schema) {
        return new Harness(unitOfWork,
                new JdbcStockRepository(unitOfWork, schema),
                new JdbcLocalMessageStore(unitOfWork, schema, Clock.systemUTC()),
                new JdbcOrderRepository(unitOfWork, schema));
    }

    private static TradeStorageProperties storageProperties() {
        return new TradeStorageProperties(true, url(PORT_PRIMARY, SCHEMA), USER, PASSWORD, SCHEMA, 4, true);
    }

    @AfterAll
    static void closePools() {
        // ⚠️ 刻意用 Arrays.asList 而不是 List.of：List.of **不接受任何 null 元素**，
        //   在任何池为 null 时它直接抛 NPE —— 于是下面那句 `if (p != null)` 在
        //   **它唯一要防的情形**（数据库不可达、池字段全是 null）下永远执行不到。
        //   后果是"库没起"这件本该干净 Skipped 的事，让整个类以一条 NullPointer 收场 ——
        //   而那条报错与"库不可达"毫无关系，排查时会把注意力引到装配代码上。
        //   见 §3.36 缺陷 127。
        for (HikariDataSource p : java.util.Arrays.asList(poolPrimary, poolPrimaryVictim,
                poolSecond, poolSecondVictim, controlPoolVictim)) {
            if (p != null) {
                p.close();
            }
        }
    }

    @BeforeEach
    void cleanUp() throws SQLException {
        Assumptions.assumeTrue(unavailableReason == null, unavailableReason);
        // 只清本测试会写的那些行，不 TRUNCATE：两个库上的分表清单本身是取证对象
        // （见 eachInstanceHasOnlyItsOwnShardTables），清表会让它失去意义。
        //
        // 「哪个池上有哪些表」在这里逐组写出来，而不是"所有池都清所有表"：
        // 清一张不存在的表只会拿到 1146（被吞掉），而"以为它在所以没清"的后果是
        // 上一条用例的行留在库里、下一条读到假阳性。
        //
        // ① 规则之外的表：两个库上只有主库有，对照库也有一份（无分片形态）。
        clear(poolPrimary, TradeSchemaInitializer.NON_SHARDED_TABLES);
        clear(controlPoolVictim, TradeSchemaInitializer.NON_SHARDED_TABLES);
        // ② 第二个库上**没有**这些表 —— 这一条由 eachInstanceHasOnlyItsOwnShardTables 取证，
        //    所以这里刻意不清，让"它到底在不在"始终由那条用例回答。
        // ③ 订单表：分库形态是 4 张分表，两台实例各清一遍（哪台没有那张表就跳过）；
        //    对照臂是不分片形态，表名就是 trade_order，单独一组。
        clear(poolPrimary, TradeSchemaInitializer.orderTableNames(SPEC));
        clear(poolSecond, TradeSchemaInitializer.orderTableNames(SPEC));
        clear(controlPoolVictim, TradeSchemaInitializer.orderTableNames(null));
    }

    private static void clear(HikariDataSource pool, List<String> tables) throws SQLException {
        try (Connection connection = pool.getConnection();
             Statement statement = connection.createStatement()) {
            for (String table : tables) {
                deleteRows(statement, table);
            }
        }
    }

    /**
     * 每张表的<b>业务键列名</b> —— 清理语句必须按它来。
     *
     * <h2>为什么必须一张一张登记，而不是"不认得的表就用 order_id"</h2>
     * 上一版就是那样写的（{@code else → order_id}），结果是：它对 6 张表里的 5 张成立，
     * 而 {@code local_tx_log} 的业务键叫 {@code biz_key} → 清理语句变成
     * {@code DELETE FROM local_tx_log WHERE order_id LIKE ...} → MySQL 报
     * {@code Unknown column 'order_id' in 'where clause'}（1054）。
     *
     * <p><b>症状值得单独记一句</b>：那次失败发生在 {@code @BeforeEach} 里，
     * 五条用例全部在"还没开始跑"的状态下报错，栈里一行被测代码都没有 ——
     * 看起来像环境坏了或装配错了，而真实原因只是清理语句写错了一列。
     * 所以现在认不出的表名会<b>当场抛错</b>（见 {@link #cleanupColumn}），
     * 而不是猜一个列名继续往下走。
     *
     * <p>值只登记<b>列名</b>、不登记匹配模式：模式由列名决定（见 {@link #cleanupPattern}），
     * 因为"这一列装的是哪一类 id"是列的性质，不是表的性质。
     */
    private static final Map<String, String> CLEANUP_COLUMNS = Map.of(
            TradeSchemaInitializer.TABLE_STOCK, "sku_id",
            TradeSchemaInitializer.TABLE_PRODUCT, "sku_id",
            TradeSchemaInitializer.TABLE_MESSAGE, "message_id",
            TradeSchemaInitializer.TABLE_TX_LOG, "biz_key",
            TradeSchemaInitializer.TABLE_COUPON_HOLD, "order_id",
            TradeSchemaInitializer.TABLE_STOCK_JOURNAL, "order_id");

    private static String cleanupColumn(String table) {
        String column = CLEANUP_COLUMNS.get(table);
        if (column != null) {
            return column;
        }
        // 订单表有两种形态，业务键列都是 order_id：
        //   不分片 → 表名就是 trade_order（对照臂）；
        //   分片   → trade_order_<库下标>_<表下标>（表名由 ShardSpec#locate 推出来，进不了静态表）。
        // 两种情况都靠这一条判据，列名与逻辑表一致这一点由 orderTableDdl 保证。
        String orderTable = TradeSchemaInitializer.TABLE_ORDER;
        if (orderTable.equals(table) || table.startsWith(orderTable + "_")) {
            return TradeSchemaInitializer.COLUMN_ORDER_ID;
        }
        throw new IllegalStateException("表 " + table + " 没有登记它的业务键列，无法生成清理语句。"
                + "新表必须先在 CLEANUP_COLUMNS 里登记 —— 猜一个列名的后果是"
                + "整个类的用例都在 @BeforeEach 里报 Unknown column，而栈里看不见任何被测代码");
    }

    /**
     * 清理用的匹配模式 —— 由<b>列名</b>决定，与表无关。
     *
     * <p>两类 id 的口径不同，而这件事很容易写错：库存/消息的 id 带 {@link TestIds} 前缀，
     * 而<b>订单号不能带前缀</b>（它必须是 22 位纯数字、第 18~19 位是分片基因，
     * 带前缀就路由不了）。所以订单号按"本次运行的时间戳前缀"清 ——
     * 那也顺带保证了两台库上的残留不会跨 JVM 运行串味。
     *
     * <p>{@code biz_key} 与 {@code order_id} 是同一类：本工程里它们装的全是订单号
     * （{@code local_message.biz_key} / {@code local_tx_log.biz_key} / {@code coupon_hold.order_id}
     * / {@code stock_journal.order_id}）。
     */
    private static String cleanupPattern(String column) {
        boolean orderNumberColumn = "order_id".equals(column) || "biz_key".equals(column);
        return (orderNumberColumn ? ORDER_ID_RUN_STAMP : TestIds.INSTANCE.prefix()) + "%";
    }

    /** 清掉本类写在 {@code table} 里的一行。 */
    private static void deleteRows(Statement statement, String table) throws SQLException {
        String column = cleanupColumn(table);
        String pattern = cleanupPattern(column);
        try {
            statement.executeUpdate("DELETE FROM " + table + " WHERE " + column + " LIKE '" + pattern + "'");
        } catch (SQLException e) {
            // 1146 = 表不存在：这个库本来就没有这张表。让"哪张表在哪台库上"由取证用例回答，
            // 而不是在这里因为一次清理失败把整个类判红。
            if (e.getErrorCode() != 1146) {
                throw e;
            }
        }
    }

    // ------------------------------------------------------------------
    // 1. 跨库路由
    // ------------------------------------------------------------------

    @Test
    @DisplayName("真分库：基因 0/1 落主库，基因 2/3 落在**另一台实例**上（用两台库自己的行数取证）")
    void genesLandOnTheRightInstance() throws SQLException {
        Harness h = crossDatabaseVictimIsSecond;
        int perGene = 2;
        for (int gene = 0; gene < SPEC.shardCount(); gene++) {
            for (int seq = 0; seq < perGene; seq++) {
                String orderId = orderNo(gene, TestIds.INSTANCE.nextSeq());
                h.orders().insert(OrderRecord.created(orderId, "u" + gene, "SKU-" + gene,
                        1, 100L, Instant.now()));
            }
        }

        Map<String, Long> primary = rowCounts(poolPrimary, TradeSchemaInitializer.orderTableNames(SPEC));
        Map<String, Long> secondary = rowCounts(poolSecond, TradeSchemaInitializer.orderTableNames(SPEC));

        for (int gene = 0; gene < SPEC.shardCount(); gene++) {
            OrderNoGenerator.ShardLocation location = SPEC.locate(gene);
            String table = location.tableName(TradeSchemaInitializer.TABLE_ORDER);
            Map<String, Long> home = location.dataSourceIndex() == 0 ? primary : secondary;
            assertThat(home.get(table))
                    .as("基因 %d 应当落在 %s（locate(%d) 的结论）", gene, table, gene)
                    .isEqualTo((long) perGene);
            // 另一台实例上根本没有这张表，所以"它有没有多出来"这件事在那边读不到 —— 见下一条用例。
        }
        assertThat(primary.get("trade_order_1_0")).as("主库上不该有库下标 1 的分表").isNull();
        assertThat(primary.get("trade_order_1_1")).as("主库上不该有库下标 1 的分表").isNull();
    }

    @Test
    @DisplayName("★ 真分库的硬证据：每台实例上只有属于自己库下标的那几张分表，一张都不多")
    void eachInstanceHasOnlyItsOwnShardTables() throws SQLException {
        List<String> expectedPrimary = new ArrayList<>(List.of("trade_order_0_0", "trade_order_0_1"));
        expectedPrimary.addAll(TradeSchemaInitializer.NON_SHARDED_TABLES);
        assertThat(tablesOn(poolPrimary, SCHEMA))
                .as("主库上应当恰好是「库下标 0 的两张分表 + 全部规则之外的单表」。"
                        + "规则外表只落主库，因为单表规则一张表只能声明一个数据节点")
                .containsExactlyInAnyOrderElementsOf(expectedPrimary);

        assertThat(tablesOn(poolSecond, SCHEMA))
                .as("第二个库上应当**只有**它自己的两张分表 —— 这比行数更能说明问题："
                        + "行数对得上只说明「写对了地方」，表清单说明的是「这里根本没有别的东西」")
                .containsExactlyInAnyOrderElementsOf(List.of("trade_order_1_0", "trade_order_1_1"));
    }

    @Test
    @DisplayName("规则之外的表仍然只走主库：从分片数据源写，两台库上分别回读")
    void nonShardedTablesStayOnThePrimaryInstance() throws SQLException {
        String skuId = TestIds.INSTANCE.next("SKU-NONRULE");
        crossDatabaseVictimIsSecond.stock().save(
                new StockDomainService.SkuStock(skuId, 7, 0));

        assertThat(count(poolPrimary, SCHEMA, TradeSchemaInitializer.TABLE_STOCK, "sku_id", skuId))
                .as("库存必须落在主库").isEqualTo(1L);
        assertThat(tablesOn(poolSecond, SCHEMA))
                .as("第二个库上不该出现 sku_stock 的影子表 —— 那比少一张表更危险："
                        + "有人从库侧点名查时会读到它，且看不出它是影子")
                .doesNotContain(TradeSchemaInitializer.TABLE_STOCK);
    }

    // ------------------------------------------------------------------
    // 2. ★ 跨库写不原子
    // ------------------------------------------------------------------

    @Test
    @DisplayName("★ 跨库写不原子：一库提交成功、另一库提交失败，残骸落在「没失败的那一侧」")
    void crossDatabaseCommitIsNotAtomic() throws SQLException {
        // 方向 A：掐掉**第二个库**的连接。
        WriteOutcome victimIsSecond = writeAcrossDatabases(crossDatabaseVictimIsSecond,
                TestIds.INSTANCE.next("A"), TestIds.INSTANCE.nextSeq());
        // 方向 B：掐掉**主库**的连接。数据源装配、路由规则、事务体逐字相同。
        WriteOutcome victimIsPrimary = writeAcrossDatabases(crossDatabaseVictimIsPrimary,
                TestIds.INSTANCE.next("B"), TestIds.INSTANCE.nextSeq());

        System.out.println("[真分库实测] 掐第二个库(ds1)的连接 → " + victimIsSecond.describe());
        System.out.println("[真分库实测] 掐主库(ds0)的连接   → " + victimIsPrimary.describe());

        // (1) 两侧的写入在事务内都确实发生过 —— 否则下面那些"零残骸"会被读成"根本没写"。
        assertThat(victimIsSecond.writtenInsideTransaction())
                .as("事务体内必须回读到三处写入，否则这组观测什么也证明不了").isTrue();
        assertThat(victimIsPrimary.writtenInsideTransaction()).isTrue();

        // (2) 两次都真的以失败收场 —— 注入生效了，而不是"事务其实成功了"。
        assertThat(victimIsSecond.failure()).isNotNull();
        assertThat(victimIsPrimary.failure()).isNotNull();

        // (3) 被掐掉的那一侧永远零残骸：服务端在连接消失时回滚它自己的未提交事务。
        assertThat(victimIsSecond.residueOnSecond()).as("被掐掉的库不该留下任何一行").isFalse();
        assertThat(victimIsPrimary.residueOnPrimary()).as("被掐掉的库不该留下任何一行").isFalse();

        // (4) ★ 两个方向合起来，必须至少留下一次"半边提交"。
        //     若一条都没有，说明这台机器上的 ShardingSphere 把跨库提交做成了原子的 ——
        //     那么"分库不原子"这个结论就是错的，必须当场红，而不是留一句推测在文档里。
        assertThat(victimIsSecond.anyResidue() || victimIsPrimary.anyResidue())
                .as("跨库写在提交阶段失败时，必须留下半边残骸。若两次都没有，"
                        + "则「JdbcUnitOfWork 保证不了跨库原子性」这条结论不成立，需要重新论证")
                .isTrue();

        // (5) 有残骸的那一侧必然是**半边**：残骸只可能出现在没被掐的那一侧
        //     （由 (3) 保证），而它的对面什么都没有 —— 这就是"原子性失效"的可观测形状。
        WriteOutcome withResidue = victimIsSecond.anyResidue() ? victimIsSecond : victimIsPrimary;
        assertThat(withResidue.partial())
                .as("留下残骸的那一次必须是「一半」：一台机器上有，另一台上没有").isTrue();
    }

    @Test
    @DisplayName("★ 对照臂：同一段事务、同一个故障，在**单库形态**上零残骸 —— 退化是分库带来的")
    void singleDatabaseControlRollsBackEverything() throws SQLException {
        String tag = TestIds.INSTANCE.next("CTRL");
        String skuId = tag + "-SKU";
        String orderId = orderNo(2, TestIds.INSTANCE.nextSeq());
        String messageId = tag + "-MSG";

        boolean[] inside = new boolean[3];
        Throwable failure = null;
        try {
            singleDatabaseControl.unitOfWork().inTransaction(() -> {
                singleDatabaseControl.stock().save(new StockDomainService.SkuStock(skuId, 10, 1));
                singleDatabaseControl.messages().enqueue(LocalMessage.initial(
                        messageId, TOPIC, orderId, "{}", DELAY_LEVEL_30M, 5, Instant.now()));
                singleDatabaseControl.orders().insert(OrderRecord.created(
                        orderId, "user-of-gene-2", skuId, 1, 100L, Instant.now()));
                inside[0] = singleDatabaseControl.stock().find(skuId).isPresent();
                inside[1] = singleDatabaseControl.messages().find(messageId).isPresent();
                inside[2] = singleDatabaseControl.orders().find(orderId).isPresent();
                sleepQuietly(IDLE_MILLIS);
                return null;
            });
        } catch (Throwable t) {
            failure = t;
        }

        System.out.println("[真分库实测-对照臂] 单库形态同故障 → 失败=" + (failure == null ? "无" : failure.getClass().getSimpleName())
                + "，库存=" + count(controlPoolVictim, CONTROL_SCHEMA,
                        TradeSchemaInitializer.TABLE_STOCK, "sku_id", skuId)
                + "，关单消息=" + count(controlPoolVictim, CONTROL_SCHEMA,
                        TradeSchemaInitializer.TABLE_MESSAGE, "biz_key", orderId)
                + "，订单=" + count(controlPoolVictim, CONTROL_SCHEMA,
                        TradeSchemaInitializer.TABLE_ORDER, "order_id", orderId));

        assertThat(inside).as("三处写入在事务内都必须回读得到").containsOnly(true);
        assertThat(failure).as("注入必须生效：单库形态下那条唯一的连接也会被服务端掐掉").isNotNull();

        assertThat(count(controlPoolVictim, CONTROL_SCHEMA, TradeSchemaInitializer.TABLE_STOCK,
                "sku_id", skuId)).as("库存不该留下").isZero();
        assertThat(count(controlPoolVictim, CONTROL_SCHEMA, TradeSchemaInitializer.TABLE_MESSAGE,
                "biz_key", orderId)).as("关单消息不该留下").isZero();
        assertThat(count(controlPoolVictim, CONTROL_SCHEMA, TradeSchemaInitializer.TABLE_ORDER,
                "order_id", orderId)).as("订单不该留下").isZero();
    }

    // ------------------------------------------------------------------
    // 装置
    // ------------------------------------------------------------------

    /**
     * 跑一次"跨库下单事务"，然后从两台库上分别回读，看留下了什么。
     *
     * <p>事务体刻意与生产的下单链路同形：<b>库存 + 关单消息写在库下标 0，订单写在库下标 1</b>
     * （gene=2 → {@code trade_order_1_0}）。用的是<b>真仓储</b>而不是测试里手写的 SQL ——
     * 抄一份 SQL 的后果是"测的是一份与生产无关的语句"，而这里要测的恰恰是生产那条路径。
     */
    private WriteOutcome writeAcrossDatabases(Harness h, String tag, int seq) throws SQLException {
        String skuId = tag + "-SKU";
        String orderId = orderNo(2, seq);
        String messageId = tag + "-MSG";
        boolean[] inside = new boolean[3];
        Throwable failure = null;

        try {
            h.unitOfWork().inTransaction(() -> {
                h.stock().save(new StockDomainService.SkuStock(skuId, 10, 1));
                h.messages().enqueue(LocalMessage.initial(
                        messageId, TOPIC, orderId, "{}", DELAY_LEVEL_30M, 5, Instant.now()));
                h.orders().insert(OrderRecord.created(
                        orderId, "user-of-gene-2", skuId, 1, 100L, Instant.now()));
                inside[0] = h.stock().find(skuId).isPresent();
                inside[1] = h.messages().find(messageId).isPresent();
                inside[2] = h.orders().find(orderId).isPresent();
                // ↓ 这一步<b>不是</b>被测对象的一部分：它只是把两条物理连接都放到"空闲"
                //   状态足够久，好让 MySQL 按 wait_timeout 把其中一条收走。
                sleepQuietly(IDLE_MILLIS);
                return null;
            });
        } catch (Throwable t) {
            failure = t;
        }

        boolean stock = count(poolPrimary, SCHEMA, TradeSchemaInitializer.TABLE_STOCK, "sku_id", skuId) > 0;
        boolean message = count(poolPrimary, SCHEMA, TradeSchemaInitializer.TABLE_MESSAGE,
                "biz_key", orderId) > 0;
        // 订单落在哪张表由 ShardSpec#locate 推导，不在测试里再写一遍 "trade_order_1_0" ——
        // 手抄一份分片算术的后果是"规格改了、测试还在测旧位置，而且照样绿"。
        boolean order = count(poolSecond, SCHEMA,
                SPEC.locate(2).tableName(TradeSchemaInitializer.TABLE_ORDER), "order_id", orderId) > 0;
        return new WriteOutcome(inside[0] && inside[1] && inside[2], failure, stock, message, order);
    }

    /** 一次跨库写之后，两台库上各留下了什么。 */
    private record WriteOutcome(boolean writtenInsideTransaction,
                                Throwable failure,
                                boolean stockOnPrimary,
                                boolean messageOnPrimary,
                                boolean orderOnSecond) {

        boolean residueOnPrimary() {
            return stockOnPrimary || messageOnPrimary;
        }

        boolean residueOnSecond() {
            return orderOnSecond;
        }

        boolean anyResidue() {
            return residueOnPrimary() || residueOnSecond();
        }

        /** 是不是"半边"：有一侧留了东西，另一侧什么都没有。 */
        boolean partial() {
            return residueOnPrimary() != residueOnSecond();
        }

        String describe() {
            return "失败=" + (failure == null ? "无" : failure.getClass().getSimpleName())
                    + "，主库残骸[库存=" + stockOnPrimary + " 关单消息=" + messageOnPrimary + "]"
                    + "，第二库残骸[订单=" + orderOnSecond + "]"
                    + " → " + (partial() ? "半边提交" : (anyResidue() ? "两侧都有（异常）" : "无残骸"));
        }
    }

    /** 一个数据源 + 它上面的三个仓储（与被测事务边界共用同一个实例）。 */
    private record Harness(JdbcUnitOfWork unitOfWork,
                           JdbcStockRepository stock,
                           JdbcLocalMessageStore messages,
                           JdbcOrderRepository orders) {
    }

    // ------------------------------------------------------------------
    // 取证：全部走**直连**连接，不经过 ShardingSphere
    // ------------------------------------------------------------------

    private static List<String> tablesOn(HikariDataSource pool, String schema) throws SQLException {
        List<String> tables = new ArrayList<>();
        try (Connection connection = pool.getConnection();
             PreparedStatement ps = connection.prepareStatement(
                     "SELECT table_name FROM information_schema.tables"
                             + " WHERE table_schema = ? AND table_type = 'BASE TABLE' ORDER BY table_name")) {
            ps.setString(1, schema);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    tables.add(rs.getString(1));
                }
            }
        }
        return tables;
    }

    /** 每张分表的行数；表不存在时值为 {@code null}（而不是 0 —— 这两件事含义相反）。 */
    private static Map<String, Long> rowCounts(HikariDataSource pool, List<String> tables) throws SQLException {
        Map<String, Long> rows = new LinkedHashMap<>();
        try (Connection connection = pool.getConnection(); Statement statement = connection.createStatement()) {
            for (String table : tables) {
                try (ResultSet rs = statement.executeQuery("SELECT count(*) FROM " + table)) {
                    rows.put(table, rs.next() ? rs.getLong(1) : 0L);
                } catch (SQLException e) {
                    if (e.getErrorCode() != 1146) {
                        throw e;
                    }
                    rows.put(table, null);
                }
            }
        }
        return rows;
    }

    private static long count(HikariDataSource pool, String schema, String table,
                              String column, String value) throws SQLException {
        try (Connection connection = pool.getConnection();
             PreparedStatement ps = connection.prepareStatement(
                     "SELECT count(*) FROM " + schema + "." + table + " WHERE " + column + " = ?")) {
            ps.setString(1, value);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }

    /**
     * 22 位订单号，基因位精确可控（与 {@code ShardingRoutingIntegrationTest} 同一手法）。
     *
     * <p>刻意不用 {@code OrderNoGenerator} 生成：那样要反推 userId 才能得到指定的基因，
     * 而这里要验的恰恰是"给定基因 g 会路由到哪台库的哪张表"—— 把 g 直接写进位里，
     * 才是在验路由而不是在验发号。
     */
    private static String orderNo(int gene, int seq) {
        return ORDER_ID_RUN_STAMP + String.format("%02d", gene) + String.format("%03d", seq);
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 给每次用例一个不会撞车的 id 前缀。
     *
     * <p>为什么需要它：本测试要问的是"某一行<b>在不在</b>"，而 JUnit 不保证用例顺序，
     * 上一条用例留下的行会让下一条读到假阳性 —— 那正是"基准不稳、差值就没有意义"
     * 这条纪律在集成测试里的形态。
     */
    private static final class TestIds {

        static final TestIds INSTANCE = new TestIds();

        private final String prefix = "s28-" + Long.toString(System.nanoTime(), 36);
        private int counter;
        private int sequence;

        String prefix() {
            return prefix;
        }

        /** 一个本进程内唯一、且可被 LIKE 批量清理的 id。 */
        synchronized String next(String label) {
            return prefix + "-" + label + "-" + (++counter);
        }

        /**
         * 订单号的序号部分（3 位，0..999）。全局唯一 —— 订单号里没有文本前缀可用来区分用例，
         * 所以"不同用例不会撞上同一个订单号"这件事只能由这里保证。
         */
        synchronized int nextSeq() {
            int value = sequence++;
            if (value > 999) {
                throw new IllegalStateException("本次运行的订单号序号已用尽（999），"
                        + "需要把用例数降下来或把序号位加宽");
            }
            return value;
        }
    }
}
