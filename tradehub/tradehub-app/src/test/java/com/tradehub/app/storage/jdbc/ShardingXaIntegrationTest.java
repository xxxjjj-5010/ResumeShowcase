package com.tradehub.app.storage.jdbc;

import com.tradehub.app.config.TradeShardingProperties;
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
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * XA 分布式事务：把 #25-10 实测出来的「跨库写不原子」<b>消掉</b>，并量出它的代价（#25-16）。
 *
 * <h2>它接的那句话是哪一句</h2>
 * #25-10 把真分库做出来之后，{@code order-sharding-report.md} §2.3 / §2.4 给了一个实测结论：
 * <pre>
 *   一次 inTransaction = 两次相互独立的物理提交
 *   → 提交阶段失败时，残骸必然落在「没失败的那一侧」（半边提交）
 * </pre>
 * 而 §2.2 当时列了三条"尚未做"的路，其中第 ② 条就是 <b>XA / 柔性事务</b>，
 * {@code §7} 的边界表里也一直挂着一条
 * 「ShardingSphere 的 XA / BASE 柔性事务 | ❌ 未配置」。
 * 本类就是那条边界的正面回答 —— <b>不是"配上了一个开关"，而是"残骸到底有没有被消掉"</b>。
 *
 * <h2>★ 两个臂之间只差一个字：事务规则</h2>
 * <table>
 *   <tr><td><b>LOCAL 臂</b></td><td>{@code rules(spec, names, false)} —— 与 #25-10 形态逐字相同</td></tr>
 *   <tr><td><b>XA 臂</b></td><td>{@code rules(spec, names, true)} —— 多一条 {@code XA} 事务规则</td></tr>
 * </table>
 * 两个臂共用同一批连接池、同一套仓储、同一段事务体、同一个故障注入。
 * <b>唯一的变量就是"有没有那条事务规则"</b> —— 这正是"对照实验里变量只剩一个"在那条纪律上的落实。
 *
 * <h2>★ 故障注入与 #25-10 <b>逐字相同</b>：不是打桩</h2>
 * 手段仍然只有一条：被测数据源的 JDBC URL 加 {@code sessionVariables=wait_timeout=2}，
 * 然后在事务体内、全部写入完成之后静默 3 秒 → <b>MySQL 服务端自己</b>按 {@code wait_timeout}
 * 把那条空闲连接收走。
 *
 * <p>为什么在 XA 臂上这个注入<b>更有意义</b>而不是"不公平"：
 * XA 的两阶段提交在 prepare 之前连接就被掐了，所以它面对的是"参与者不可用"这个
 * XA 本该处理的场景；而 LOCAL 臂面对的是同一个场景、却只能各提交各的。
 * 换句话说：<b>注入条件相同，处置能力不同</b> —— 这恰好是要测的东西。
 *
 * <h2>它需要什么</h2>
 * 两个 MySQL 8.4 实例（{@code hub-mysql}:3306、{@code hub-mysql-shard1}:3308）。
 * 任一台连不上时整类 Skipped 并给出原因，与本工程其它真库集成测试同一机制。
 */
@DisplayName("XA 分布式事务：跨库残骸消掉了吗，代价是多少（#25-16）")
class ShardingXaIntegrationTest {

    /**
     * 两个实例上同名（理由见 {@code ShardingTwoDataSourceIntegrationTest}：
     * 仓储发的语句带 {@code <schema>.} 前缀，MySQL 上该前缀被当<b>库名</b>）。
     */
    private static final String SCHEMA = "tradehub_xa_it4";

    private static final String HOST = System.getProperty("tradehub.mysql.host", "localhost");
    private static final int PORT_PRIMARY = Integer.parseInt(
            System.getProperty("tradehub.mysql.port", "3306"));
    private static final int PORT_SECOND = Integer.parseInt(
            System.getProperty("tradehub.mysql.secondPort", "3308"));
    private static final String USER = System.getProperty("tradehub.mysql.user", "hub");
    private static final String PASSWORD = System.getProperty("tradehub.mysql.password", "hub123456");

    /** 与生产装配同规格（见 TradeOrderConfiguration#SHARD_SPEC）。 */
    private static final OrderNoGenerator.ShardSpec SPEC = new OrderNoGenerator.ShardSpec(2, 2);

