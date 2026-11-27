package com.tradehub.app.storage.jdbc;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tradehub.app.config.TradeStorageProperties;
import com.tradehub.app.order.OrderTimeoutSchedule;
import com.tradehub.app.order.OrderTransactionExecutor;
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
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * <b>分片之后的三笔代价，量出来</b>（#25-15）——
 * 补掉 {@code order-sharding-report.md} §7 里那两条被写成「未测」的边界：
 *
 * <pre>
 *   | 跨库写的性能代价 | ❌ 未测。分库后一次下单要多一次物理提交，但本文档**没有任何延迟数字** ——
 *   |                 不要从这里读出「分库大概慢多少」 |
 *   | 路由开销的量化（单表 vs 分表点查延迟） | ❌ 未测。分表在单库上通常**更慢**
 *   |                 （多一次 SQL 解析与路由），这个代价需要量出来才诚实 |
 * </pre>
 *
 * <h2>三个臂 —— 唯一的变量是「表落在几个实例上」</h2>
 * <pre>
 *   L0 不分片（单表）      订单表就是一张 trade_order，**完全不装分片数据源**
 *   L1 分表单库           4 张物理分表都在一个实例上        —— #25-7 ~ #25-9 的形态
 *   L2 真分库             库下标 1 的两张表在第二个实例上    —— #25-10 之后的形态
 * </pre>
 * 三个臂跑的是<b>同一套生产类型</b>（{@link JdbcUnitOfWork} + 六个真 Jdbc 仓储 +
 * {@link OrderTransactionExecutor}），只有"数据源从哪来"由测试给。
 * 于是 <b>L0→L1</b> 的差就是<h3>路由开销</h3>（ShardingSphere 的解析 + 改写 + 单节点定向），
 * <b>L1→L2</b> 的差就是<h3>跨库那一次额外的物理提交</h3>。
 * 这两件事正是 §7 那两行想说而没说出数字的东西。
 *
 * <h2>★ 为什么三个臂必须在同一个 JVM 里<b>交错</b>测</h2>
 * 先说清楚不这么做会错在哪：若"先把 L0 跑满 1000 次、再跑 L1、最后跑 L2"，
 * 那么 JIT 是<b>一路上涨</b>的 —— 排在最后的臂拿到的是编译得最热的代码，
 * 于是"最后一个臂最快"会成为一件与分片无关、却必然发生的事。
 * 同理，宿主机上一阵 GC 或一个后台进程，也会整段地落进某一个臂的样本里。
 *
 * <p>所以这里的采样是<b>轮转交错</b>的：第 r 轮依次访问三个臂，且每轮把起始臂
 * 轮换一位（{@code (r + k) % 3}）。两件事同时被消掉 ——
 * <b>臂在时间轴上的位置</b>（每个臂占据每个位置的机会相等）与
 * <b>JIT/GC 的整体漂移</b>（三个臂共享同一段热机状态）。
 *
 * <h2>★ 断言只钉「结构事实」，不钉「谁更快」</h2>
 * 这是本类最容易写歪的一处。本类断言的是：
 * <ul>
 *   <li>三个臂<b>铺出来的订单号序列逐字相同</b>，且<b>读回同一行</b>（同一条逻辑操作）；</li>
 *   <li>三个臂的 {@code count()} 相等；</li>
 *   <li>每一次点查都真的返回了一行（不是查了个空）、每一次下单都裁决为
 *       {@link LocalTransactionState#COMMIT}、每一单都真的落了库。</li>
 * </ul>
 * <b>不</b>断言"L2 比 L1 慢"。理由有两条，而且这两条合起来才是完整的：
 * <ol>
 *   <li>那是一个<b>测量结果</b>，不是一个不变量 —— 把它写成断言，这条测试会在
 *       换一台机器、换一个 JVM 版本时以"产品坏了"的样子变红；</li>
 *   <li>更重要：本类要交付的是<b>数</b>。数写在输出里（并原样进文档），
 *       而不是化成一个"通过/失败"。把 p50 的比值写成 {@code isGreaterThan(1.0)}，
 *       只会让下一个人以为"快慢已经被验证过了"，从而不再去看那两个数到底差多少。</li>
 * </ol>
 *
 * <h2>⚠️ 这些数字的边界（必须与数字一起读，不能只抄数字）</h2>
 * <ul>
 *   <li><b>单机同宿主。</b>三个臂都在本机（{@code hub-mysql} 3306 /
 *       {@code hub-mysql-shard1} 3308），走回环网络。所以 L2 量到的是
 *       "多一次路由 + 多一次物理提交"，<b>不含</b>跨机网络延迟 ——
 *       真实分库若跨机，这一项还要再叠上网络往返；</li>
 *   <li><b>单线程串行。</b>这里没有任何并发，所以这些是<b>延迟</b>数字，
 *       不是吞吐/容量数字；并发下的相互影响（行锁竞争、连接池排队）不在此列；</li>
 *   <li><b>绝对值不可移植。</b>绝对值里含 JIT、驱动版本、连接池与宿主机负载；
 *       可在本机反复复现的是<b>同一批采样内的相对关系</b>；</li>
 *   <li><b>★ 一次调用里有一个与 SQL 无关的固定开销</b>：本机"取一条连接 + 一次往返"
 *       本身就在 <b>毫秒量级</b>（由 Docker Desktop 的端口转发 → WSL2 → 容器造成）。
 *       所以本类另测了一条<b>装置地板</b>（{@link #deviceFloorCost}，裸 {@code SELECT 1}）——
 *       判断"路由 / 跨库到底加了多少钱"要用<b>相减</b>，
 *       而不是拿两个含同一常数的数<b>相除</b>；</li>
 *   <li><b>打开分片本身有进程内副作用</b>（§5.3：ShardingSphere 会建一个 H2 内存库、
 *       多一个连接池）。它发生在<b>装配期</b>，不在被测量的区间里 ——
 *       但"打开分片"的成本不只在这张表里，这一条一并记下。</li>
 * </ul>
 *
 * <h2>它需要什么</h2>
 * 两个 MySQL 8.4 实例（与 {@code ShardingReconciliationIntegrationTest} 同一套）。
 * 任一台连不上时整类 Skipped 并给出原因。
 */
@DisplayName("分片的三笔代价：路由开销 / 广播读 / 跨库写（#25-15）")
class ShardingLayoutCostIntegrationTest {

    /** L0 不分片 —— 订单表就是一张 {@code trade_order}。 */
    private static final String SCHEMA_PLAIN = "tradehub_shard_it3p";

    /** L1 单库臂（分表不分库）。 */
    private static final String SCHEMA_SINGLE = "tradehub_shard_it3s";

    /** L2 真分库臂的库名 —— 两个实例上刻意相同。 */
    private static final String SCHEMA_CROSS = "tradehub_shard_it3";

    private static final String HOST = System.getProperty("tradehub.mysql.host", "localhost");
    private static final int PORT_PRIMARY = Integer.parseInt(
            System.getProperty("tradehub.mysql.port", "3306"));
    private static final int PORT_SECOND = Integer.parseInt(
            System.getProperty("tradehub.mysql.secondPort", "3308"));
    private static final String USER = System.getProperty("tradehub.mysql.user", "hub");
    private static final String PASSWORD = System.getProperty("tradehub.mysql.password", "hub123456");

    private static final OrderNoGenerator.ShardSpec SPEC = new OrderNoGenerator.ShardSpec(2, 2);

    private static final Instant NOW = Instant.parse("2026-10-08T06:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    /** 订单号前缀（17 位），与 #25-14 同一手法：跨运行不撞车、且仍是合法订单号。 */
    private static final String ORDER_ID_RUN_STAMP = DateTimeFormatter.ofPattern("yyyyMMddHHmmssSSS")
            .format(Instant.now().atZone(ZoneId.of("Asia/Shanghai")));

    /**
     * 三个臂共用的 SKU 命名空间 —— 刻意<b>不按臂区分</b>。
     *
     * <p>第一版按"库名的最后一个字符"给每个臂各发一份独立 SKU，于是同一个订单在三个臂里
     * 读回来的 {@code sku_id} 必然不同，那三条元组<b>永远不可能相等</b> ——
     * "三个臂读回同一行"这条前提断言当场就红了。
     * ⚠️ 那次差异是<b>我自己造出来的，不是布局造出来的</b>：三个臂各自在不同的库（schema）里，
     * 同名 SKU 之间不存在任何冲突，所以"共用同一批 SKU"才是这里正确的对照。
     */
    private static final String SKU_PREFIX = ORDER_ID_RUN_STAMP + "-COST";

    /** 下单的 userId。同样三臂共用（它在三个臂里是同一个业务字段，不是装置字段）。 */
    private static final String USER_ID = "cost-user";

    /**
     * 点查目标固定在<b>第 2 号基因</b>上，于是它落在 {@code trade_order_1_0} ——
     * 真分库形态下这张表在<b>第二个实例</b>上（这正是"跨实例"那一层要被走到的原因）。
     */
    private static final int POINT_QUERY_GENE = 2;

    /**
     * 三个臂的池大小<b>必须相同</b>：否则"L2 更慢"可能只是因为它少了一个连接。
     * 4 与生产默认（{@code tradehub.storage.pool-size}）一致。
     */
    private static final int POOL_SIZE = 4;

    /** 点查采样：预热 300 次 / 记 1000 次。 */
    private static final int FIND_WARMUP = 300;
    private static final int FIND_ITERATIONS = 1000;

    /** 广播 {@code count(*)} 采样：预热 50 次 / 记 300 次（每次要扫 4 张表，单次更贵）。 */
    private static final int COUNT_WARMUP = 50;
    private static final int COUNT_ITERATIONS = 300;

    /** 装置地板（裸 {@code SELECT 1}）采样：与点查同规格，便于逐项相减。 */
    private static final int FLOOR_WARMUP = 300;
    private static final int FLOOR_ITERATIONS = 1000;

    /** 下单（本地事务）采样：预热 20 次 / 记 120 次（每次是真的落库，本类最贵的一项）。 */
    private static final int ORDER_WARMUP = 20;
    private static final int ORDER_ITERATIONS = 120;

    /** 广播读那一条之前铺多少行（4 个基因各占 1/4，于是"行数"在三个臂里相等）。 */
    private static final int BROADCAST_ROWS = 40;

    private static HikariDataSource poolPlain;
    private static HikariDataSource poolSingle;
    private static HikariDataSource poolPrimary;
    private static HikariDataSource poolSecond;

    private static Layout plain;
    private static Layout single;
    private static Layout cross;

    private static String unavailableReason;

    // ------------------------------------------------------------------
    // 装配
    // ------------------------------------------------------------------

    @BeforeAll
    static void probeAndPrepare() throws SQLException {
        DriverManager.setLoginTimeout(3);
        try {
            ensureDatabaseExists(PORT_PRIMARY, SCHEMA_PLAIN);
            ensureDatabaseExists(PORT_PRIMARY, SCHEMA_SINGLE);
            ensureDatabaseExists(PORT_PRIMARY, SCHEMA_CROSS);
            ensureDatabaseExists(PORT_SECOND, SCHEMA_CROSS);
        } catch (SQLException e) {
            unavailableReason = "MySQL 不可达（" + HOST + ":" + PORT_PRIMARY + " 或 :" + PORT_SECOND
                    + "），跳过分片代价集成测试。本机起库方式见 E:\\Projects\\infra\\README.md（第十一节）。"
                    + "原因：" + e.getMessage();
            return;
        }

        poolPlain = pool(PORT_PRIMARY, SCHEMA_PLAIN, "cost-plain");
        poolSingle = pool(PORT_PRIMARY, SCHEMA_SINGLE, "cost-single");
        poolPrimary = pool(PORT_PRIMARY, SCHEMA_CROSS, "cost-primary");
        poolSecond = pool(PORT_SECOND, SCHEMA_CROSS, "cost-second");

        // L0：不分片。三参构造 = 订单表就是一张 trade_order，与引入分片之前同形。
        new TradeSchemaInitializer(poolPlain, SCHEMA_PLAIN, SqlDialect.MYSQL).initialize();
        plain = layout("L0 不分片（单表）", SCHEMA_PLAIN, false, poolPlain, poolPlain, poolPlain);

        // L1：4 张分表都装在同一个实例上（unbounded 形态 = 这个数据源要装下全部分片）。
        new TradeSchemaInitializer(poolSingle, SCHEMA_SINGLE, SPEC, SqlDialect.MYSQL).initialize();
        single = layout("L1 分表单库", SCHEMA_SINGLE, true, poolSingle, poolSingle,
                new ShardingDataSourceConfiguration().buildShardedDataSource(
                        poolSingle, null, SPEC, storageProperties(SCHEMA_SINGLE), SqlDialect.MYSQL,
                        new TradeSchemaInitializer(poolSingle, SCHEMA_SINGLE, SPEC, SqlDialect.MYSQL)));

        // L2：两个实例各自只建属于自己库下标的那几张分表。
        new TradeSchemaInitializer(poolPrimary, SCHEMA_CROSS, SPEC, SqlDialect.MYSQL, 0).initialize();
        new TradeSchemaInitializer(poolSecond, SCHEMA_CROSS, SPEC, SqlDialect.MYSQL, 1).initialize();
        cross = layout("L2 真分库", SCHEMA_CROSS, true, poolPrimary, poolSecond,
                new ShardingDataSourceConfiguration().buildShardedDataSource(
                        poolPrimary, poolSecond, SPEC, storageProperties(SCHEMA_CROSS), SqlDialect.MYSQL,
                        new TradeSchemaInitializer(poolPrimary, SCHEMA_CROSS, SPEC, SqlDialect.MYSQL, 0)));

        printDeviceNotes();
    }

    /**
     * 把装置本身的形状先打出来。
     *
     * <p>理由与 §4.2 那条装配日志同源：一张延迟表若没记下"它在什么装置上跑出来的"，
     * 下一个人只能选择相信或不信。这里把<b>可变的量</b>（预热/采样次数/交错规则/池大小）
     * 与<b>不可变的量</b>（端口、库名）一起打出来，让这批数可被复现、也可被证伪。
     */
    private static void printDeviceNotes() {
        System.out.println("[分片代价实测-装置] 宿主=" + HOST + "；L0/L1 在 :" + PORT_PRIMARY
                + "（不同库），L2 跨 :" + PORT_PRIMARY + " 与 :" + PORT_SECOND
                + "；池大小=" + POOL_SIZE + "（三个臂相同）");
        System.out.println("[分片代价实测-装置] 采样=轮转交错（第 r 轮起始臂轮换 (r+k)%3）；"
                + "预热/采样：点查 " + FIND_WARMUP + "/" + FIND_ITERATIONS
                + "、广播 count " + COUNT_WARMUP + "/" + COUNT_ITERATIONS
                + "、下单 " + ORDER_WARMUP + "/" + ORDER_ITERATIONS
                + "、地板 SELECT 1 " + FLOOR_WARMUP + "/" + FLOOR_ITERATIONS);
        System.out.println("[分片代价实测-装置] ⚠️ 单机同宿主 + 单线程串行：可复现的是**同一批采样内的"
                + "相对关系**，不是容量/吞吐数字，也不含跨机网络延迟");
        System.out.println("[分片代价实测-装置] ⚠️ 每次调用含一个与 SQL 无关的固定开销"
                + "（取连接 + 一次往返，来自 Docker Desktop 的端口转发）："
                + "判断路由/跨库的净代价要用**相减**，不要用两个含同一常数的数相除 ——"
                + "具体数值见下面那条「装置地板（裸 SELECT 1）」");
    }

    /**
     * 一个布局：一个数据源 + 一套真仓储 + 一个真执行器。
     *
     * <p>{@code sharded} 与 {@code primary}/{@code second} 是两件事：前者是"业务从这里拿连接"，
     * 后者是"这一臂的物理表到底在哪几台库上"。L0/L1 上两者是同一个池 —— 那是刻意的，
     * 不是笔误：这两个形态里库下标 0/1 确实指向同一台机器。
     *
     * <p>{@code sharded} 单独留一个字段，是因为<b>"订单表叫什么"这件事随形态而变</b>：
     * L0 上它是一张 {@code trade_order}，L1/L2 上是四张 {@code trade_order_<库>_<表>}。
     * 清理与取证都必须按这个字段分派 —— 第一版忘了分派，四个用例全在 {@code @BeforeEach}
     * 里报 {@code Table 'tradehub_shard_it3p.trade_order_0_0' doesn't exist}，
     * <b>栈里一行被测代码都没有</b>（与缺陷 105 那次同一种形状）。
     */
    private record Layout(String label,
                          String schema,
                          boolean sharded,
                          HikariDataSource primary,
                          HikariDataSource second,
                          DataSource source,
                          JdbcStockRepository stock,
                          JdbcOrderRepository orders,
                          OrderTransactionExecutor executor) {

        /** 该库下标对应的物理池（L0/L1 上两个下标指同一个池）。 */
        HikariDataSource poolFor(int dataSourceIndex) {
            return dataSourceIndex == 0 ? primary : second;
        }
    }

    /**
     * 按<b>生产代码</b>装配一个布局。
     *
     * <p>{@code sharded} 是唯一随臂变化的东西：L0 直接给真实池，L1/L2 给分片数据源。
     * 六个仓储与执行器<b>一个参数都不换</b> —— 于是三个臂之间的差不可能来自"业务代码不一样"。
     */
    private static Layout layout(String label, String schema, boolean sharded, HikariDataSource primary,
                                 HikariDataSource second, DataSource shardedOrPlain) {
        JdbcUnitOfWork unitOfWork = new JdbcUnitOfWork(shardedOrPlain, SqlDialect.MYSQL);
        JdbcStockRepository stock = new JdbcStockRepository(unitOfWork, schema);
        JdbcOrderRepository orders = new JdbcOrderRepository(unitOfWork, schema);
        JdbcLocalTransactionLog txLog = new JdbcLocalTransactionLog(unitOfWork, schema, CLOCK);
        JdbcStockJournal journal = new JdbcStockJournal(unitOfWork, schema);
        JdbcLocalMessageStore messages = new JdbcLocalMessageStore(unitOfWork, schema, CLOCK);
        OrderTimeoutSchedule schedule =
                new OrderTimeoutSchedule(new ObjectMapper(), DelayLevel.MINUTES_30, 5, messages);
        OrderTransactionExecutor executor = new OrderTransactionExecutor(orders, stock, txLog, journal,
                unitOfWork, CLOCK, schedule);
        return new Layout(label, schema, sharded, primary, second, shardedOrPlain, stock, orders, executor);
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
        config.setMaximumPoolSize(POOL_SIZE);
        config.setPoolName(name);
        config.setTransactionIsolation(SqlDialect.MYSQL.transactionIsolation());
        return new HikariDataSource(config);
    }

    private static TradeStorageProperties storageProperties(String schema) {
        return new TradeStorageProperties(true, url(PORT_PRIMARY, schema), USER, PASSWORD, schema,
                POOL_SIZE, true);
    }

    @AfterAll
    static void closePools() {
        // Arrays.asList 而不是 List.of —— 见 §3.36 缺陷 127（List.of 不收 null）。
        for (HikariDataSource p : java.util.Arrays.asList(poolPlain, poolSingle, poolPrimary, poolSecond)) {
            if (p != null) {
                p.close();
            }
        }
    }

    /** 每个用例之前把三个库清空。三个库都由本类独占（库名带 {@code _it3}），整表清是安全的。 */
    @BeforeEach
    void cleanUp() throws SQLException {
        Assumptions.assumeTrue(unavailableReason == null, unavailableReason);
        for (Layout layout : layouts()) {
            clear(layout);
        }
    }

    private static List<Layout> layouts() {
        return List.of(plain, single, cross);
    }

    private static void clear(Layout layout) throws SQLException {
        // 规则之外的表只在库下标 0 上（与 TradeSchemaInitializer#ddlForShard 同一条约定）。
        for (String table : TradeSchemaInitializer.NON_SHARDED_TABLES) {
            execute(layout.primary(), "DELETE FROM " + layout.schema() + "." + table);
        }
        // 订单表的物理名**随形态而变**：不分片时就是 trade_order 一张，分片时是 4 张
        // trade_order_<库>_<表>。这里按形态分派，而不是"两种都试着删、删不到就跳过"——
        // 后者会把"装配/建表出错了"一起吞掉（缺陷 105 那一类，症状是全部用例在 @BeforeEach
        // 里报错、栈里一行被测代码都没有）。
        if (!layout.sharded()) {
            execute(layout.primary(), "DELETE FROM " + layout.schema() + "."
                    + TradeSchemaInitializer.TABLE_ORDER);
            return;
        }
        for (int gene = 0; gene < SPEC.shardCount(); gene++) {
            OrderNoGenerator.ShardLocation location = SPEC.locate(gene);
            execute(layout.poolFor(location.dataSourceIndex()), "DELETE FROM " + layout.schema() + "."
                    + location.tableName(TradeSchemaInitializer.TABLE_ORDER));
        }
    }

    private static void execute(HikariDataSource pool, String sql) throws SQLException {
        try (Connection connection = pool.getConnection();
             Statement statement = connection.createStatement()) {
            statement.executeUpdate(sql);
        }
    }

    // ------------------------------------------------------------------
    // 0. 先证明三个臂做的是同一件事（这是后面任何时间对比的前提）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("★ 前提：三个臂铺出同一串订单号、读回同一行、count 相同 —— 差异只可能来自布局")
    void allThreeLayoutsDoTheSameWork() throws SQLException {
        List<List<String>> placed = new ArrayList<>();
        for (Layout layout : layouts()) {
            placed.add(seedOrders(layout, BROADCAST_ROWS));
        }

        // 三个臂铺出来的订单号必须逐字相同 —— 否则后面的时间对比可能在比两个不同的世界。
        // （订单号由本类按 gene/seq 确定性拼出，所以这条断言本身是可成立的，
        //   而不是"希望它成立"。）
        assertThat(placed.get(0))
                .as("L0 与 L1 铺出的订单号序列必须逐字相同（实际 L0=%s ... L1=%s ...）",
                        head(placed.get(0)), head(placed.get(1)))
                .isEqualTo(placed.get(1));
        assertThat(placed.get(2))
                .as("L0 与 L2 铺出的订单号序列也必须逐字相同")
                .isEqualTo(placed.get(0));

        // (1) 同一条逻辑操作：按订单号点查。三个臂必须读到**逐字段相同**的一行。
        String probeId = placed.get(0).get(POINT_QUERY_GENE);
        Map<String, String> tuples = new LinkedHashMap<>();
        for (Layout layout : layouts()) {
            Optional<OrderRecord> found = layout.orders().find(probeId);
            assertThat(found)
                    .as("%s：按订单号点查必须命中（查了个空的话，后面量到的就不是点查的代价）",
                            layout.label())
                    .isPresent();
            tuples.put(layout.label(), tuple(found.get()));
        }
        // ⚠️ 用 LinkedHashSet 而不是 tuples.values() —— values() 不去重，
        //    三个"相同的值"在它看来仍是三个元素，hasSize(1) 会当场失败（写错过一次）。
        assertThat(new LinkedHashSet<>(tuples.values()))
                .as("三个臂必须读回逐字段相同的一行 —— 否则后面的时间差可能来自"
                        + "「它们做的是不同的事」，而不是来自布局：%s", tuples)
                .hasSize(1);

        // (2) 不带分片键的广播读：三个臂的行数必须相等（行数相等，扫描的对象数不等）。
        for (Layout layout : layouts()) {
            assertThat(layout.orders().count())
                    .as("%s：count(*) 必须等于铺进去的行数", layout.label())
                    .isEqualTo(BROADCAST_ROWS);
        }

        // (3) 一次下单：三个臂都必须裁决为 COMMIT（不只是"没抛异常"）。
        for (Layout layout : layouts()) {
            layout.stock().save(new SkuStock(SKU_PREFIX, 1000, 0));
            LocalTransactionState state = layout.executor().execute(
                    new PlaceOrderCommand(orderNo(POINT_QUERY_GENE, 900), USER_ID,
                            SKU_PREFIX, 1, 100L));
            assertThat(state)
                    .as("%s：下单必须被裁决为 COMMIT —— 被业务拒绝时说明前置数据（SKU/库存）没铺好",
                            layout.label())
                    .isEqualTo(LocalTransactionState.COMMIT);
        }

        System.out.println("[分片代价实测-前提] 三臂铺出同一串订单号（" + BROADCAST_ROWS
                + " 条）；读回同一行=" + tuples.values().iterator().next()
                + "；count(" + BROADCAST_ROWS + " 行) 三臂一致；下单三臂均 COMMIT");
    }

    // ------------------------------------------------------------------
    // 0.5 ★ 装置地板：没有这个数，上面的比值会被读成「分片慢了几倍」
    // ------------------------------------------------------------------

    /**
     * 裸 {@code SELECT 1} 的延迟 —— <b>本批数字的读法，全靠这一条</b>。
     *
     * <h2>为什么必须量它</h2>
     * 第一次跑出来是这样的（p50）：点查 L0 <b>1338 us</b>、广播 count L0 <b>1288 us</b> ——
     * 一个是主键点查、一个是扫 40 行的全表 count，两者<b>几乎一样贵</b>。
     * 这本身就说明：在这个装置上，一次调用的成本<b>主要不是那条 SQL</b>，
     * 而是"取一条连接 + 一次往返"这件固定的事
     * （本机 MySQL 与宿主机之间隔着 Docker Desktop 的端口转发 → WSL2 → 容器）。
     *
     * <p>若不把这个地板量出来，读者看到 {@code L1/L0 = 2.4x} 会直接读成
     * "分表让点查慢了 2.4 倍" —— 而其中的大头是这台机器共有的固定开销，
     * <b>与分片无关</b>。有了地板之后，"路由到底加了多少钱"才能被算成
     * {@code (L1 点查 − L1 地板)}，而不是"两个含同一常数的数相除"。
     *
     * <h2>它走的是各臂<b>自己的</b>数据源</h2>
     * L0 走真实池，L1/L2 走分片数据源 —— 于是这一条同时回答了一个附带的问题：
     * <b>分片数据源在"取连接 + 一次不碰表的往返"上，比裸连接贵多少</b>。
     */
    @Test
    @DisplayName("★ 装置地板：裸 SELECT 1（不碰任何表）—— 它是本批比值的地基")
    void deviceFloorCost() {
        AtomicLong checksum = new AtomicLong();
        List<Supplier<Long>> arms = new ArrayList<>();
        for (Layout layout : layouts()) {
            arms.add(() -> selectOne(layout.source()));
        }

        long[][] samples = interleaved(FLOOR_WARMUP, FLOOR_ITERATIONS, arms, checksum);

        assertThat(checksum.get())
                .as("每次 SELECT 1 都必须返回 1（总调用次数 = 预热 %d + 采样 %d）",
                        FLOOR_WARMUP, FLOOR_ITERATIONS)
                .isEqualTo((long) (FLOOR_WARMUP + FLOOR_ITERATIONS) * layouts().size());

        report("装置地板（裸 SELECT 1）", samples, FLOOR_ITERATIONS);
    }

    /** 裸探针：直接向某个数据源要一条连接、发一句不碰表的 SQL。 */
    private static long selectOne(DataSource source) {
        try (Connection connection = source.getConnection();
             PreparedStatement ps = connection.prepareStatement("SELECT 1");
             ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getLong(1);
        } catch (SQLException e) {
            // 探针失败必须当场抛：一个"安静地失败"的地板会让上面所有净成本全算错。
            throw new IllegalStateException("SELECT 1 探针失败：" + e.getMessage(), e);
        }
    }

    // ------------------------------------------------------------------
    // 1. 路由开销：按订单号点查（单表 vs 分表）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("★ 路由开销：按订单号点查 在 不分片 / 分表单库 / 真分库 三臂上的延迟（单表 vs 分表）")
    void pointQueryCost() throws SQLException {
        List<String> ids = seedOrders(plain, SPEC.shardCount());
        for (Layout layout : List.of(single, cross)) {
            seedOrders(layout, SPEC.shardCount());
        }
        String probeId = ids.get(POINT_QUERY_GENE);

        // 采样的同时累加一个校验和：既防止"结果被优化掉"，又顺手证明每次调用都真的取到了行
        // （校验和若与预期不符，说明这批样本里混了空结果，时间也就没有意义了）。
        AtomicLong checksum = new AtomicLong();
        AtomicLong misses = new AtomicLong();
        List<Supplier<Long>> arms = new ArrayList<>();
        for (Layout layout : layouts()) {
            arms.add(() -> {
                Optional<OrderRecord> found = layout.orders().find(probeId);
                if (found.isEmpty()) {
                    misses.incrementAndGet();
                    return 0L;
                }
                return found.get().amountCents();
            });
        }

        long[][] samples = interleaved(FIND_WARMUP, FIND_ITERATIONS, arms, checksum);

        assertThat(misses.get())
                .as("点查不允许出现空结果（空结果的时间是连接开销，不是点查代价）")
                .isZero();
        // ⚠️ 校验和的分母同样是「预热 + 采样」× 臂数：预热那 300 次也在累加校验和。
        //    第一版只按采样次数算，于是 390000 被断言成"必须等于 300000"而红。
        assertThat(checksum.get())
                .as("校验和 = 总调用次数（预热 %d + 采样 %d）× 单行 amount_cents × 臂数，"
                        + "用它可以证明每一次调用都真的返回了这一行",
                        FIND_WARMUP, FIND_ITERATIONS)
                .isEqualTo((long) (FIND_WARMUP + FIND_ITERATIONS) * 100L * layouts().size());

        report("点查（按订单号）", samples, FIND_ITERATIONS);
    }

    // ------------------------------------------------------------------
    // 2. 广播读：不带分片键的 count(*) —— 行数相同，被扫的表数不同
    // ------------------------------------------------------------------

    @Test
    @DisplayName("★ 广播读代价：count(*) 把 1 次表扫描变成 4 次（行数三臂相同，扫的对象不同）")
    void broadcastCountCost() throws SQLException {
        for (Layout layout : layouts()) {
            seedOrders(layout, BROADCAST_ROWS);
        }

        AtomicLong checksum = new AtomicLong();
        List<Supplier<Long>> arms = new ArrayList<>();
        for (Layout layout : layouts()) {
            arms.add(layout.orders()::count);
        }

        long[][] samples = interleaved(COUNT_WARMUP, COUNT_ITERATIONS, arms, checksum);

        // ⚠️ 分母同样是「预热 + 采样」× 臂数（预热那 50 次也在累加）。第一版按采样次数算而红。
        assertThat(checksum.get())
                .as("每一次 count 都必须等于 %d —— 分片把一次扫描拆成 4 次，但结果不许变"
                        + "（总调用次数 = 预热 %d + 采样 %d）",
                        BROADCAST_ROWS, COUNT_WARMUP, COUNT_ITERATIONS)
                .isEqualTo((long) (COUNT_WARMUP + COUNT_ITERATIONS) * BROADCAST_ROWS
                        * layouts().size());

        report("广播 count(*)", samples, COUNT_ITERATIONS);
    }

    // ------------------------------------------------------------------
    // 3. 跨库写的代价：一次下单（库存 + 流水 + 关单消息 + 订单 + 裁决）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("★ 跨库写的代价：一次下单的本地事务 在三个臂上的延迟（真分库要多一次物理提交）")
    void singleOrderTransactionCost() throws SQLException {
        // SKU 在测量区间**之外**铺好：它是前置数据，不是"一次下单"的一部分。
        // 容量给足（预热 + 采样 + 余量）。
        for (Layout layout : layouts()) {
            layout.stock().save(new SkuStock(SKU_PREFIX, ORDER_WARMUP + ORDER_ITERATIONS + 50, 0));
        }

        AtomicLong commits = new AtomicLong();
        AtomicLong skuShortage = new AtomicLong();
        List<Supplier<Long>> arms = new ArrayList<>();
        for (Layout layout : layouts()) {
            AtomicInteger seq = new AtomicInteger();
            arms.add(() -> {
                String orderId = orderNo(POINT_QUERY_GENE, seq.getAndIncrement());
                LocalTransactionState state = layout.executor().execute(
                        new PlaceOrderCommand(orderId, USER_ID, SKU_PREFIX, 1, 100L));
                if (state == LocalTransactionState.COMMIT) {
                    commits.incrementAndGet();
                    return 1L;
                }
                skuShortage.incrementAndGet();
                return 0L;
            });
        }

        long[][] samples = interleaved(ORDER_WARMUP, ORDER_ITERATIONS, arms, null);

        assertThat(skuShortage.get())
                .as("不允许出现被业务拒绝的下单：被拒绝时它压根没写库，时间没有意义")
                .isZero();
        // ⚠️ 分母是「预热 + 采样」× 臂数 —— **预热那几十次也是真的下单、也返回 COMMIT**。
        //    第一版只按采样次数算，于是 420 被断言成"必须等于 360"而红；
        //    红灯指向的是我的期望，不是产品（与本工程记过的"装置会说谎"同一类）。
        assertThat(commits.get())
                .as("预热 %d + 采样 %d = %d 次调用，每一次下单都必须成功",
                        ORDER_WARMUP, ORDER_ITERATIONS, ORDER_WARMUP + ORDER_ITERATIONS)
                .isEqualTo((long) (ORDER_WARMUP + ORDER_ITERATIONS) * layouts().size());

        // 落库行数也要对上：时间是"同一件工作"的时间。
        for (Layout layout : layouts()) {
            assertThat(layout.orders().count())
                    .as("%s：预热 %d + 采样 %d = %d 单，必须全部真的落库",
                            layout.label(), ORDER_WARMUP, ORDER_ITERATIONS,
                            ORDER_WARMUP + ORDER_ITERATIONS)
                    .isEqualTo(ORDER_WARMUP + ORDER_ITERATIONS);
        }

        report("一次下单（本地事务）", samples, ORDER_ITERATIONS);
    }

    // ------------------------------------------------------------------
    // 采样装置
    // ------------------------------------------------------------------

    /**
     * <b>轮转交错</b>采样：第 r 轮依次访问全部臂，且起始臂轮换一位。
     *
     * @param accumulator 非 null 时把每次调用的返回值累加进去（用作校验和）；
     *                    为 null 表示这条测量的返回值由调用方自己统计
     * @return {@code samples[臂下标][第几次]}（纳秒）
     */
    private static long[][] interleaved(int warmup, int iterations,
                                        List<Supplier<Long>> arms, AtomicLong accumulator) {
        int n = arms.size();
        long[][] samples = new long[n][iterations];

        for (int round = 0; round < warmup; round++) {
            for (int k = 0; k < n; k++) {
                Long value = arms.get((round + k) % n).get();
                if (accumulator != null) {
                    accumulator.addAndGet(value);
                }
            }
        }
        for (int round = 0; round < iterations; round++) {
            for (int k = 0; k < n; k++) {
                int arm = (round + k) % n;
                long started = System.nanoTime();
                Long value = arms.get(arm).get();
                samples[arm][round] = System.nanoTime() - started;
                if (accumulator != null) {
                    accumulator.addAndGet(value);
                }
            }
        }
        return samples;
    }

    /**
     * 报一个测量项：每个臂一行 p50 / p90 / max，再一行相对关系。
     *
     * <p>报 <b>p50 而不是均值</b>：这一批样本里必然夹着少数被 GC 或宿主机调度打断的离群点，
     * 均值会被它们拽走，看不出"典型一次"到底多贵。p90 与 max 一并给出，
     * 是为了让"拖尾有多长"这件事也在场 —— 只报一个数会让人以为分布是平的。
     */
    private static void report(String what, long[][] samples, int iterations) {
        List<String> labels = new ArrayList<>();
        for (Layout layout : layouts()) {
            labels.add(layout.label());
        }
        double[] p50 = new double[labels.size()];
        for (int i = 0; i < labels.size(); i++) {
            long[] arm = samples[i];
            p50[i] = percentile(arm, 0.50);
            // 唯一一条与时间量级有关的守卫：它只要求"确实量到了东西"，
            // 不要求谁比谁快 —— 后者是测量结果，不是不变量（见类注释）。
            assertThat(p50[i]).as("%s：%s 的 p50 必须为正 —— 为 0 说明这一档根本没被访问到",
                    labels.get(i), what).isGreaterThan(0.0);
            System.out.println("[分片代价实测-" + what + "] " + labels.get(i)
                    + " n=" + iterations
                    + " p50=" + fmt(p50[i]) + "us"
                    + " p90=" + fmt(percentile(arm, 0.90)) + "us"
                    + " max=" + fmt(percentile(arm, 1.00)) + "us");
        }
        System.out.println("[分片代价实测-" + what + "-相对关系] "
                + "L1/L0(p50)=" + fmt(p50[1] / p50[0]) + "x"
                + "；L2/L1(p50)=" + fmt(p50[2] / p50[1]) + "x"
                + "；L2/L0(p50)=" + fmt(p50[2] / p50[0]) + "x"
                + "（同一批采样、同一宿主、单线程串行）");
    }

    private static double percentile(long[] nanos, double q) {
        long[] copy = nanos.clone();
        Arrays.sort(copy);
        int index = (int) Math.round(q * (copy.length - 1));
        return copy[Math.min(copy.length - 1, Math.max(0, index))] / 1000.0;
    }

    private static String fmt(double micros) {
        return String.format("%.1f", micros);
    }

    // ------------------------------------------------------------------
    // 铺数据
    // ------------------------------------------------------------------

    /**
     * 铺 {@code total} 行订单，<b>按基因轮流分配</b>，并返回按顺序落下的订单号。
     *
     * <p>刻意让 4 个基因各分到 1/4：这样 L0 的"1 张表 40 行"与 L1/L2 的
     * "4 张表各 10 行"在<b>行数上相等</b>，于是广播读的对比里唯一变化的是
     * "要发几条语句、要归并几个结果集"，而不是"要读几行"。
     *
     * <p>返回订单号而不是 void，是为了让调用方<b>不必再猜</b>某个基因的订单号长什么样 ——
     * 探针订单号写错一位的症状是"点查返回空"，而空结果的时间里没有路由开销
     * （它只是一次连接 + 一次空扫描），量出来的会是一个安静错掉的数。
     *
     * @return 第 i 个元素是第 i 行的订单号（{@code orderNo(i % 4, i)}）
     */
    private static List<String> seedOrders(Layout layout, int total) throws SQLException {
        List<String> placed = new ArrayList<>(total);
        for (int i = 0; i < total; i++) {
            int gene = i % SPEC.shardCount();
            String skuId = SKU_PREFIX + "-" + gene;
            String orderId = orderNo(gene, i);
            layout.stock().save(new SkuStock(skuId, 1_000_000, 0));
            LocalTransactionState state = layout.executor().execute(
                    new PlaceOrderCommand(orderId, USER_ID, skuId, 1, 100L));
            assertThat(state)
                    .as("%s：铺数据时下单必须 COMMIT（否则后面比的是两个不同的世界）", layout.label())
                    .isEqualTo(LocalTransactionState.COMMIT);
            placed.add(orderId);
        }
        return placed;
    }

    private static String head(List<String> ids) {
        return String.join(",", ids.subList(0, Math.min(2, ids.size())));
    }

    /** 与直连侧共用的元组（字段顺序刻意与 {@code JdbcOrderRepository} 的 SELECT 一致）。 */
    private static String tuple(OrderRecord order) {
        return String.join("|", order.orderId(), order.userId(), order.skuId(),
                String.valueOf(order.quantity()), String.valueOf(order.amountCents()),
                order.status().name());
    }

    /**
     * 22 位订单号，基因位精确可控（与之前几轮同一手法）。
     *
     * <p>刻意不用 {@code OrderNoGenerator} 生成：这里要控制的是"这一单落在哪张分表上"，
     * 而不是"发号器怎么发号"。基因直接写进位里，才是在量路由，而不是在量发号。
     */
    private static String orderNo(int gene, int seq) {
        return ORDER_ID_RUN_STAMP + String.format("%02d", gene) + String.format("%03d", seq % 1000);
    }
}
