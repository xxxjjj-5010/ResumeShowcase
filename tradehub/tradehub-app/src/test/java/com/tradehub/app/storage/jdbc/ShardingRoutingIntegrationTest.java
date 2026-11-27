package com.tradehub.app.storage.jdbc;

import com.tradehub.app.config.TradeStorageProperties;
import com.tradehub.domain.order.OrderNoGenerator;
import com.tradehub.domain.order.OrderStatus;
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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 订单表分片路由的集成测试（#25-7）—— 需要一台真的 PostgreSQL。
 *
 * <h2>它验的是什么（以及为什么单测替不了它）</h2>
 * 离线单测（{@code TradeSchemaInitializerShardTest}）能证明<b>表名算得对</b>，
 * 但证明不了<b>ShardingSphere 真的按那个名字路由</b> —— 中间还隔着 SQL 解析、
 * 分片值提取、表达式求值、SQL 重写四步，每一步都可能与预期不同
 * （比如 schema 限定的逻辑表名 {@code tradehub.trade_order} 能不能被识别成逻辑表
 * {@code trade_order}，这是本文档第 1 条用例真正在问的问题）。
 *
 * <h2>取证用数据库自己的计数器，不用应用侧的"我以为"</h2>
 * "只有目标分表被扫描了"这句话必须由 PostgreSQL 说。本类读
 * {@code pg_stat_user_tables} 的 {@code seq_scan + idx_scan}，并按第十五轮的纪律
 * <b>等到闭环再断言</b>：PG 的统计是异步落共享内存的，固定 sleep 会在数据还没到齐时
 * 就下结论（那次事故里基线被少算了 0.81%，方向恰好会把结论撑大）。
 * 这里等的是"全部计数器的增量之和达到预期"这个闭环目标，而不是"睡够了"。
 *
 * <h2>装配调用的是生产代码，不是测试里另抄的规则</h2>
 * {@code sharded} 由 {@code ShardingDataSourceConfiguration#buildShardedDataSource(...)} 建成 ——
 * 测试里<b>不</b>重新拼一份 {@code ShardingRuleConfiguration}。抄一份的后果是
 * 规则在两边漂移，然后测试全绿而线上路由到不存在的表。
 *
 * <h2>跳过机制与 PgStorageIntegrationTest 一致</h2>
 * {@code @BeforeAll} 只探测、不中止；每个用例在 {@code @BeforeEach} 里 assume 一次，
 * 让"没条件验"在 surefire 报告里如实计成 Skipped 而不是 Tests run: 0。
 */
@DisplayName("订单表分片路由（#25-7）")
class ShardingRoutingIntegrationTest {

    /**
     * 表所在的 schema。
     *
     * <p>⚠️ 这里曾经写着一个<b>后来被证伪</b>的结论："ShardingSphere 装载元数据的 schema
     * 恒为 {@code public}、不可配置，所以本测试必须落在 public 上"。
     * 它是 2026-09-29 真起进程失败时的第一轮推断，错在把"规则之外的表不可见"
     * 归因到了 schema 上；同日用探针（专用 schema + 连接池不设 search_path）证伪：
     * 分片路由与规则外表查询在 {@code probe_schema} 下都正常。
     *
     * <p>真实原因是<b>规则之外的表必须显式声明为"单表"</b>（见
     * {@code ShardingDataSourceConfiguration} 的类注释）。所以本类可以像普通集成测试一样
     * 用一个自己的 schema，不必去占某个库的 {@code public}。
     */
    private static final String SCHEMA = "tradehub_shard_it";

    /**
     * 本测试独占的库。
     *
     * <p>不是为了绕开 schema 限制（那是被证伪的说法），而是为了让"清零行数、清零扫描计数"
     * 这类取证动作只作用于本测试自己的数据 —— 否则它会与另一个工程（agenthub）的
     * 表共享 {@code public}，取证就被别人污染了。
     */
    private static final String DB_NAME = "tradehub_shard_it_db";

    private static final String URL = System.getProperty("tradehub.pg.url",
            "jdbc:postgresql://localhost:5432/" + DB_NAME);

    /** 维护库连接：只用来把 DB_NAME 建出来。 */
    private static final String ADMIN_URL = System.getProperty("tradehub.pg.adminUrl",
            "jdbc:postgresql://localhost:5432/postgres");

    private static final String USER = System.getProperty("tradehub.pg.user", "hub");
    private static final String PASSWORD = System.getProperty("tradehub.pg.password", "hub123456");

    /** 与生产装配同规格（见 TradeOrderConfiguration#SHARD_SPEC）。 */
    private static final OrderNoGenerator.ShardSpec SPEC = new OrderNoGenerator.ShardSpec(2, 2);

    /** 真实连接池：建表与取证走它（绕过分片层）。 */
    private static HikariDataSource raw;

    /** 被 ShardingSphere 包装后的数据源：插入与查询走它，用来验证路由。 */
    private static DataSource sharded;

    /** 建表器：分片数据源的装配要拿它建立"建表早于元数据加载"的顺序。 */
    private static TradeSchemaInitializer schemaInitializer;

    private static String unavailableReason;

    @BeforeAll
    static void probeAndPrepare() throws SQLException {
        // 3 秒上限：PG 没起时不要等操作系统的默认连接超时（一分多钟）。
        DriverManager.setLoginTimeout(3);
        try (Connection admin = DriverManager.getConnection(ADMIN_URL, USER, PASSWORD)) {
            ensureDatabaseExists(admin);
        } catch (SQLException e) {
            unavailableReason = "PostgreSQL 不可达（" + ADMIN_URL + "），跳过分片集成测试。"
                    + "本机起库的方式见 E:\\Projects\\infra\\README.md。原因：" + e.getMessage();
            return;
        }
        try (Connection probe = DriverManager.getConnection(URL, USER, PASSWORD)) {
            assertThat(probe.isValid(2)).isTrue();
        } catch (SQLException e) {
            unavailableReason = "测试库不可达（" + URL + "）：" + e.getMessage();
            return;
        }
        raw = pool();
        // 建表（分片形态）：4 张 trade_order_<库>_<表>。走真实数据源，见 TradeSchemaInitializer 类注释。
        // 方言显式给 POSTGRES：本类要读 pg_stat_user_tables、建库靠 42P04 判重，本来就是 PG 专用的取证装置。
        schemaInitializer = new TradeSchemaInitializer(raw, SCHEMA, SPEC, SqlDialect.POSTGRES);
        schemaInitializer.initialize();
        // 分片数据源：调用生产装配代码。最后那个 initializer 参数<b>不被使用</b>，
        // 它唯一的用途是复刻生产装配里的"建表早于元数据加载"顺序（见该方法的注释）。
        // 第二个参数传 null = "分表不分库"（#25-10 之前唯一的形态）：全部 4 张分表同库。
        // 真分库形态（两个物理数据源）由 ShardingTwoDataSourceIntegrationTest 单独覆盖 ——
        // 两者的差别不是"多测一点"，而是事务语义不同，不能混在同一个类里。
        sharded = new ShardingDataSourceConfiguration()
                .buildShardedDataSource(raw, null, SPEC, storageProperties(), SqlDialect.POSTGRES,
                        schemaInitializer);
    }

    /**
     * 把测试库建出来（已存在就什么都不做）。
     *
     * <p>测试自备一个库而不是借 {@code agenthub}，理由见 {@link #SCHEMA} 的注释。
     * 只吞 {@code 42P04 duplicate_database}：其它错误必须冒出来 —— 一个"建库失败但被吞掉"
     * 的测试，后续会以"表不存在"的面目失败，而那是另一个方向。
     */
    private static void ensureDatabaseExists(Connection admin) throws SQLException {
        try (Statement statement = admin.createStatement()) {
            statement.execute("CREATE DATABASE " + DB_NAME);
        } catch (SQLException e) {
            if (!"42P04".equals(e.getSQLState())) {
                throw e;
            }
        }
    }

    @AfterAll
    static void closePool() {
        if (raw != null) {
            raw.close();
        }
    }

    @BeforeEach
    void freshData() throws SQLException {
        // 必须在碰 sharded **之前**：探测失败时它是 null，先 assume 才能停在这里。
        Assumptions.assumeTrue(unavailableReason == null, unavailableReason);
        // TRUNCATE 而不是 DROP SCHEMA：分片数据源在装配期已经对着这个 schema 建好了，
        // 每次重建 schema 会让"每个用例都重新装配一次路由层"变成一个额外变量。
        try (Connection connection = raw.getConnection();
             Statement statement = connection.createStatement()) {
            for (String table : TradeSchemaInitializer.orderTableNames(SPEC)) {
                statement.execute("TRUNCATE TABLE " + SCHEMA + "." + table);
            }
        }
        // 清零扫描计数并等到读数为 0 —— 没有这一步，"增量"这个判据是假的（见方法注释）。
        resetScanCountersAndAwaitZero();
    }

    // ------------------------------------------------------------------
    // 路由正确性
    // ------------------------------------------------------------------

    @Test
    @DisplayName("基因决定分片：每个基因的订单只落在 ShardSpec#locate 指定的那张表里")
    void geneDecidesWhichShard() throws SQLException {
        int perGene = 3;
        for (int gene = 0; gene < SPEC.shardCount(); gene++) {
            for (int seq = 0; seq < perGene; seq++) {
                insert(orderNo(gene, seq), "user-of-gene-" + gene);
            }
        }

        Map<String, Long> rows = rowsPerShard();
        for (int gene = 0; gene < SPEC.shardCount(); gene++) {
            String expected = SPEC.locate(gene).tableName(TradeSchemaInitializer.TABLE_ORDER);
            assertThat(rows.get(expected))
                    .as("基因 %d 的 %d 单应当全在 %s（locate(%d) 的结论）；"
                            + "落错表的后果是数据写进坏分片，而应用侧看不出来",
                            gene, perGene, expected, gene)
                    .isEqualTo((long) perGene);
        }
        assertThat(rows.values()).as("四个基因应把 %d 单均摊到四张表", SPEC.shardCount() * perGene)
                .containsOnly((long) perGene);
    }

    @Test
    @DisplayName("按订单号点查只碰一张分表：PG 自身计数器证明路由没有退化成广播")
    void pointQueryTouchesExactlyOneShard() throws SQLException {
        for (int gene = 0; gene < SPEC.shardCount(); gene++) {
            insert(orderNo(gene, 0), "u" + gene);
        }
        Map<String, Long> before = scanCounts();

        // 查基因 2 的那一单（按 locate 应落在 trade_order_1_0）。
        String target = SPEC.locate(2).tableName(TradeSchemaInitializer.TABLE_ORDER);
        String status = findStatusViaSharded(orderNo(2, 0));
        assertThat(status).as("点查必须查得到（否则说明路由到了空表）")
                .isEqualTo(OrderStatus.CREATED.name());

        // 闭环等待：4 个计数器里"恰好一个 +1"。等的是增量总和，不是固定的 sleep。
        Map<String, Long> after = awaitTotalDelta(before, 1L);
        long expectedDelta = after.get(target) - before.get(target);
        assertThat(expectedDelta).as("%s 应被扫描一次", target).isEqualTo(1L);
        for (String table : TradeSchemaInitializer.orderTableNames(SPEC)) {
            if (!table.equals(target)) {
                assertThat(after.get(table) - before.get(table))
                        .as("%s 不该被这次点查碰到 —— 说明基因法让查询退化成了单分片点查", table)
                        .isZero();
            }
        }
    }

    @Test
    @DisplayName("不带分片键的查询广播到全部分表 —— 这是分片的代价，也把它量出来")
    void queryWithoutShardKeyBroadcastsToAllShards() throws SQLException {
        for (int gene = 0; gene < SPEC.shardCount(); gene++) {
            insert(orderNo(gene, 0), "u" + gene);
        }
        Map<String, Long> before = scanCounts();

        long total = countViaSharded();
        assertThat(total).as("count(*) 需要归并全部分片，结果应当是全部订单数")
                .isEqualTo(SPEC.shardCount());

        // 每张分表都得查一次 → 4 个计数器各 +1，合计 +4。
        Map<String, Long> after = awaitTotalDelta(before, SPEC.shardCount());
        for (String table : TradeSchemaInitializer.orderTableNames(SPEC)) {
            assertThat(after.get(table) - before.get(table))
                    .as("%s 应被广播查询扫到 —— 用 user_id 当分片键会把每条按订单号的查询都变成这样",
                            table)
                    .isEqualTo(1L);
        }
    }

    @Test
    @DisplayName("分表真的把数据摊开了：单表行数只有总量的 1/N")
    void dataIsSpreadAcrossShards() throws SQLException {
        int total = 40;
        int perShard = total / SPEC.shardCount();
        for (int i = 0; i < total; i++) {
            insert(orderNo(i % SPEC.shardCount(), i / SPEC.shardCount()), "u" + i);
        }
        assertThat(rowsPerShard().values())
                .as("%d 单均摊到 %d 张分表，每张 %d 行", total, SPEC.shardCount(), perShard)
                .containsOnly((long) perShard);
    }

    // ------------------------------------------------------------------
    // 规则之外的表（2026-09-29 补：这条曾经是漏的，而且真起进程时炸了）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("规则之外的表全都能从分片数据源走通 —— 一个都不能漏（这条曾经是漏的，真机就炸在它上面）")
    void nonRuleTableIsReachableThroughShardedDataSource() throws SQLException {
        // 这条用例存在的唯一理由是它曾经不存在：上面 4 条只碰逻辑表 trade_order，
        // 而逻辑表是由分片规则<b>直接注册进元数据</b>的 —— 所以就算元数据里一张物理表也没有，
        // 那 4 条也照样全绿。于是 sku_stock / local_message 这类"规则之外的表"
        // 从来没有从分片数据源上走过一次。
        //
        // 代价在 2026-09-29 真起进程时付了：应用以
        //   TableNotFoundException: Table or view 'sku_stock' does not exist
        // 启动失败（启动期播种库存的第一条 INSERT），而建表日志就在上面几行、
        // 19 条语句全部成功 —— 表确实都在，只是没被规则提到、因而没进 ShardingSphere 的元数据。
        //
        // 所以这条用例守的是"建表器建出来的每一张非订单表，都被声明成了单表"这件事。
        // 它<b>从真库里枚举实际的表</b>，而不是把清单在测试里再抄一遍 ——
        // 抄一遍的清单会跟着一起漂移，那就等于没测。
        List<String> expected = new ArrayList<>(TradeSchemaInitializer.orderTableNames(SPEC));
        expected.addAll(TradeSchemaInitializer.NON_SHARDED_TABLES);
        assertThat(tablesInSchema())
                .as("schema 里实际存在的表应当恰好是「订单分表 + 被声明为单表的那些」；"
                        + "多一张（加了表却忘了声明成单表）或少一张都会在这里变红，"
                        + "而不是等到生产上某条 DML 报「表不存在」")
                .containsExactlyInAnyOrderElementsOf(expected);

        for (String table : TradeSchemaInitializer.NON_SHARDED_TABLES) {
            assertThat(countThroughSharded(table))
                    .as("%s.%s 必须能通过分片数据源查询 —— 查得到就说明它在元数据里", SCHEMA, table)
                    .isNotNegative();
        }

        // 再验一次"真的写进去了，而不是写在了别处"：走分片数据源写、走真实数据源回读。
        insertStockThroughSharded("SKU-NONRULE", 7);
        assertThat(selectStockTotal("SKU-NONRULE"))
                .as("这条 INSERT 必须真的落在 %s.%s 里", SCHEMA, TradeSchemaInitializer.TABLE_STOCK)
                .isEqualTo(7);
    }

    /** schema 里实际存在的表名（从数据库枚举，而不是测试里手抄的清单）。 */
    private static List<String> tablesInSchema() throws SQLException {
        List<String> tables = new ArrayList<>();
        try (Connection connection = raw.getConnection();
             PreparedStatement ps = connection.prepareStatement(
                     "SELECT tablename FROM pg_tables WHERE schemaname = ? ORDER BY tablename")) {
            ps.setString(1, SCHEMA);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    tables.add(rs.getString(1));
                }
            }
        }
        return tables;
    }

    /** 通过分片数据源做一次 {@code count(*)}：能返回就说明这张表在 ShardingSphere 的元数据里。 */
    private static long countThroughSharded(String table) throws SQLException {
        try (Connection connection = sharded.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SELECT count(*) FROM " + SCHEMA + "." + table)) {
            return rs.next() ? rs.getLong(1) : -1L;
        }
    }

    private static void insertStockThroughSharded(String skuId, int total) throws SQLException {
        insertStockThrough(sharded, skuId, total);
    }

    private static void insertStockThrough(DataSource target, String skuId, int total)
            throws SQLException {
        String sql = "INSERT INTO " + SCHEMA + "." + TradeSchemaInitializer.TABLE_STOCK
                + " (sku_id, total, reserved) VALUES (?, ?, 0) ON CONFLICT (sku_id) DO NOTHING";
        try (Connection connection = target.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, skuId);
            ps.setInt(2, total);
            ps.executeUpdate();
        }
    }

    private static int selectStockTotal(String skuId) throws SQLException {
        try (Connection connection = raw.getConnection();
             PreparedStatement ps = connection.prepareStatement(
                     "SELECT total FROM " + SCHEMA + "." + TradeSchemaInitializer.TABLE_STOCK
                             + " WHERE sku_id = ?")) {
            ps.setString(1, skuId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : -1;
            }
        }
    }

    // ------------------------------------------------------------------
    // 装置
    // ------------------------------------------------------------------

    /**
     * 构造一个 22 位订单号，基因位<b>精确可控</b>。
     *
     * <p>刻意不用 {@code OrderNoGenerator} 生成：那样要反推 userId 才能得到指定的基因，
     * 而本文档要验的恰恰是"给定基因 g，路由到哪张表" —— 把 g 直接写进位里，
     * 才是在验路由而不是在验发号。
     */
    private static String orderNo(int gene, int seq) {
        return "20260929120000000"
                + String.format("%02d", gene)
                + String.format("%03d", seq);
    }

    private static void insert(String orderId, String userId) throws SQLException {
        String sql = "INSERT INTO " + SCHEMA + "." + TradeSchemaInitializer.TABLE_ORDER
                + " (" + TradeSchemaInitializer.COLUMN_ORDER_ID + ", user_id, sku_id, quantity,"
                + " amount_cents, status, created_at)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?)";
        try (Connection connection = sharded.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, orderId);
            ps.setString(2, userId);
            ps.setString(3, "SKU-IT");
            ps.setInt(4, 1);
            ps.setLong(5, 100L);
            ps.setString(6, OrderStatus.CREATED.name());
            // 时间列类型由建表时的方言决定（本类用 POSTGRES → timestamptz），
            // 所以这里也必须用同一方言转换成绑定对象。原先的静态 SqlTimes.toDb 已随
            // #25-9 改成"方言绑定在实例上"，这里没有工作单元可依赖，就直接问方言。
            ps.setObject(7, SqlDialect.POSTGRES.toDbInstant(Instant.now()));
            ps.executeUpdate();
        }
    }

    private static String findStatusViaSharded(String orderId) throws SQLException {
        String sql = "SELECT status FROM " + SCHEMA + "." + TradeSchemaInitializer.TABLE_ORDER
                + " WHERE " + TradeSchemaInitializer.COLUMN_ORDER_ID + " = ?";
        try (Connection connection = sharded.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, orderId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private static long countViaSharded() throws SQLException {
        try (Connection connection = sharded.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(
                     "SELECT count(*) FROM " + SCHEMA + "." + TradeSchemaInitializer.TABLE_ORDER)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    /** 每张分表的真实行数（走真实数据源，绕过分片层 —— 断言"数据到底在哪"）。 */
    private static Map<String, Long> rowsPerShard() throws SQLException {
        Map<String, Long> rows = new LinkedHashMap<>();
        try (Connection connection = raw.getConnection();
             Statement statement = connection.createStatement()) {
            for (String table : TradeSchemaInitializer.orderTableNames(SPEC)) {
                try (ResultSet rs = statement.executeQuery(
                        "SELECT count(*) FROM " + SCHEMA + "." + table)) {
                    rows.put(table, rs.next() ? rs.getLong(1) : 0L);
                }
            }
        }
        return rows;
    }

    /**
     * PG 的表级扫描计数（{@code seq_scan + idx_scan}）。
     *
     * <p>先 {@code pg_stat_clear_snapshot()} 再读：不刷新的话读到的是本事务快照里的旧值，
     * 而"旧值"与"这段时间真的没扫过"在数值上完全一样 —— 那正是最危险的一类读数。
     */
    private static Map<String, Long> scanCounts() throws SQLException {
        Map<String, Long> counts = new LinkedHashMap<>();
        try (Connection connection = raw.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("SELECT pg_stat_clear_snapshot()");
            for (String table : TradeSchemaInitializer.orderTableNames(SPEC)) {
                try (ResultSet rs = statement.executeQuery(
                        "SELECT coalesce(seq_scan, 0) + coalesce(idx_scan, 0)"
                                + " FROM pg_stat_user_tables"
                                + " WHERE schemaname = '" + SCHEMA + "' AND relname = '" + table + "'")) {
                    counts.put(table, rs.next() ? rs.getLong(1) : 0L);
                }
            }
        }
        return counts;
    }

    /**
     * 把四张分表的扫描计数清零，并等到<b>四个读数都变成 0</b>。
     *
     * <h2>没有这一步，"增量"这个判据是假的</h2>
     * 实测（2026-09-29）：广播查询只该给 {@code trade_order_0_0} 加 1 次扫描，
     * 断言却读到 <b>+6</b>。多出来的 5 次来自<b>前几个用例</b> ——
     * 它们调 {@code rowsPerShard()} 时对各分表做过 {@code count(*)}，
     * 而那些统计停在后端本地、直到本用例跑完才一起落进共享内存，
     * 于是"本用例的增量"里混进了"上一个用例的尾巴"。
     *
     * <p>这与第十五轮"PG 统计滞后让基线少算 0.81%"是同一根因
     * （基准不稳，差值就没有意义），只是位置从"脚本的前后读数"搬到了"用例之间"。
     *
     * <h2>为什么用"清零 + 等读到 0"，而不是"等两次读数相同"</h2>
     * "连续两次相同"本身就是第十五轮被证伪过的判据：PG 可能停滞十几秒不动，
     * 而那段时间里读数一直"相同"。清零之后目标变成一个<b>确定的闭环值（0）</b>：
     * 只要还有后端没把旧统计落盘，它落下来就会把读数推离 0，于是继续等 ——
     * 等到真的读回 0，才说明这块地面上是干净的。
     *
     * <p>{@code pg_stat_reset_single_table_counters} 需要表属主或超级用户权限，
     * 本机 docker 里的 {@code hub} 正是这些表的属主（建表用的就是它）。
     */
    private static void resetScanCountersAndAwaitZero() throws SQLException {
        try (Connection connection = raw.getConnection();
             Statement statement = connection.createStatement()) {
            for (String table : TradeSchemaInitializer.orderTableNames(SPEC)) {
                statement.execute("SELECT pg_stat_reset_single_table_counters('"
                        + SCHEMA + "." + table + "'::regclass)");
            }
        }
        for (int i = 0; i < 60; i++) {
            if (scanCounts().values().stream().allMatch(v -> v == 0L)) {
                return;
            }
            sleepQuietly(300L);
        }
    }

    /**
     * 等到"全部计数器增量之和 ≥ 预期"再返回 —— 而不是固定睡几秒就断言。
     *
     * <p>第十五轮踩过这个坑：PG 把统计异步落盘，固定 sleep 会在数据没到齐时收工，
     * 而那次的结果是<b>基线被少算</b>（看起来像缓存收益更大）。这里等的是闭环目标，
     * 所以"差值"本身是可信的。
     *
     * <p>超时也返回最后一次读数（不抛异常）：让断言自己如实失败，
     * 而不是把"统计没落盘"伪装成"装置坏了"。
     */
    private static Map<String, Long> awaitTotalDelta(Map<String, Long> before, long expectedTotal)
            throws SQLException {
        Map<String, Long> last = before;
        for (int i = 0; i < 80; i++) {
            last = scanCounts();
            long total = 0L;
            for (Map.Entry<String, Long> e : last.entrySet()) {
                total += e.getValue() - before.getOrDefault(e.getKey(), 0L);
            }
            if (total >= expectedTotal) {
                return last;
            }
            sleepQuietly(250L);
        }
        return last;
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static HikariDataSource pool() {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(URL);
        config.setUsername(USER);
        config.setPassword(PASSWORD);
        config.setMaximumPoolSize(4);
        config.setPoolName("tradehub-shard-it");
        return new HikariDataSource(config);
    }

    private static TradeStorageProperties storageProperties() {
        return new TradeStorageProperties(true, URL, USER, PASSWORD, SCHEMA, 4, true);
    }
}