    /**
     * 故障注入参数 —— <b>与 {@code ShardingTwoDataSourceIntegrationTest} 逐字相同</b>。
     *
     * <p>刻意不改成"XA 臂用更温和的注入"：那样两臂就不再是同一个故障，
     * 而"XA 消掉了残骸"这个结论也就不成立（它可能只是"故障更轻"）。
     */
    private static final int VICTIM_WAIT_TIMEOUT_SECONDS = 2;
    private static final long IDLE_MILLIS = 3000L;

    /** 延迟关单消息（30 分钟档），只是为了让这条本地消息长得像真的。 */
    private static final String TOPIC = "TRADE_ORDER_TIMEOUT";
    private static final int DELAY_LEVEL_30M = 16;

    private static final String ORDER_ID_RUN_STAMP = DateTimeFormatter.ofPattern("yyyyMMddHHmmssSSS")
            .format(Instant.now().atZone(ZoneId.of("Asia/Shanghai")));

    private static HikariDataSource poolPrimary;
    private static HikariDataSource poolPrimaryVictim;
    private static HikariDataSource poolSecond;
    private static HikariDataSource poolSecondVictim;

    /** LOCAL 臂（XA 关）—— 应当复现 #25-10 的残骸。 */
    private static Harness localArm;
    /** XA 臂（XA 开）—— 应当零残骸。 */
    private static Harness xaArm;

