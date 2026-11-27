package com.tradehub.app.storage.jdbc;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tradehub.app.config.TradeStorageProperties;
import com.tradehub.app.ledger.LedgerSnapshotSource;
import com.tradehub.app.ledger.ReconciliationTask;
import com.tradehub.app.order.OrderTimeoutSchedule;
import com.tradehub.app.order.OrderTransactionExecutor;
import com.tradehub.app.order.TradeTopics;
import com.tradehub.domain.ledger.Discrepancy;
import com.tradehub.domain.ledger.ReconciliationReport;
import com.tradehub.domain.ledger.ReconciliationService;
import com.tradehub.domain.ledger.TradeLedgerSnapshot;
import com.tradehub.domain.mq.DelayLevel;
import com.tradehub.domain.mq.LocalTransactionState;
import com.tradehub.domain.order.OrderNoGenerator;
import com.tradehub.domain.order.OrderRecord;
import com.tradehub.domain.order.PlaceOrderCommand;
import com.tradehub.domain.stock.StockDomainService.SkuStock;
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
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * <b>分片之后的对账</b>（#25-14）—— 补掉 {@code order-sharding-report.md} §7 里唯一一条被写成
 * 「<b>必须补</b>的下一步」的缺口。
 *
 * <h2>缺口原话是什么</h2>
 * <pre>
 *   | 分片后的对账 | ⚠️ 功能上正确但未被测试覆盖：JdbcLedgerSnapshotSource 读的是逻辑表 trade_order，
 *   |              ShardingSphere 会自动广播归并（不需要手写跨片查询）；但「归并后的结果对不对」
 *   |              没有测试，且分母口径（checkedItems）会从「一张表的行数」变成「4 张表的行数和」。
 *   |              真分库之后分母还要跨两个实例，这件事更没测 |
 * </pre>
 * 所以本类要回答的正好是三个问题，一个用例一个：
 * <ol>
 *   <li><b>归并后的结果对不对</b> —— {@code snapshot.orders()} 是否<b>逐行等于</b>所有物理分表的并集；</li>
 *   <li><b>分母口径</b> —— {@code checkedItems} 里的「订单数」是否真的是<b>分表行数之和</b>
 *       （而不是任何单张表的行数）；</li>
 *   <li><b>跨实例</b> —— 真分库形态下这一读是否真的伸到了第二个物理实例上。</li>
 * </ol>
 *
 * <h2>★ 为什么要两个臂，而不是选一个形态跑</h2>
 * 分片在本工程有两种真实形态，它们<b>不是同一个东西</b>：
 * <pre>
 *   单库臂（分表不分库）  4 张物理分表都在**同一个实例**上 —— #25-7 ~ #25-9 的形态
 *   真分库臂              库下标 1 的两张表在**第二个实例**上 —— #25-10 之后的形态
 * </pre>
 * 两者共用同一个归并引擎，但"归并"这件事在第二个形态里多经过了"跨数据源改写 + 执行"这一层。
 * 按本工程的纪律，这种"更强形态顺带覆盖了弱形态"的说法要么被测量，要么被标注成推理 ——
 * 所以两个臂都跑，而不是拿推理顶替一个臂。
 *
 * <h2>★ 期望值一律<b>直连</b>取，不经 ShardingSphere</h2>
 * "快照里的订单等于 4 张分表的并集"这句话里，右边那一半必须来自<b>另一条路径</b>：
 * 本类用普通 JDBC 连接逐台库、逐张表读，并且读的是<b>物理表名</b>
 * （由 {@link OrderNoGenerator.ShardSpec#locate} 推导，不是手抄）。
 * 若右边也用分片数据源读，这条断言就退化成"被测对象等于它自己"（第 #25-13 轮同一条纪律）。
 *
 * <h2>★ 它顺手逼出了一个真缺陷（#25-14）</h2>
 * 第一次运行时真分库臂当场报
 * {@code Table 'tradehub_shard_it3.trade_order_1_0' doesn't exist} ——
 * 原因不在取数代码，而在分片装配把 {@code actual-data-nodes} 写成了
 * {@code ds${0..1}.trade_order_${0..1}_${0..1}}：那是个笛卡尔积，展开出 8 个节点，
 * 其中 ds0 上的 {@code trade_order_1_*} 与 ds1 上的 {@code trade_order_0_*}
 * <b>物理上不存在</b>。带分片键的查询看不见它（库维度表达式会算出唯一数据源），
 * 所以 #25-10 那一轮（只测跨库写与按订单号点查）测不出来；
 * 而一旦查询不带分片键，ShardingSphere 会走<b>所有</b>声明过的节点。
 * 修在 {@code ShardingDataSourceConfiguration#crossDatabaseDataNodes}（逐个由
 * {@code ShardSpec#locate} 推导），离线守卫在
 * {@code ShardingRulesGuardTest#crossDatabaseDataNodesMatchThePhysicalLayout}。
 *
 * <h2>★ 平账是有说服力的，但只在配上反证之后</h2>
 * "对账报 0 差异"单独看说明不了什么 —— 一个只读了一张分表的实现同样会报 0。
 * 所以本类每个臂都配一条反证：<b>直连</b>从某一张分表里删掉一行订单，对账必须报出差异，
 * 且必须把那个订单号点名出来。正反两面合起来才排除"它其实没在工作"。
 *
 * <h2>分母这条断言的写法（以及为什么不调 {@code ReconciliationService} 的常量）</h2>
 * 期望的分母在测试里用<b>字面量系数</b>重算一遍：
 * <pre>
 *   checkedItems = 4 × 订单数 + 2 × SKU 并集 + 占用数 + 消息数 + 流水里的订单数
 * </pre>
 * 系数不取 {@code ReconciliationService} 的私有常量（也取不到），也不去问它 ——
 * 否则"两处同时漂移"会让这条断言永远成立。四个输入量则全部从<b>原始表</b>读出来。
 *
 * <h2>它需要什么</h2>
 * 两个 MySQL 8.4 实例（本机：{@code hub-mysql} 在 3306、{@code hub-mysql-shard1} 在 3308）。
 * 任一台连不上时整类 Skipped 并给出原因 —— 与本工程其它真库集成测试同一机制。
 */
@DisplayName("分片后的对账：归并读 / 分母口径 / 跨实例缺失（#25-14）")
class ShardingReconciliationIntegrationTest {

    /** 单库臂（分表不分库）自己的库。 */
    private static final String SCHEMA_SINGLE_DB = "tradehub_shard_it3s";

    /** 真分库臂的库名 —— 两个实例上<b>刻意相同</b>（理由见 {@code ShardingTwoDataSourceIntegrationTest}）。 */
    private static final String SCHEMA_CROSS_DB = "tradehub_shard_it3";

    private static final String HOST = System.getProperty("tradehub.mysql.host", "localhost");
    private static final int PORT_PRIMARY = Integer.parseInt(
            System.getProperty("tradehub.mysql.port", "3306"));
    private static final int PORT_SECOND = Integer.parseInt(
            System.getProperty("tradehub.mysql.secondPort", "3308"));
    private static final String USER = System.getProperty("tradehub.mysql.user", "hub");
    private static final String PASSWORD = System.getProperty("tradehub.mysql.password", "hub123456");

    /** 与生产装配同规格（见 {@code TradeOrderConfiguration#SHARD_SPEC}）。 */
    private static final OrderNoGenerator.ShardSpec SPEC = new OrderNoGenerator.ShardSpec(2, 2);

    /** 关单消息主题：对账用它判定"哪种消息代表关单意图"（不从字面量抄，取生产常量）。 */
    private static final String TIMEOUT_TOPIC = TradeTopics.ORDER_TIMEOUT;

    /**
     * 固定时钟：让六本账里的时刻列在两次运行之间可比。
     * 对账本身不依赖"现在几点"，依赖的是六本账彼此一致。
     */
    private static final Instant NOW = Instant.parse("2026-10-08T06:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    /**
     * 订单号的时间戳前缀（17 位）。
     *
     * <p>订单号必须是 22 位纯数字、第 18~19 位是分片基因，所以它<b>不能</b>带文本前缀来标记
     * "本次运行"。用运行时刻当前缀同时得到：跨运行不撞车、可被 {@code LIKE} 清理、
     * 且仍然是一条格式合法的订单号。
     */
    private static final String ORDER_ID_RUN_STAMP = DateTimeFormatter.ofPattern("yyyyMMddHHmmssSSS")
            .format(Instant.now().atZone(ZoneId.of("Asia/Shanghai")));

    /** 本进程内的订单号序号（3 位），保证不同用例不撞上同一个订单号。 */
    private static final AtomicInteger ORDER_SEQ = new AtomicInteger();

    private static HikariDataSource poolSingle;
    private static HikariDataSource poolPrimary;
    private static HikariDataSource poolSecond;

    private static Arm singleDb;
    private static Arm crossDb;

    private static String unavailableReason;

    // ------------------------------------------------------------------
    // 装配
    // ------------------------------------------------------------------

    @BeforeAll
    static void probeAndPrepare() throws SQLException {
        DriverManager.setLoginTimeout(3);
        try {
            ensureDatabaseExists(PORT_PRIMARY, SCHEMA_SINGLE_DB);
            ensureDatabaseExists(PORT_PRIMARY, SCHEMA_CROSS_DB);
            ensureDatabaseExists(PORT_SECOND, SCHEMA_CROSS_DB);
        } catch (SQLException e) {
            unavailableReason = "MySQL 不可达（" + HOST + ":" + PORT_PRIMARY + " 或 :" + PORT_SECOND
                    + "），跳过分片对账集成测试。本机起库方式见 E:\\Projects\\infra\\README.md（第十一节）。"
                    + "原因：" + e.getMessage();
            return;
        }

        poolSingle = pool(PORT_PRIMARY, SCHEMA_SINGLE_DB);
        poolPrimary = pool(PORT_PRIMARY, SCHEMA_CROSS_DB);
        poolSecond = pool(PORT_SECOND, SCHEMA_CROSS_DB);

        // 单库臂：4 张分表 + 规则之外的表，全部落在同一个实例上。
        // 建表用 unbounded 形态（shardDataSourceIndex = null）= "这个数据源要装下全部分片"。
        new TradeSchemaInitializer(poolSingle, SCHEMA_SINGLE_DB, SPEC, SqlDialect.MYSQL).initialize();
        singleDb = arm("单库臂（分表不分库）", SCHEMA_SINGLE_DB,
                new ShardingDataSourceConfiguration().buildShardedDataSource(
                        poolSingle, null, SPEC, storageProperties(SCHEMA_SINGLE_DB), SqlDialect.MYSQL,
                        new TradeSchemaInitializer(poolSingle, SCHEMA_SINGLE_DB, SPEC, SqlDialect.MYSQL)),
                poolSingle, poolSingle);

        // 真分库臂：两个实例各自只建属于自己库下标的那几张分表。
        // 这里显式各建一次（而不是靠 buildShardedDataSource 顺带做掉）——
        // 于是"哪台库上有哪些表"在装配阶段就是一个独立确定的事实。
        new TradeSchemaInitializer(poolPrimary, SCHEMA_CROSS_DB, SPEC, SqlDialect.MYSQL, 0).initialize();
        new TradeSchemaInitializer(poolSecond, SCHEMA_CROSS_DB, SPEC, SqlDialect.MYSQL, 1).initialize();
        crossDb = arm("真分库臂", SCHEMA_CROSS_DB,
                new ShardingDataSourceConfiguration().buildShardedDataSource(
                        poolPrimary, poolSecond, SPEC, storageProperties(SCHEMA_CROSS_DB), SqlDialect.MYSQL,
                        new TradeSchemaInitializer(poolPrimary, SCHEMA_CROSS_DB, SPEC, SqlDialect.MYSQL, 0)),
                poolPrimary, poolSecond);
    }

    /**
     * 一个臂：一个分片数据源 + 一套真仓储 + 一个真执行器 + 一个对账任务。
     *
     * <p>{@code primary} / {@code second} 是"取期望值时该直连哪台库"的依据；
     * 单库臂里两者是同一个池 —— 那是刻意的，不是笔误：单库臂上库下标 0/1 确实指向同一台机器。
     */
    private record Arm(String label,
                       String schema,
                       HikariDataSource primary,
                       HikariDataSource second,
                       JdbcStockRepository stock,
                       JdbcOrderRepository orders,
                       LedgerSnapshotSource snapshot,
                       OrderTransactionExecutor executor,
                       ReconciliationTask task) {

        /** 取期望值时该直连哪台库（由 {@code ShardSpec#locate} 给出的库下标决定）。 */
        HikariDataSource poolFor(int dataSourceIndex) {
            return dataSourceIndex == 0 ? primary : second;
        }
    }

    /**
     * 按<b>生产代码</b>装配一个臂。
     *
     * <p>事务边界、六个仓储、执行器、对账任务全部是生产类型；只有"数据源从哪来"由测试给
     * （因为测试要自己控制库名与实例）。这样做是为了让被测的取数路径
     * （{@link JdbcLedgerSnapshotSource}）跑在它真正会跑的那套装配里。
     */
    private static Arm arm(String label, String schema, DataSource sharded,
                           HikariDataSource primary, HikariDataSource second) {
        JdbcUnitOfWork unitOfWork = new JdbcUnitOfWork(sharded, SqlDialect.MYSQL);
        JdbcStockRepository stock = new JdbcStockRepository(unitOfWork, schema);
        JdbcOrderRepository orders = new JdbcOrderRepository(unitOfWork, schema);
        JdbcLocalTransactionLog txLog = new JdbcLocalTransactionLog(unitOfWork, schema, CLOCK);
        JdbcStockJournal journal = new JdbcStockJournal(unitOfWork, schema);
        JdbcLocalMessageStore messages = new JdbcLocalMessageStore(unitOfWork, schema, CLOCK);

        OrderTimeoutSchedule schedule =
                new OrderTimeoutSchedule(new ObjectMapper(), DelayLevel.MINUTES_30, 5, messages);
        OrderTransactionExecutor executor = new OrderTransactionExecutor(orders, stock, txLog, journal,
                unitOfWork, CLOCK, schedule);

        LedgerSnapshotSource source = new JdbcLedgerSnapshotSource(unitOfWork, schema);
        ReconciliationTask task =
                new ReconciliationTask(source, new ReconciliationService(TIMEOUT_TOPIC), CLOCK);
        return new Arm(label, schema, primary, second, stock, orders, source, executor, task);
    }

    private static void ensureDatabaseExists(int port, String schema) throws SQLException {
        // 不带库名的维护连接：库还不存在时只能这样连。
        try (Connection admin = DriverManager.getConnection(url(port, ""), USER, PASSWORD);
             Statement statement = admin.createStatement()) {
            statement.execute("CREATE DATABASE IF NOT EXISTS " + schema
                    + " DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin");
        }
    }

    private static String url(int port, String schema) {
        return "jdbc:mysql://" + HOST + ":" + port + "/" + schema;
    }

    private static HikariDataSource pool(int port, String schema) {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(url(port, schema));
        config.setUsername(USER);
        config.setPassword(PASSWORD);
        config.setMaximumPoolSize(4);
        config.setPoolName("recon-" + port + "-" + schema);
        config.setTransactionIsolation(SqlDialect.MYSQL.transactionIsolation());
        return new HikariDataSource(config);
    }

    private static TradeStorageProperties storageProperties(String schema) {
        return new TradeStorageProperties(true, url(PORT_PRIMARY, schema), USER, PASSWORD, schema, 4, true);
    }

    @AfterAll
    static void closePools() {
        // Arrays.asList 而不是 List.of —— 见 §3.36 缺陷 127（List.of 不收 null）。
        for (HikariDataSource p : java.util.Arrays.asList(poolSingle, poolPrimary, poolSecond)) {
            if (p != null) {
                p.close();
            }
        }
    }

    /**
     * 每个用例之前把两个臂的数据清空。
     *
     * <h2>为什么这里敢"整表清"，而 {@code ShardingTwoDataSourceIntegrationTest} 不敢</h2>
     * 那一边的库是共享的推断对象（它要断言"每台库上有哪些表"、行数要被跨用例比较），
     * 所以只能按 id 前缀清。这两个库是本类<b>独占</b>的（库名带 {@code _it3}），
     * 清空整表不会碰到别人的数据，也不会毁掉任何取证对象。
     *
     * <h2>为什么不吞"表不存在"</h2>
     * 清理语句是<b>按 {@code ShardSpec#locate} 推导出来的表名</b>发到它该在的那台库上的，
     * 所以一张表不存在只能说明装配/建表出了问题 —— 那必须当场红，
     * 而不是让后面的断言去背这个锅（那条经验的由来见 {@code ShardingTwoDataSourceIntegrationTest}：
     * 清理语句写错一列时，五条用例全在 {@code @BeforeEach} 里报错，栈里一行被测代码都没有）。
     */
    @BeforeEach
    void cleanUp() throws SQLException {
        Assumptions.assumeTrue(unavailableReason == null, unavailableReason);
        clearArm(singleDb);
        clearArm(crossDb);
    }

    private static void clearArm(Arm arm) throws SQLException {
        clear(arm.primary(), arm.schema(), TradeSchemaInitializer.NON_SHARDED_TABLES);
        for (int gene = 0; gene < SPEC.shardCount(); gene++) {
            OrderNoGenerator.ShardLocation location = SPEC.locate(gene);
            clear(arm.poolFor(location.dataSourceIndex()), arm.schema(),
                    List.of(location.tableName(TradeSchemaInitializer.TABLE_ORDER)));
        }
    }

    private static void clear(HikariDataSource pool, String schema, List<String> tables) throws SQLException {
        try (Connection connection = pool.getConnection();
             Statement statement = connection.createStatement()) {
            for (String table : tables) {
                statement.executeUpdate("DELETE FROM " + schema + "." + table);
            }
        }
    }

    // ------------------------------------------------------------------
    // 1. 归并读 + 分母口径（两个臂各一条）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("★ 单库臂：快照订单 = 4 张分表的并集，且分母真的是「4 张表行数之和」")
    void mergedReadCoversAllFourShardsOnOneInstance() throws SQLException {
        assertMergedReadCoversEveryShard(singleDb);
    }

    @Test
    @DisplayName("★ 真分库臂：快照订单 = **两台实例**上 4 张分表的并集（分母跨了实例）")
    void mergedReadSpansBothInstances() throws SQLException {
        assertMergedReadCoversEveryShard(crossDb);
    }

    /**
     * 一个臂上的完整验证：<b>铺满 4 张分表 → 直连求期望 → 比快照 → 比分母 → 比差异</b>。
     *
     * <p>四个基因各下一单（每单一个独立 SKU），于是每张物理分表恰好一行。
     * 选"一基因一单"而不是"若干单堆在一个分片上"，是为了让"每张分表都有行"成为
     * <b>构造出来的事实</b>，而不是事后希望它成立。
     */
    private void assertMergedReadCoversEveryShard(Arm arm) throws SQLException {
        List<String> placed = new ArrayList<>();
        for (int gene = 0; gene < SPEC.shardCount(); gene++) {
            placed.add(placeOrderOnShard(arm, gene));
        }

        // ---- 期望值：直连每一台库、每一张物理分表读出来（不经 ShardingSphere）----
        Map<String, Long> rowsPerShard = new LinkedHashMap<>();
        Map<String, String> expectedRowsById = new LinkedHashMap<>();
        Set<String> skuUniverse = new LinkedHashSet<>();
        for (int gene = 0; gene < SPEC.shardCount(); gene++) {
            OrderNoGenerator.ShardLocation location = SPEC.locate(gene);
            String table = location.tableName(TradeSchemaInitializer.TABLE_ORDER);
            HikariDataSource pool = arm.poolFor(location.dataSourceIndex());

            Map<String, String> rows = readOrderRows(pool, arm.schema(), table);
            rowsPerShard.put(table, (long) rows.size());
            rows.forEach(expectedRowsById::putIfAbsent);
            skuUniverse.addAll(distinctValues(pool, arm.schema(), table, "sku_id"));
        }

        // 前置条件：4 张分表每张都真的有行。某一张为空时，"跨分片归并"这句话在本用例里
        // 就无从验证 —— 所以这一条必须显式断言，而不是隐含在别处。
        assertThat(rowsPerShard.values())
                .as("%s：4 张物理分表必须每张都有行（实际 %s）；某一张为空时本用例证明不了归并真的跨了它",
                        arm.label(), rowsPerShard)
                .allMatch(count -> count > 0);
        assertThat(placed).as("四个基因各下一单，四单必须都真的落库了").hasSize(SPEC.shardCount());

        // ---- 快照（走分片数据源，这是被测对象）----
        TradeLedgerSnapshot snapshot = arm.snapshot().snapshot();
        Set<String> actualRows = new LinkedHashSet<>();
        for (OrderRecord order : snapshot.orders()) {
            actualRows.add(tuple(order));
        }

        assertThat(actualRows)
                .as("%s：快照里的订单必须**逐行等于**所有分表的并集。"
                        + "只比行数会让「丢一行、多一行」互相抵消；这里比的是每一行的业务字段。"
                        + "（时刻列不参与这条比对：它是两侧方言各自转换出来的，#25-9 已有专门的往返测试）",
                        arm.label())
                .isEqualTo(new LinkedHashSet<>(expectedRowsById.values()));

        // ---- 同一类语句的第二个消费方：排障端点的订单总数（也是不带分片键的表扫描）----
        // 它不参与对账，但修复前和取数一样会炸（同一条广播语句形态）——
        // 所以在这里把它一并变成实测，而不是在文档里写一句"按源码看它也会失败"。
        assertThat(arm.orders().count())
                .as("%s：JdbcOrderRepository#count()（排障端点用它报 orderCount）也是不带分片键的"
                        + "表扫描，必须归并到 %d 行；修复前它会去问不存在的分片表",
                        arm.label(), expectedRowsById.size())
                .isEqualTo(expectedRowsById.size());

        // ---- 分母口径：订单数必须是**分表行数之和**，不是任何单张表的行数 ----
        skuUniverse.addAll(distinctValues(arm.primary(), arm.schema(),
                TradeSchemaInitializer.TABLE_STOCK, "sku_id"));
        skuUniverse.addAll(distinctValues(arm.primary(), arm.schema(),
                TradeSchemaInitializer.TABLE_STOCK_JOURNAL, "sku_id"));
        int holds = countRows(arm.primary(), arm.schema(), TradeSchemaInitializer.TABLE_COUPON_HOLD);
        int messages = countRows(arm.primary(), arm.schema(), TradeSchemaInitializer.TABLE_MESSAGE);
        int journalOrders = countDistinct(arm.primary(), arm.schema(),
                TradeSchemaInitializer.TABLE_STOCK_JOURNAL, "order_id");

        // 系数刻意写成字面量（理由见类注释：不要让期望值与实现共用同一个常量）
        long expectedCheckedItems = 4L * expectedRowsById.size()
                + 2L * skuUniverse.size()
                + holds
                + messages
                + journalOrders;

        arm.task().runOnce();
        ReconciliationReport report = arm.task().lastReport();

        assertThat(report).as("对账任务必须留下一份结论（取数失败时它不会被覆盖）").isNotNull();
        assertThat(report.checkedItems())
                .as("%s：分母里的「订单数」必须等于 4 张分表行数之和（%d），而不是任何单张表的行数（%s）。"
                        + "若实现只读了其中一张分表，这个数会是 %d",
                        arm.label(), expectedRowsById.size(), rowsPerShard,
                        4L * rowsPerShard.values().stream().mapToLong(Long::longValue).max().orElse(0)
                                + 2L * skuUniverse.size() + holds + messages + journalOrders)
                .isEqualTo(expectedCheckedItems);
        assertThat(report.discrepancyCount())
                .as("%s：这一套账是照生产链路写出来的，必须为平", arm.label())
                .isZero();
        assertThat(report.emptyScope()).as("六本账都读到了，这是真的平，而不是「什么都没对上」").isFalse();

        System.out.println("[分片对账实测-" + arm.label() + "] 分表行数=" + rowsPerShard
                + " → 快照订单 " + snapshot.orders().size() + " 行 / 期望 " + expectedRowsById.size()
                + " 行；分母 checkedItems=" + report.checkedItems() + "（独立重算 " + expectedCheckedItems
                + "）差异=" + report.discrepancyCount());
    }

    // ------------------------------------------------------------------
    // 2. ★ 反证：分片上的缺失必须被对账看见（两个臂各一条）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("★★ 反证（真分库臂）：从**第二个实例**的某张分表里删掉一行，对账必须点名报出那一单")
    void orderMissingOnSecondInstanceIsCaught() throws SQLException {
        assertMissingShardRowIsCaught(crossDb, 2);
    }

    @Test
    @DisplayName("★★ 反证（单库臂）：从**非首个分片**里删掉一行，对账同样必须点名报出那一单")
    void orderMissingInNonFirstShardIsCaught() throws SQLException {
        assertMissingShardRowIsCaught(singleDb, 3);
    }

    /**
     * 反证：先让这套账平，再从某个分片上<b>直连</b>删掉一行订单，对账必须报出差异。
     *
     * <h2>为什么这是本类最重要的一条</h2>
     * "归并读对不对"这条断言，在"实现只读了一张分表"时同样可能通过 ——
     * 只要那一张恰好包含了被比对的全部行。删掉一行<b>不在首个分片</b>上的订单之后，
     * 一个只读首个分片的实现会<b>什么都察觉不到</b>（它本来就看不见这一行），
     * 而正确的实现必须报出"流水指向一个不存在的订单"。
     *
     * <p>删除用的是普通 JDBC 连接、打的是<b>物理表名</b>：这是在把"某张分片上少了一行"
     * 造成一个确定的事实，而不是去改任何一行被测代码。
     *
     * @param geneToBreak 删哪一张分表（由基因定位，表名与它在哪台库都从 {@code locate} 推导）
     */
    private void assertMissingShardRowIsCaught(Arm arm, int geneToBreak) throws SQLException {
        for (int gene = 0; gene < SPEC.shardCount(); gene++) {
            placeOrderOnShard(arm, gene);
        }
        arm.task().runOnce();
        // ⚠️ 先钉住"报告存在"，再去读它（#25-14 装置坑）：取数失败时 lastReport **保持 null**
        // 是 ReconciliationTask 的刻意设计（不把"这轮没对上"覆盖成"很干净"），
        // 但直接对 null 取 discrepancyCount() 会抛 NPE —— 一句话把"取数失败"说成"空指针"，
        // 排查方向完全错。上一轮同类教训：装置会说谎，而且说得比产品像真的。
        assertThat(arm.task().lastReport())
                .as("%s：第一轮取数必须成功。若这里是 null，说明快照取数抛了异常 —— "
                        + "去日志里找 ReconciliationTask 那条 ERROR，不要往下读 NPE", arm.label())
                .isNotNull();
        assertThat(arm.task().lastReport().discrepancyCount())
                .as("%s：先证明这套账本来是平的 —— 否则后面的差异可能来自别的原因", arm.label())
                .isZero();

        OrderNoGenerator.ShardLocation location = SPEC.locate(geneToBreak);
        String table = location.tableName(TradeSchemaInitializer.TABLE_ORDER);
        HikariDataSource pool = arm.poolFor(location.dataSourceIndex());
        Map<String, String> before = readOrderRows(pool, arm.schema(), table);
        assertThat(before).as("%s 上应当恰好有一行（本用例每个基因下一单）", table).hasSize(1);
        String victim = before.keySet().iterator().next();
        deleteOrder(pool, arm.schema(), table, victim);

        // (1) 快照必须真的少了这一行 —— 否则"对账报出差异"这句话可能由别的原因造成，
        //     而这条用例的本意是"归并读真的碰过这张分表"。
        TradeLedgerSnapshot snapshot = arm.snapshot().snapshot();
        assertThat(snapshot.orders()).extracting(OrderRecord::orderId)
                .as("%s：删掉的那一单必须从快照里消失（它落在 %s 上，说明这一读确实伸到了那里）",
                        arm.label(), table)
                .doesNotContain(victim)
                .hasSize(SPEC.shardCount() - 1);

        // (2) 对账必须报出差异，并且点名到那一单。只断言"差异 > 0"是不够的：
        //     任何一处不平都会让差异大于 0，而"点名"才说明它定位到了这张分片。
        arm.task().runOnce();
        ReconciliationReport report = arm.task().lastReport();
        assertThat(report.discrepancyCount())
                .as("%s：分片上的缺失必须被对账抓到", arm.label())
                .isGreaterThan(0);
        assertThat(report.byKind())
                .as("%s：这一单的流水净额不为 0、订单却不存在 → 必须报成孤儿流水", arm.label())
                .containsKey(Discrepancy.Kind.ORPHAN_STOCK_JOURNAL);
        assertThat(report.discrepancies()).extracting(Discrepancy::subject)
                .as("%s：差异必须点名到被删掉的那一单（%s）", arm.label(), victim)
                .contains(victim);

        System.out.println("[分片对账实测-反证-" + arm.label() + "] 从 " + table + " 删掉 " + victim
                + " → 快照 " + snapshot.orders().size() + " 行；差异 " + report.discrepancyCount()
                + " 条，种类=" + report.byKind());
    }

    // ------------------------------------------------------------------
    // 装置
    // ------------------------------------------------------------------

    /**
     * 在某张分表上下单：基因 = 该分片下标，于是调用 4 次正好铺满 4 张物理分表。
     *
     * <p>走的是<b>真执行器</b>（{@code OrderTransactionExecutor}），不是手写 INSERT ——
     * 这样六本账（订单 / 库存余额 / 库存流水 / 关单消息 / 事务裁决 / 优惠占用）
     * 是被生产链路写出来的，对账看到的才是真实的账。
     */
    private static String placeOrderOnShard(Arm arm, int gene) throws SQLException {
        String tag = arm.label().charAt(0) + "g" + gene;
        String skuId = ORDER_ID_RUN_STAMP + "-SKU-" + gene;
        String orderId = orderNo(gene, ORDER_SEQ.getAndIncrement());
        arm.stock().save(new SkuStock(skuId, 10, 0));
        LocalTransactionState state = arm.executor()
                .execute(new PlaceOrderCommand(orderId, tag + "-U", skuId, 1, 100L + gene));
        assertThat(state)
                .as("下单必须被裁决为 COMMIT（被业务拒绝时后面的断言会指向别处，读起来会完全跑偏）")
                .isEqualTo(LocalTransactionState.COMMIT);
        return orderId;
    }

    /**
     * 直连读一张物理分表：{@code order_id → 该行的业务字段元组}。
     *
     * <p>时刻列刻意<b>不进元组</b>：它由两侧方言各自转换（PG 的 {@code timestamptz} / MySQL 的
     * {@code DATETIME}），把它拼进来等于在测试里再造一遍时间转换 —— 那是 #25-9 的往返测试
     * 该负责的事，不是这一条要回答的问题。
     */
    private static Map<String, String> readOrderRows(HikariDataSource pool, String schema, String table)
            throws SQLException {
        Map<String, String> rows = new LinkedHashMap<>();
        String sql = "SELECT order_id, user_id, sku_id, quantity, amount_cents, status FROM "
                + schema + "." + table + " ORDER BY order_id";
        try (Connection connection = pool.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                rows.put(rs.getString("order_id"), String.join("|",
                        rs.getString("order_id"), rs.getString("user_id"), rs.getString("sku_id"),
                        String.valueOf(rs.getInt("quantity")), String.valueOf(rs.getLong("amount_cents")),
                        rs.getString("status")));
            }
        }
        return rows;
    }

    /** 快照那一侧的同一种元组（字段顺序必须与 {@link #readOrderRows} 逐字一致）。 */
    private static String tuple(OrderRecord order) {
        return String.join("|", order.orderId(), order.userId(), order.skuId(),
                String.valueOf(order.quantity()), String.valueOf(order.amountCents()),
                order.status().name());
    }

    private static Set<String> distinctValues(HikariDataSource pool, String schema, String table, String column)
            throws SQLException {
        Set<String> values = new LinkedHashSet<>();
        try (Connection connection = pool.getConnection();
             PreparedStatement ps = connection.prepareStatement(
                     "SELECT DISTINCT " + column + " FROM " + schema + "." + table);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                values.add(rs.getString(1));
            }
        }
        return values;
    }

    private static int countRows(HikariDataSource pool, String schema, String table) throws SQLException {
        try (Connection connection = pool.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SELECT count(*) FROM " + schema + "." + table)) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    private static int countDistinct(HikariDataSource pool, String schema, String table, String column)
            throws SQLException {
        try (Connection connection = pool.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(
                     "SELECT count(DISTINCT " + column + ") FROM " + schema + "." + table)) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    private static void deleteOrder(HikariDataSource pool, String schema, String table, String orderId)
            throws SQLException {
        try (Connection connection = pool.getConnection();
             PreparedStatement ps = connection.prepareStatement(
                     "DELETE FROM " + schema + "." + table + " WHERE order_id = ?")) {
            ps.setString(1, orderId);
            int affected = ps.executeUpdate();
            assertThat(affected).as("直连删掉那一行必须真的删掉了（affected=1）").isEqualTo(1);
        }
    }

    /**
     * 22 位订单号，基因位精确可控（与 {@code ShardingRoutingIntegrationTest} 同一手法）。
     *
     * <p>刻意不用 {@code OrderNoGenerator} 生成：那要先反推 userId 才能得到指定基因，
     * 而这里要验的恰恰是"给定基因会落到哪张分表"—— 把基因直接写进位里，
     * 才是在验路由与归并，而不是在验发号。
     */
    private static String orderNo(int gene, int seq) {
        return ORDER_ID_RUN_STAMP + String.format("%02d", gene) + String.format("%03d", seq % 1000);
    }
}