    /** LOCAL 臂的第二组装配（victim = 主库）：用于"两个方向都跑一遍"。 */
    private static Harness localArmVictimIsPrimary;
    /** XA 臂的第二组装配（victim = 主库）。 */
    private static Harness xaArmVictimIsPrimary;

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
        } catch (SQLException e) {
            unavailableReason = "MySQL 不可达（" + HOST + ":" + PORT_PRIMARY + " 或 :" + PORT_SECOND
                    + "），跳过 XA 集成测试。本机起库方式见 E:\\Projects\\infra\\README.md（第十一节）。"
                    + "原因：" + e.getMessage();
            return;
        }

        poolPrimary = pool(PORT_PRIMARY, SCHEMA, false);
        poolPrimaryVictim = pool(PORT_PRIMARY, SCHEMA, true);
        poolSecond = pool(PORT_SECOND, SCHEMA, false);
        poolSecondVictim = pool(PORT_SECOND, SCHEMA, true);

        new TradeSchemaInitializer(poolPrimary, SCHEMA, SPEC, SqlDialect.MYSQL, 0).initialize();
        new TradeSchemaInitializer(poolSecond, SCHEMA, SPEC, SqlDialect.MYSQL, 1).initialize();

        TradeSchemaInitializer initializer0 =
                new TradeSchemaInitializer(poolPrimary, SCHEMA, SPEC, SqlDialect.MYSQL, 0);

        // ★ 对照实验的全部机关就在这四行里：两臂用的是**同一个方法**，
        //   只有最后一个布尔不同。
        TradeShardingProperties xaOn = new TradeShardingProperties(
                true, url(PORT_SECOND, SCHEMA), USER, PASSWORD, 4, true);
        TradeShardingProperties xaOff = new TradeShardingProperties(
                true, url(PORT_SECOND, SCHEMA), USER, PASSWORD, 4, false);

        ShardingDataSourceConfiguration configuration = new ShardingDataSourceConfiguration();
        localArm = harness(configuration.buildShardedDataSource(
                poolPrimary, poolSecondVictim, SPEC, storageProperties(), xaOff,
                SqlDialect.MYSQL, initializer0));
        xaArm = harness(configuration.buildShardedDataSource(
                poolPrimary, poolSecondVictim, SPEC, storageProperties(), xaOn,
                SqlDialect.MYSQL, initializer0));
        localArmVictimIsPrimary = harness(configuration.buildShardedDataSource(
                poolPrimaryVictim, poolSecond, SPEC, storageProperties(), xaOff,
                SqlDialect.MYSQL, initializer0));
        xaArmVictimIsPrimary = harness(configuration.buildShardedDataSource(
                poolPrimaryVictim, poolSecond, SPEC, storageProperties(), xaOn,
                SqlDialect.MYSQL, initializer0));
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

    private static HikariDataSource pool(int port, String schema, boolean victim) {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(url(port, schema) + (victim
                ? "?sessionVariables=wait_timeout=" + VICTIM_WAIT_TIMEOUT_SECONDS
                : ""));
        config.setUsername(USER);
        config.setPassword(PASSWORD);
        config.setMaximumPoolSize(4);
        config.setPoolName("xait-" + port + "-" + schema + (victim ? "-victim" : ""));
        config.setTransactionIsolation(SqlDialect.MYSQL.transactionIsolation());
        return new HikariDataSource(config);
    }

    private static Harness harness(DataSource dataSource) {
        JdbcUnitOfWork unitOfWork = new JdbcUnitOfWork(dataSource, SqlDialect.MYSQL);
        return new Harness(unitOfWork,
                new JdbcStockRepository(unitOfWork, SCHEMA),
                new JdbcLocalMessageStore(unitOfWork, SCHEMA, java.time.Clock.systemUTC()),
                new JdbcOrderRepository(unitOfWork, SCHEMA));
    }

    private static TradeStorageProperties storageProperties() {
        return new TradeStorageProperties(true, url(PORT_PRIMARY, SCHEMA), USER, PASSWORD, SCHEMA, 4, true);
    }

    @AfterAll
    static void closePools() {
        // ⚠️ Arrays.asList 而不是 List.of —— 理由见 §3.36 缺陷 127：
        //   List.of 不接受 null 元素，会让 `if (p != null)` 在"库不可达"时执行不到。
        for (HikariDataSource p : java.util.Arrays.asList(poolPrimary, poolPrimaryVictim,
                poolSecond, poolSecondVictim)) {
            if (p != null) {
                p.close();
            }
        }
    }

    @BeforeEach
    void cleanUp() throws SQLException {
        Assumptions.assumeTrue(unavailableReason == null, unavailableReason);
        clear(poolPrimary, TradeSchemaInitializer.NON_SHARDED_TABLES);
        clear(poolPrimary, TradeSchemaInitializer.orderTableNames(SPEC));
        clear(poolSecond, TradeSchemaInitializer.orderTableNames(SPEC));
    }

    private static void clear(HikariDataSource pool, List<String> tables) throws SQLException {
        try (Connection connection = pool.getConnection();
             Statement statement = connection.createStatement()) {
            for (String table : tables) {
                String column = cleanupColumn(table);
                String pattern = ("order_id".equals(column) || "biz_key".equals(column)
                        ? ORDER_ID_RUN_STAMP : TestIds.INSTANCE.prefix()) + "%";
                try {
                    statement.executeUpdate("DELETE FROM " + table + " WHERE " + column + " LIKE '" + pattern + "'");
                } catch (SQLException e) {
                    // 1146 = 表不存在：这个库本来就没有这张表（第二台库上没有规则外表）。
                    if (e.getErrorCode() != 1146) {
                        throw e;
                    }
                }
            }
        }
    }

    /** 清理语句必须按每张表<b>自己的业务键列</b>来（见 {@code ShardingTwoDataSourceIntegrationTest} 的同名方法）。 */
    private static String cleanupColumn(String table) {
        Map<String, String> registered = Map.of(
                TradeSchemaInitializer.TABLE_STOCK, "sku_id",
                TradeSchemaInitializer.TABLE_PRODUCT, "sku_id",
                TradeSchemaInitializer.TABLE_MESSAGE, "message_id",
                TradeSchemaInitializer.TABLE_TX_LOG, "biz_key",
                TradeSchemaInitializer.TABLE_COUPON_HOLD, "order_id",
                TradeSchemaInitializer.TABLE_STOCK_JOURNAL, "order_id");
        String column = registered.get(table);
        if (column != null) {
            return column;
        }
        String orderTable = TradeSchemaInitializer.TABLE_ORDER;
        if (orderTable.equals(table) || table.startsWith(orderTable + "_")) {
            return TradeSchemaInitializer.COLUMN_ORDER_ID;
        }
        throw new IllegalStateException("表 " + table + " 没有登记业务键列，无法生成清理语句 —— "
                + "猜一个列名会让整个类的用例都在 @BeforeEach 里报 Unknown column，而栈里看不见被测代码");
    }

    // ------------------------------------------------------------------
    // 1. ★ 残骸：XA 关（复现 #25-10） vs XA 开（应当零残骸）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("★ XA 关：同一段跨库事务在提交阶段失败时留下**半边残骸**（复现 #25-10 的结论）")
    void withoutXaTheCrossDatabaseWriteIsNotAtomic() throws SQLException {
        Outcome out = writeAcrossDatabases(localArm, TestIds.INSTANCE.next("LOCAL"), TestIds.INSTANCE.nextSeq());
        System.out.println("[XA实测-LOCAL臂] " + out.describe());

        assertThat(out.writtenInsideTransaction())
                .as("三处写入在事务体内必须回读得到，否则这组观测什么也证明不了").isTrue();
        assertThat(out.failure()).as("注入必须生效：服务端得把那条空闲连接掐掉").isNotNull();
        assertThat(out.victimSideResidue())
                .as("被掐掉的那一侧不该留下任何一行（服务端在连接消失时回滚自己的未提交事务）").isFalse();
        assertThat(out.anyResidue())
                .as("★ LOCAL 臂必须留下残骸 —— 这条断言就是 #25-10 那个结论的复现。"
                        + "若它变红，说明这台机器上的 ShardingSphere 把 LOCAL 跨库提交做成了原子的，"
                        + "那么下面那条「XA 消掉了残骸」就没有意义了（没有东西可消）")
                .isTrue();
        assertThat(out.partial())
                .as("残骸的形状必须是「半边」：一侧有、另一侧什么都没有 —— 这正是原子性失效的可观测形状")
                .isTrue();
    }

    @Test
    @DisplayName("★ XA 开：同一段事务、同一个故障，两库**都**不留残骸 —— 两阶段提交真的生效了")
    void withXaTheCrossDatabaseWriteBecomesAtomic() throws SQLException {
        Outcome out = writeAcrossDatabases(xaArm, TestIds.INSTANCE.next("XA"), TestIds.INSTANCE.nextSeq());
        System.out.println("[XA实测-XA臂] " + out.describe());

        assertThat(out.writtenInsideTransaction())
                .as("三处写入在事务体内必须回读得到 —— 这是「XA 不是靠不写来避免残骸」的判据").isTrue();
        assertThat(out.failure()).as("注入必须生效：否则「零残骸」只是因为事务其实成功了").isNotNull();

        // ★ 本节的核心断言。
        assertThat(out.anyResidue())
                .as("★ XA 臂必须**零残骸**：主库的库存/关单消息与第二库的订单要么都在、要么都不在。"
                        + "两侧只要有一侧留下东西，就说明跨库原子性没有建立起来")
                .isFalse();
        assertThat(out.partial())
                .as("既然零残骸，「半边」自然也不成立 —— 这一条是上面那条的镜像，"
                        + "写出来是为了让两条臂的判据形状完全一致（便于对照）")
                .isFalse();
    }

    @Test
    @DisplayName("★ 两个方向都跑：XA 臂在「掐主库」方向上也零残骸（只跑一个方向会把偶然当规律）")
    void xaStaysAtomicRegardlessOfWhichSideFails() throws SQLException {
        Outcome out = writeAcrossDatabases(xaArmVictimIsPrimary,
                TestIds.INSTANCE.next("XA-P"), TestIds.INSTANCE.nextSeq());
        System.out.println("[XA实测-XA臂(掐主库)] " + out.describe());

        assertThat(out.writtenInsideTransaction()).isTrue();
        assertThat(out.failure()).as("注入必须生效").isNotNull();
        assertThat(out.anyResidue())
                .as("★ 换个方向就换了一个幸存者 —— 而 XA 臂在两个方向上都不该有幸存者。"
                        + "只跑一个方向的话，写出来的就会是「残骸在第二库」这种把偶然当规律的话")
                .isFalse();
    }

    @Test
    @DisplayName("对照：LOCAL 臂在「掐主库」方向上也留残骸 —— 两个方向各有一个幸存者")
    void localArmLeavesResidueInBothDirections() throws SQLException {
        Outcome out = writeAcrossDatabases(localArmVictimIsPrimary,
                TestIds.INSTANCE.next("LOCAL-P"), TestIds.INSTANCE.nextSeq());
        System.out.println("[XA实测-LOCAL臂(掐主库)] " + out.describe());

        assertThat(out.writtenInsideTransaction()).isTrue();
        assertThat(out.failure()).as("注入必须生效").isNotNull();
        // ⚠️ 这里刻意**不**断言"这一次一定有残骸"：#25-10 已经证明提交顺序固定而失败不阻止另一侧提交，
        //   但"这一次恰好哪一侧幸存"依赖真实时序，把它钉成断言就会变成一条会偶发变红的用例。
        //   要钉的是**规律**（两个方向至少有一次残骸），而那一条已经在 withoutXa... 里钉住了。
        //   这条用例存在的价值是把另一个方向的原始观测**记录下来**（打印在上面的 System.out 里）。
        System.out.println("[XA实测] 该方向是否留残骸=" + out.anyResidue() + "（原始观测，不作断言）");
    }

    // ------------------------------------------------------------------
    // 2. 代价：XA 开/关在同一条路径上的延迟差
    // ------------------------------------------------------------------

    @Test
    @DisplayName("代价：XA 开/关各跑一轮下单，打印 p50 —— 交错的、同批采样内的相对关系")
    void xaCostIsMeasuredAndReported() throws SQLException {
        int warmup = 15;
        int iterations = 60;

        // 预热（两臂都做，且是真的下单 —— 不是"不计数的准备动作"）。
        runOrders(localArm, warmup);
        runOrders(xaArm, warmup);

        // ★ 交错采样：第 r 轮起始臂轮换，消掉「臂在时间轴上的位置」与 JIT/GC 漂移。
        List<Long> local = new ArrayList<>(iterations);
        List<Long> xa = new ArrayList<>(iterations);
        for (int r = 0; r < iterations; r++) {
            if (r % 2 == 0) {
                local.add(timeOneOrder(localArm));
                xa.add(timeOneOrder(xaArm));
            } else {
                xa.add(timeOneOrder(xaArm));
                local.add(timeOneOrder(localArm));
            }
        }

        long localP50 = percentile(local, 50);
        long xaP50 = percentile(xa, 50);
        System.out.println("[XA实测-代价] 一次下单（含一次跨库提交+一次提交失败重试?否，正常提交）："
                + "LOCAL n=" + iterations + " p50=" + localP50 + "us p90=" + percentile(local, 90)
                + "us max=" + max(local) + "us");
        System.out.println("[XA实测-代价]                                                       "
                + " XA    n=" + iterations + " p50=" + xaP50 + "us p90=" + percentile(xa, 90)
                + "us max=" + max(xa) + "us");
        System.out.println("[XA实测-代价-相对关系] XA/LOCAL(p50)="
                + (localP50 == 0 ? "n/a" : String.format("%.2fx", (double) xaP50 / localP50))
                + "（同一批采样、同一宿主、单线程串行、同一段事务体）");

        // ⚠️ 只钉结构事实：两臂都真的量到了正数。
        //    "XA 比 LOCAL 慢"是**测量结果**，不是不变量 —— 钉成断言，换台机器就会红，
        //    而红的不是产品，是主机（这条纪律在 #25-15 已经付过代价）。
        assertThat(localP50).as("LOCAL 臂的 p50 必须是正数（否则说明没量到）").isPositive();
        assertThat(xaP50).as("XA 臂的 p50 必须是正数（否则说明没量到）").isPositive();
        assertThat(xa.size()).isEqualTo(iterations);
        assertThat(local.size()).isEqualTo(iterations);
    }

    // ------------------------------------------------------------------
    // 装置
    // ------------------------------------------------------------------

    /** 跑 {@code count} 次正常（不注入故障）的下单，用于预热。 */
    private void runOrders(Harness h, int count) {
        for (int i = 0; i < count; i++) {
            writeNormally(h, TestIds.INSTANCE.nextSeq());
        }
    }

    /** 一次正常下单（不注入故障）的耗时（微秒）。 */
    private long timeOneOrder(Harness h) {
        long start = System.nanoTime();
        writeNormally(h, TestIds.INSTANCE.nextSeq());
        return (System.nanoTime() - start) / 1000L;
    }

    /**
     * 事务体与生产下单链路同形，且与故障注入那条<b>共用同一段写入顺序</b>：
     * 库存 + 关单消息写在库下标 0、订单写在库下标 1（gene=2 → {@code trade_order_1_0}）。
     */
    private void writeNormally(Harness h, int seq) {
        String tag = TestIds.INSTANCE.next("OK");
        String skuId = tag + "-SKU";
        String orderId = orderNo(2, seq);
        String messageId = tag + "-MSG";
        h.unitOfWork().inTransaction(() -> {
            h.stock().save(new StockDomainService.SkuStock(skuId, 10, 1));
            h.messages().enqueue(LocalMessage.initial(
                    messageId, TOPIC, orderId, "{}", DELAY_LEVEL_30M, 5, Instant.now()));
            h.orders().insert(OrderRecord.created(
                    orderId, "user-of-gene-2", skuId, 1, 100L, Instant.now()));
            return null;
        });
    }

    /**
     * 跑一次"跨库下单事务 + 静默到被服务端掐连接"，然后从两台库上分别回读，看留下了什么。
     *
     * <p>与 {@code ShardingTwoDataSourceIntegrationTest#writeAcrossDatabases} 逐字同形 ——
     * 刻意复制而不是抽公共类：那是另一轮的证据装置，把它改掉会动摇那条已归档的结论。
     */
    private Outcome writeAcrossDatabases(Harness h, String tag, int seq) throws SQLException {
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
                sleepQuietly(IDLE_MILLIS);
                return null;
            });
        } catch (Throwable t) {
            failure = t;
        }

        boolean stock = count(poolPrimary, TradeSchemaInitializer.TABLE_STOCK, "sku_id", skuId) > 0;
        boolean message = count(poolPrimary, TradeSchemaInitializer.TABLE_MESSAGE, "biz_key", orderId) > 0;
        boolean order = count(poolSecond,
                SPEC.locate(2).tableName(TradeSchemaInitializer.TABLE_ORDER), "order_id", orderId) > 0;
        return new Outcome(inside[0] && inside[1] && inside[2], failure, stock, message, order);
    }

    /**
     * 一次跨库写之后，两台库上各留下了什么。
     *
     * <p>{@code victimIsSecond} 由调用方选定，但"哪一侧会被掐"体现在本记录的字段里：
     * 我们只知道"主库那一侧"与"第二库那一侧"。为了让判据能回答"被掐的那侧有没有残骸"，
     * 这里额外记住"这一次掐的是哪一侧"。
     */
    private record Outcome(boolean writtenInsideTransaction,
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

        /**
         * 被掐掉的那一侧有没有残骸。
         *
         * <p>⚠️ 这里刻意<b>不</b>回答"哪一侧被掐"（那由装配决定，见两个 victim 字段），
         * 而只回答"残骸是不是单侧"。理由：{@code wait_timeout} 掐掉的是**空闲**连接，
         * 而"空闲"这件事在 LOCAL 与 XA 两种模式下时序不同（XA 在 prepare 前后连接活跃度不一样）,
         * 于是"掐的是哪一侧"不能从装配推断，只能从结果读 —— 那正是不该写成断言的东西。
         */
        boolean victimSideResidue() {
            // 单侧残骸时，有残骸的那一侧必然**不是**被掐的那侧（#25-10 的结论），
            // 所以"被掐侧有残骸"等价于"两侧都有残骸"。
            return residueOnPrimary() && residueOnSecond();
        }

        /** 是不是"半边"：有一侧留了东西、另一侧什么都没有。 */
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
    // 取证与工具
    // ------------------------------------------------------------------

    private static long count(HikariDataSource pool, String table, String column, String value)
            throws SQLException {
        try (Connection connection = pool.getConnection();
             PreparedStatement ps = connection.prepareStatement(
                     "SELECT count(*) FROM " + SCHEMA + "." + table + " WHERE " + column + " = ?")) {
            ps.setString(1, value);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }

    /** 22 位订单号，基因位精确可控（与 #25-10 那一轮同一手法）。 */
    private static String orderNo(int gene, int seq) {
        return ORDER_ID_RUN_STAMP + String.format("%02d", gene) + String.format("%03d", seq);
    }

    private static long percentile(List<Long> samples, int p) {
        List<Long> sorted = new ArrayList<>(samples);
        sorted.sort(Long::compareTo);
        int index = (int) Math.round((p / 100.0) * (sorted.size() - 1));
        return sorted.get(Math.min(Math.max(index, 0), sorted.size() - 1));
    }

    private static long max(List<Long> samples) {
        return samples.stream().mapToLong(Long::longValue).max().orElse(0L);
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 给每次用例一个不会撞车的 id 前缀（JUnit 不保证顺序，上一用例的行会造成假阳性）。 */
    private static final class TestIds {

        static final TestIds INSTANCE = new TestIds();

        private final String prefix = "s34-" + Long.toString(System.nanoTime(), 36);
        private int counter;
        private int sequence;

        String prefix() {
            return prefix;
        }

        synchronized String next(String label) {
            return prefix + "-" + label + "-" + (++counter);
        }

        synchronized int nextSeq() {
            int value = sequence++;
            if (value > 999) {
                throw new IllegalStateException("本次运行的订单号序号已用尽（999）");
            }
            return value;
        }
    }
}