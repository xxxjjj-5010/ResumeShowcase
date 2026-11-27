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
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * <b>整套换库</b>（#25-13）：把 PG 上一个命名空间里的<b>全部表</b>搬进 MySQL。
 *
 * <h2>它推掉的是哪一条边界</h2>
 * {@code infra/README.md} §9.6 那张表里最后一格 ❌ 就是它。上一轮（#25-12）做完的是
 * "跨方言搬<b>分表</b>"—— 表选择语义仍是"按库下标搬分表"。本类做的是另一件事：
 * <b>表集合由目标库定义、列清单从元数据读出来、九张表一次搬完</b>。
 *
 * <h2>与 {@code OrderShardMigratorCrossEngineIntegrationTest} 的关系</h2>
 * 那一类问的是"跨方言的<u>搬运</u>对不对"（方言、时刻、精度）；
 * 本类问的是"跨方言的<u>整套换库</u>对不对"（表范围、列集合、能否重跑）。
 * 两者共用同一套判据（{@link RowFingerprint} + {@code TableVerification}），
 * 所以本类<b>不需要</b>再证一遍方言 —— 它要证的是那些"只在整表形态下才存在"的问题。
 *
 * <h2>它需要什么</h2>
 * PostgreSQL 16（{@code hub-postgres}，5432）与 MySQL 8.4（{@code hub-mysql}，3306）。
 * 任一侧连不上时整类 Skipped，原因落进 surefire 报告。
 * 四个库名全部以 {@code tradehub_swap} 开头，本类独占。
 */
@DisplayName("整套换库：真 PG 全部表 → 真 MySQL（#25-13）")
class SchemaMigratorCrossEngineIntegrationTest {

    /** 源：PG 里的 schema。 */
    private static final String PG_SCHEMA = "tradehub_swap_src";

    /** 目标：MySQL 里的 database。 */
    private static final String MY_SCHEMA = "tradehub_swap_it";

    /** 一个<b>建好了但一张表都没有</b>的库，用来验证"空范围不得静默成功"。 */
    private static final String EMPTY_SCHEMA = "tradehub_swap_empty";

    /** 真实存量演习的目标库。 */
    private static final String LIVE_TARGET = "tradehub_swap_live";

    /** 真实存量演习的源：PG 上那个真在用的 schema（只读它）。 */
    private static final String REAL_PG_SCHEMA = "tradehub";

    /** 与生产装配同规格。 */
    private static final OrderNoGenerator.ShardSpec SPEC = new OrderNoGenerator.ShardSpec(2, 2);

    /** 历史遗留表名（不分片时代的订单表）：它只存在于源侧，是"源独有表"策略的真实原型。 */
    private static final String LEGACY_ORDER = TradeSchemaInitializer.TABLE_ORDER;

    private static final String PG_URL = System.getProperty("tradehub.pg.url",
            "jdbc:postgresql://localhost:5432/agenthub");
    private static final String PG_USER = System.getProperty("tradehub.pg.user", "hub");
    private static final String PG_PASSWORD = System.getProperty("tradehub.pg.password", "hub123456");

    private static final String MY_HOST = System.getProperty("tradehub.mysql.host", "localhost");
    private static final int MY_PORT = Integer.parseInt(System.getProperty("tradehub.mysql.port", "3306"));
    private static final String MY_USER = System.getProperty("tradehub.mysql.user", "hub");
    private static final String MY_PASSWORD = System.getProperty("tradehub.mysql.password", "hub123456");

    /** 播种的基础时刻：<b>刻意带微秒</b>（微秒是两侧时间列都能存住的最小精度）。 */
    private static final Instant SEED_BASE = Instant.parse("2026-10-08T03:17:09.123456Z");

    private static final String RUN_STAMP = DateTimeFormatter.ofPattern("yyyyMMddHHmmssSSS")
            .format(Instant.now().atZone(ZoneId.of("Asia/Shanghai")));

    private static HikariDataSource pgPool;
    private static HikariDataSource myPool;

    private static String unavailableReason;

    /**
     * 本工程的九个逻辑表在这个规格下展开成的物理表清单。
     *
     * <p>它由 {@link TradeSchemaInitializer} 自己的常量与 {@code orderTableNames(SPEC)}
     * 推导 —— 刻意<b>不</b>去问 {@link SchemaMigrator} 的元数据读取结果：
     * 那个结果正是被测对象，用它当期望值就是把"被测"和"期望"绑成同一个东西。
     */
    private static List<String> expectedTables() {
        List<String> tables = new ArrayList<>(TradeSchemaInitializer.orderTableNames(SPEC));
        tables.addAll(TradeSchemaInitializer.NON_SHARDED_TABLES);
        tables.sort(String::compareTo);
        return tables;
    }

    // ------------------------------------------------------------------
    // 装配
    // ------------------------------------------------------------------

    @BeforeAll
    static void probeAndPrepare() throws SQLException {
        DriverManager.setLoginTimeout(3);

        try (Connection ignored = DriverManager.getConnection(PG_URL, PG_USER, PG_PASSWORD)) {
            assertThat(ignored.isClosed()).isFalse();
        } catch (SQLException e) {
            unavailableReason = "PostgreSQL 不可达（" + PG_URL + "），跳过整套换库集成测试。"
                    + "本机起库方式见 E:\\Projects\\infra\\README.md。原因：" + e.getMessage();
            return;
        }

        try (Connection admin = DriverManager.getConnection(mysqlAdminUrl(), MY_USER, MY_PASSWORD);
             Statement statement = admin.createStatement()) {
            for (String schema : List.of(MY_SCHEMA, EMPTY_SCHEMA, LIVE_TARGET)) {
                statement.execute(SqlDialect.MYSQL.dropNamespace(schema));
                statement.execute(SqlDialect.MYSQL.createNamespace(schema));
            }
        } catch (SQLException e) {
            unavailableReason = "MySQL 不可达（" + mysqlAdminUrl() + "），跳过整套换库集成测试。"
                    + "本机起库方式见 E:\\Projects\\infra\\README.md（第十一节）。原因：" + e.getMessage();
            return;
        }

        pgPool = pool(SqlDialect.POSTGRES, PG_URL, "swap-pg");
        myPool = pool(SqlDialect.MYSQL, mysqlUrl(MY_SCHEMA), "swap-mysql");

        try (Connection connection = pgPool.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute(SqlDialect.POSTGRES.dropNamespace(PG_SCHEMA));
        }
    }

    @AfterAll
    static void closePools() {
        // Arrays.asList 而不是 List.of —— 见 §3.36 缺陷 127（List.of 不收 null，
        // 会让下面那句 null 检查在"库不可达"时执行不到，把干净 Skipped 变成 NullPointer）。
        for (HikariDataSource pool : java.util.Arrays.asList(myPool, pgPool)) {
            if (pool != null) {
                pool.close();
            }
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
        config.setMaximumPoolSize(4);
        config.setPoolName(name);
        config.setTransactionIsolation(dialect.transactionIsolation());
        return new HikariDataSource(config);
    }

    /**
     * 每一例开始前把两侧<b>整形成同一份 DDL、且全空</b>，并当场断言基准是零。
     *
     * <p>做法是"先 DROP 掉全部表、再跑一遍生产的建表器"，而不是 {@code DELETE}：
     * 有一例会故意 {@code DROP COLUMN} 破坏目标形状，而 {@code CREATE TABLE IF NOT EXISTS}
     * 修不好一张已经存在的表 —— 只有"删干净再建"能让每一例都从同一个形状开始。
     */
    @BeforeEach
    void resetShape() throws SQLException {
        Assumptions.assumeTrue(unavailableReason == null, unavailableReason);

        // 整块命名空间推倒重来（而不是 DELETE）：有一例会故意 DROP COLUMN 破坏目标形状，
        // 而 CREATE TABLE IF NOT EXISTS 修不好一张已经存在的表。
        try (Connection connection = pgPool.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute(SqlDialect.POSTGRES.dropNamespace(PG_SCHEMA));
        }
        try (Connection admin = DriverManager.getConnection(mysqlAdminUrl(), MY_USER, MY_PASSWORD);
             Statement statement = admin.createStatement()) {
            statement.execute(SqlDialect.MYSQL.dropNamespace(MY_SCHEMA));
            statement.execute(SqlDialect.MYSQL.createNamespace(MY_SCHEMA));
        }

        new TradeSchemaInitializer(pgPool, PG_SCHEMA, SPEC, SqlDialect.POSTGRES).initialize();
        new TradeSchemaInitializer(myPool, MY_SCHEMA, SPEC, SqlDialect.MYSQL).initialize();

        for (String table : expectedTables()) {
            assertThat(count(myPool, MY_SCHEMA, table))
                    .as("清理之后目标侧的 %s 必须是空的（残留会让绝对行数断言失去意义）", table)
                    .isZero();
        }
        assertThat(tablesOn(pgPool, SqlDialect.POSTGRES, PG_SCHEMA))
                .as("源侧的物理表集合应当就是这 %d 张（多出 %s 说明残留没清干净）",
                        expectedTables().size(), LEGACY_ORDER)
                .containsExactlyElementsOf(expectedTables());
    }

    // ------------------------------------------------------------------
    // 1. ★ 核心：整套搬完，逐表行数与指纹都相同
    // ------------------------------------------------------------------

    @Test
    @DisplayName("★ 九张逻辑表（十张物理表）一次搬完：逐表行数相同、SHA-256 指纹相同、校验通过")
    void wholeSchemaMovesAcrossEngines() throws SQLException {
        seedSource();

        SchemaMigrator migrator = migrator();
        OrderShardMigrator.MigrationReport report = migrator.migrate();

        System.out.println("[整套换库] " + migrator.describeScope());
        System.out.println("[整套换库] " + report.describe());

        assertThat(report.clean()).as(report.describe()).isTrue();
        assertThat(report.verifications())
                .as("校验报告必须覆盖目标的每一张表 —— 少一张就是「没搬」被当成了「搬完」")
                .hasSize(expectedTables().size())
                .extracting(OrderShardMigrator.TableVerification::table)
                .containsExactlyElementsOf(expectedTables());

        for (String table : expectedTables()) {
            OrderShardMigrator.TableVerification verification = verificationOf(report.verifications(), table);
            assertThat(verification.sourceFingerprint())
                    .as("%s 的指纹必须是 64 位十六进制（两侧相同才说明内容一致）", table)
                    .hasSize(64)
                    .isEqualTo(verification.targetFingerprint());
            assertThat(verification.targetRows()).isEqualTo(verification.sourceRows());
        }

        // 行数是"搬对了多少"的唯一可比口径，逐表点名断言（不是"总数对上了"）
        assertThat(count(myPool, MY_SCHEMA, "trade_order_1_0")).isEqualTo(2);
        assertThat(count(myPool, MY_SCHEMA, "trade_order_0_0")).isZero();
        assertThat(count(myPool, MY_SCHEMA, "stock_journal")).isEqualTo(2);
        assertThat(count(myPool, MY_SCHEMA, "local_message")).isEqualTo(2);

        // 大小写必须原样落地（MySQL 的排序规则被钉在 utf8mb4_bin；见 SqlDialect 差异表第 3 条）
        //
        // ★ 这三行同时是缺陷 115 的回归网：sku_stock 是全场唯一一张"主键值大小写不同"的表
        //   （SKU-A / SKU-B / sku-a），也正是它让"顺序敏感指纹"在跨引擎下报出了纯误报。
        //   上面那句 report.clean() 为真 + 这里"三行都在、大小写是两个不同的键"合起来，
        //   才等于"判据不再依赖库的排序，且大小写没有被抹平"。
        assertThat(count(myPool, MY_SCHEMA, "sku_stock")).isEqualTo(3);
        assertThat(scalar(myPool, MY_SCHEMA, "SELECT COUNT(*) FROM " + MY_SCHEMA
                + ".sku_stock WHERE sku_id = 'SKU-A'")).isEqualTo(1L);
        assertThat(scalar(myPool, MY_SCHEMA, "SELECT COUNT(*) FROM " + MY_SCHEMA
                + ".sku_stock WHERE sku_id = 'sku-a'")).as("大小写不同是两行，不是一行").isEqualTo(1L);
    }

    @Test
    @DisplayName("★ 时刻落地的<b>裸值</b>在两侧逐字符相同：不是「差 8 小时」而是同一个 UTC 时刻")
    void timestampsLandAsTheSameUtcWallClockOnBothSides() throws SQLException {
        seedSource();
        migrator().migrate();

        // 两侧各自的"库自己渲染出来的时刻文本"必须一致。
        // 这条断言直接打的是那条不报错、只差 8 小时的路径：若 MySQL 侧按连接时区做了换算，
        // 两个串会差 8 小时，而行数、指纹之外的任何东西都看不出来。
        //
        // ★ 但 PG 侧<b>必须</b>先写 `AT TIME ZONE 'UTC'`，理由是本轮真库当场教的一课：
        //   `to_char(timestamptz, …)` 渲染的是**会话时区**里的墙上时间（本机是 Asia/Shanghai，
        //   于是 SEED_BASE 的 UTC 03:17:09 被渲染成 11:17:09），而 MySQL 的 `datetime(6)`
        //   是**裸墙上时间**、`DATE_FORMAT` 原样输出（03:17:09）。两边都"对"，
        //   差的那 8 小时是**渲染规则**的差，不是数据的差 ——
        //   第一版探针漏了这句，于是它自己成了那条"看起来差 8 小时"的假告警。
        //   `timestamptz AT TIME ZONE 'UTC'` 拿到的才是与 MySQL `datetime` 同义的裸 UTC 值。
        String fromPg = scalarText(pgPool, PG_SCHEMA,
                "SELECT to_char(next_attempt_at AT TIME ZONE 'UTC', 'YYYY-MM-DD HH24:MI:SS.US') FROM "
                        + PG_SCHEMA + ".local_message ORDER BY message_id LIMIT 1");
        String fromMy = scalarText(myPool, MY_SCHEMA,
                "SELECT DATE_FORMAT(next_attempt_at, '%Y-%m-%d %H:%i:%s.%f') FROM "
                        + MY_SCHEMA + ".local_message ORDER BY message_id LIMIT 1");

        System.out.println("[整套换库-时刻] PG 渲染=" + fromPg + "；MySQL 渲染=" + fromMy);
        assertThat(fromMy).isEqualTo(fromPg);
        assertThat(fromPg).startsWith("2026-10-08 03:17:09.123456");
    }

    // ------------------------------------------------------------------
    // 2. ★ 重跑的真实边界：有一张表说不
    // ------------------------------------------------------------------

    @Test
    @DisplayName("★ 第二次运行被<b>拒绝</b>并点名 stock_journal：它在目标上有数据且没有唯一键")
    void secondRunIsRefusedBecauseOneTableHasNoUniqueKey() throws SQLException {
        seedSource();
        SchemaMigrator migrator = migrator();
        assertThat(migrator.migrate().clean()).isTrue();

        assertThatThrownBy(migrator::migrate)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("stock_journal")
                .hasMessageContaining("唯一约束");

        System.out.println("[整套换库-重跑] 被拒绝（stock_journal 无唯一键且目标已有数据）—— "
                + "「重跑永远安全」的主语是目标表，不是工具");
    }

    @Test
    @DisplayName("把那张无唯一键的表清空之后重跑：其余九张表插入 0 行（幂等），它自己重新搬一遍")
    void afterClearingTheKeylessTableTheRestIsIdempotent() throws SQLException {
        seedSource();
        SchemaMigrator migrator = migrator();
        migrator.migrate();

        execute(myPool, MY_SCHEMA, "DELETE FROM " + MY_SCHEMA + "."
                + TradeSchemaInitializer.TABLE_STOCK_JOURNAL);

        OrderShardMigrator.MigrationReport second = migrator.migrate();
        System.out.println("[整套换库-清空后重跑] " + second.describe());
        assertThat(second.clean()).isTrue();

        List<String> reinserted = new ArrayList<>();
        for (OrderShardMigrator.CopyCounts copy : second.copies()) {
            if (copy.inserted() > 0) {
                reinserted.add(copy.table());
            }
        }
        assertThat(reinserted)
                .as("只有刚被清空的那张表会重新插入；其余的表全部命中唯一键（inserted=0）")
                .containsExactly(TradeSchemaInitializer.TABLE_STOCK_JOURNAL);
        for (OrderShardMigrator.CopyCounts copy : second.copies()) {
            if (!TradeSchemaInitializer.TABLE_STOCK_JOURNAL.equals(copy.table())) {
                assertThat(copy.inserted())
                        .as("%s 的第二次插入必须是 0（幂等靠目标表的唯一键）", copy.table())
                        .isZero();
            }
            // ⚠️ 这里写 scanned() > 0 是错的，而且错得很典型（本用例第一版就是这么红的）：
            //    源上有两张<b>空的</b>订单分表（trade_order_0_0 / trade_order_0_1，各 0 行），
            //    它们读到的就是 0 行 —— "扫过 0 行"不等于"没扫过"，而 scanned 这个数
            //    表达的是行数不是"有没有访问过"。能被断言的是一件更强的事：
            //    每一张表读到的行数与它此刻在源上的真实行数逐表相等（空表就是 0）。
            assertThat(copy.scanned())
                    .as("%s 的第二次运行仍然完整读过源表（行数应与源表此刻一致，空表就是 0）", copy.table())
                    .isEqualTo(count(pgPool, PG_SCHEMA, copy.table()));
        }
    }

    // ------------------------------------------------------------------
    // 3. 源独有表：空的只是笔记，有数据的才拦人
    // ------------------------------------------------------------------

    @Test
    @DisplayName("源独有且<b>为空</b>的历史表：不参与搬运、不拦人，但名字必须被报出来")
    void anEmptySourceOnlyTableIsNotedButDoesNotBlock() throws SQLException {
        // trade_order 是"不分片时代"的订单表：目标形态里没有它，源上还留着壳
        new TradeSchemaInitializer(pgPool, PG_SCHEMA, SqlDialect.POSTGRES).initialize();
        seedSource();

        SchemaMigrator migrator = migrator();
        OrderShardMigrator.MigrationReport report = migrator.migrate();

        System.out.println("[整套换库-源独有表(空)] " + migrator.describeScope());
        assertThat(migrator.sourceOnlyTables()).containsExactly(LEGACY_ORDER);
        assertThat(migrator.sourceOnlyTablesWithRows()).isEmpty();
        assertThat(report.clean())
                .as("空的历史表没有数据可丢，不该让整次搬运报成「未通过」 —— 会叫的狼没人听")
                .isTrue();
        assertThat(report.verifications())
                .as("它不进校验报告（报告里的每一行都代表一件要处理的事）")
                .extracting(OrderShardMigrator.TableVerification::table)
                .doesNotContain(LEGACY_ORDER);
    }

    @Test
    @DisplayName("★ 源独有且<b>有数据</b>的历史表：必须让 clean() 为假，并明说目标侧没有这张表")
    void aSourceOnlyTableWithRowsBlocksAndSaysWhy() throws SQLException {
        new TradeSchemaInitializer(pgPool, PG_SCHEMA, SqlDialect.POSTGRES).initialize();
        seedSource();
        insert(pgPool, SqlDialect.POSTGRES, PG_SCHEMA, LEGACY_ORDER,
                "order_id, user_id, sku_id, quantity, amount_cents, status, created_at",
                legacyOrderId(), "u-legacy", "SKU-A", 1, 100L, "CREATED", SEED_BASE);

        SchemaMigrator migrator = migrator();
        OrderShardMigrator.MigrationReport report = migrator.migrate();

        System.out.println("[整套换库-源独有表(有数据)] " + report.describe());
        assertThat(migrator.sourceOnlyTablesWithRows()).containsExactly(LEGACY_ORDER);
        assertThat(report.clean()).as("那些行不会被搬走，必须让人看见").isFalse();

        OrderShardMigrator.TableVerification legacy = verificationOf(report.verifications(), LEGACY_ORDER);
        assertThat(legacy.sourceExists()).isTrue();
        assertThat(legacy.targetExists()).isFalse();
        assertThat(legacy.describe())
                .contains("表不存在")
                .contains("两侧的表存在性不同");
    }

    // ------------------------------------------------------------------
    // 4. 飞行前检查：拒绝的时候一个字节都不写
    // ------------------------------------------------------------------

    @Test
    @DisplayName("★ 列集合分歧（目标少一列）在写任何一行之前被拒绝，并指出是哪一列")
    void columnDivergenceIsRefusedBeforeAnythingIsWritten() throws SQLException {
        seedSource();
        execute(myPool, MY_SCHEMA, "ALTER TABLE " + MY_SCHEMA + "."
                + TradeSchemaInitializer.TABLE_PRODUCT + " DROP COLUMN title");

        assertThatThrownBy(() -> migrator().migrate())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("title")
                .hasMessageContaining("列集合");

        // ★ 这就是"飞行前检查"的全部价值：资格不够时，一张表都没动过。
        //   否则运维要自己从日志里读出"哪几张表已经搬过了" —— 而那是最难读的信息。
        for (String table : expectedTables()) {
            assertThat(count(myPool, MY_SCHEMA, table))
                    .as("被拒绝之后目标侧的 %s 必须还是空的", table)
                    .isZero();
        }
        System.out.println("[整套换库-列集合分歧] 被拒绝，且目标侧十张表全部仍为 0 行（一个字节都没写）");
    }

    @Test
    @DisplayName("★ 目标库一张表都没有时当场拒绝，而不是「校验通过」地什么都没搬")
    void anEmptyTargetNamespaceIsRefusedInsteadOfSucceedingSilently() throws SQLException {
        HikariDataSource emptyPool = pool(SqlDialect.MYSQL, mysqlUrl(EMPTY_SCHEMA), "swap-empty");
        try {
            SchemaMigrator migrator = new SchemaMigrator(pgPool, PG_SCHEMA, emptyPool, EMPTY_SCHEMA,
                    SqlDialect.POSTGRES, SqlDialect.MYSQL, 100);
            assertThat(migrator.tablesToMove()).isEmpty();
            assertThatThrownBy(migrator::migrate)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("一张表都没有");
            System.out.println("[整套换库-空目标] 被拒绝：空范围会让「校验通过」变成一句什么都没做的事的总结");
        } finally {
            emptyPool.close();
        }
    }

    // ------------------------------------------------------------------
    // 5. ★ 把 §1.28.9 那条"离线测不了"的问题用真库回答掉
    // ------------------------------------------------------------------

    @Test
    @DisplayName("★ Instant 的纳秒被两侧时间列各自截掉，但<b>截法相同</b>——跨引擎指纹因此不受影响")
    void nanosecondPrecisionIsCutByBothEnginesInTheSameWay() throws SQLException {
        // Instant 能到纳秒，PG 的 timestamptz 与 MySQL 的 datetime(6) 都只到微秒。
        // 问题是：这次截断发生在写库那一刻，离线测不了 —— 而它有两种可能的行为
        // （截尾 vs 四舍五入），两者的差值在迁移判据上是"看得见"还是"看不见"，
        // 只能由真库回答。本用例就是回答它。
        Instant withNanos = SEED_BASE.plusNanos(789);   // …123456789

        // 用 local_tx_log：它是本工程里"可空 text 列 + 非空时刻列"都齐备的那张表，
        // 而 coupon_hold 的 DDL 里<b>没有</b> recorded_at（只有 order_id/amount_cents/state）
        // —— 那是本用例第一版选错表的地方，选错的症状是 PROBE 时一句"列不存在"。
        insert(pgPool, SqlDialect.POSTGRES, PG_SCHEMA, TradeSchemaInitializer.TABLE_TX_LOG,
                "biz_key, state, cause, reason, recorded_at", "nano-pg", "COMMITTED", "OK", null, SEED_BASE);
        insert(myPool, SqlDialect.MYSQL, MY_SCHEMA, TradeSchemaInitializer.TABLE_TX_LOG,
                "biz_key, state, cause, reason, recorded_at", "nano-my", "COMMITTED", "OK", null, SEED_BASE);

        Instant readFromPg = readInstantBack(pgPool, SqlDialect.POSTGRES, PG_SCHEMA, "nano-pg", withNanos);
        Instant readFromMy = readInstantBack(myPool, SqlDialect.MYSQL, MY_SCHEMA, "nano-my", withNanos);

        long pgDrift = Duration.between(withNanos, readFromPg).toNanos();
        long myDrift = Duration.between(withNanos, readFromMy).toNanos();
        System.out.println("[整套换库-纳秒] 写入 " + withNanos + "（纳秒位 " + withNanos.getNano() + "）；"
                + "PG 读回 " + readFromPg + "（偏移 " + pgDrift + " ns）；"
                + "MySQL 读回 " + readFromMy + "（偏移 " + myDrift + " ns）");

        assertThat(readFromPg).as("两侧读回来的必须<b>完全相同</b> —— 只要一侧截尾、另一侧四舍五入，"
                        + "跨引擎就会凭空出现 1 微秒的「漂移」，而它是工具造成的假告警")
                .isEqualTo(readFromMy);
        assertThat(readFromPg.getNano() % 1_000)
                .as("读回来的值不可能带亚微秒位（两侧的时间列都只到微秒）")
                .isZero();
        assertThat(Math.abs(pgDrift)).as("偏移应当只是「亚微秒那部分的取舍」，不该是别的量级")
                .isLessThan(1_000);
    }

    // ------------------------------------------------------------------
    // 6. ★ 真实存量演习（只读源库）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("★ 真实演习：把本机 PG 上那个真在用的 tradehub schema 整批搬进一个新建的 MySQL 库")
    void realPostgresStockMovesIntoAFreshMysqlDatabase() throws SQLException {
        // 这一例<b>不</b>重建源：源就是本机那套真在用的数据。断言因此全部是相对的
        // （两侧互相比较），而不是相对某个写死的期望值 —— 真实存量有多少行不是本用例该关心的事。
        List<String> sourceTables = tablesOn(pgPool, SqlDialect.POSTGRES, REAL_PG_SCHEMA);
        Assumptions.assumeTrue(!sourceTables.isEmpty(),
                "PG 上没有 " + REAL_PG_SCHEMA + " 这个 schema（真实存量演习跳过）");

        // 目标：一个新建的库 + 本工程同一份 DDL（这才是"换库"的真实步骤顺序）
        try (Connection admin = DriverManager.getConnection(mysqlAdminUrl(), MY_USER, MY_PASSWORD);
             Statement statement = admin.createStatement()) {
            statement.execute(SqlDialect.MYSQL.dropNamespace(LIVE_TARGET));
            statement.execute(SqlDialect.MYSQL.createNamespace(LIVE_TARGET));
        }
        HikariDataSource livePool = pool(SqlDialect.MYSQL, mysqlUrl(LIVE_TARGET), "swap-live");
        try {
            new TradeSchemaInitializer(livePool, LIVE_TARGET, SPEC, SqlDialect.MYSQL).initialize();

            SchemaMigrator migrator = new SchemaMigrator(pgPool, REAL_PG_SCHEMA, livePool, LIVE_TARGET,
                    SqlDialect.POSTGRES, SqlDialect.MYSQL, 100);
            List<String> targetTables = migrator.tablesToMove();
            List<String> missingOnSource = new ArrayList<>(targetTables);
            missingOnSource.removeAll(sourceTables);
            Assumptions.assumeTrue(missingOnSource.isEmpty(),
                    "真实 schema " + REAL_PG_SCHEMA + " 上缺少目标需要的表：" + missingOnSource + "（跳过）");

            OrderShardMigrator.MigrationReport report = migrator.migrate();
            System.out.println("[真实存量演习] " + migrator.describeScope());
            System.out.println("[真实存量演习] " + report.describe());

            // 源独有表（本机就是那张历史遗留的 trade_order）不算漂移的判据：
            // 它是否为空由真实数据决定，不是本用例能控制的。
            assertThat(report.verifications())
                    .filteredOn(OrderShardMigrator.TableVerification::targetExists)
                    .as("两侧都有的表必须逐表一致")
                    .allMatch(OrderShardMigrator.TableVerification::consistent);
            assertThat(report.verifications())
                    .filteredOn(OrderShardMigrator.TableVerification::targetExists)
                    .hasSize(targetTables.size())
                    .allMatch(v -> v.sourceFingerprint().equals(v.targetFingerprint()));
        } finally {
            livePool.close();
        }
    }

    // ------------------------------------------------------------------
    // 装置
    // ------------------------------------------------------------------

    private static SchemaMigrator migrator() {
        return new SchemaMigrator(pgPool, PG_SCHEMA, myPool, MY_SCHEMA,
                SqlDialect.POSTGRES, SqlDialect.MYSQL, 100);
    }

    /**
     * 往源侧播一批确定的数据，覆盖本工程 schema 用到的<b>全部五个类型族</b>：
     * {@code varchar} / {@code text} / {@code integer} / {@code bigint} / 时刻列，
     * 外加两个可空文本列（{@code local_tx_log.reason} 与 {@code local_message.last_error}）的 null。
     */
    private static void seedSource() throws SQLException {
        insert(pgPool, SqlDialect.POSTGRES, PG_SCHEMA, "trade_order_1_0",
                "order_id, user_id, sku_id, quantity, amount_cents, status, created_at",
                orderId(1, 0, 1), "u-1", "SKU-A", 2, 1999L, "CREATED", SEED_BASE);
        insert(pgPool, SqlDialect.POSTGRES, PG_SCHEMA, "trade_order_1_0",
                "order_id, user_id, sku_id, quantity, amount_cents, status, created_at",
                orderId(1, 0, 2), "u-2", "sku-a", 1, 100L, "PAID", SEED_BASE.plusSeconds(1));
        insert(pgPool, SqlDialect.POSTGRES, PG_SCHEMA, "trade_order_1_1",
                "order_id, user_id, sku_id, quantity, amount_cents, status, created_at",
                orderId(1, 1, 1), "u-3", "SKU-B", 3, 50L, "CANCELLED", SEED_BASE.plusSeconds(2));

        insert(pgPool, SqlDialect.POSTGRES, PG_SCHEMA, TradeSchemaInitializer.TABLE_STOCK,
                "sku_id, total, reserved", "SKU-A", 10, 2);
        insert(pgPool, SqlDialect.POSTGRES, PG_SCHEMA, TradeSchemaInitializer.TABLE_STOCK,
                "sku_id, total, reserved", "SKU-B", 5, 0);
        insert(pgPool, SqlDialect.POSTGRES, PG_SCHEMA, TradeSchemaInitializer.TABLE_STOCK,
                "sku_id, total, reserved", "sku-a", 1, 0);

        insert(pgPool, SqlDialect.POSTGRES, PG_SCHEMA, TradeSchemaInitializer.TABLE_TX_LOG,
                "biz_key, state, cause, reason, recorded_at", "biz-1", "COMMITTED", "OK", null, SEED_BASE);
        insert(pgPool, SqlDialect.POSTGRES, PG_SCHEMA, TradeSchemaInitializer.TABLE_TX_LOG,
                "biz_key, state, cause, reason, recorded_at", "biz-2", "ROLLED_BACK", "NO_STOCK",
                "库存不足", SEED_BASE.plusSeconds(3));

        insert(pgPool, SqlDialect.POSTGRES, PG_SCHEMA, TradeSchemaInitializer.TABLE_MESSAGE,
                "message_id, topic, biz_key, body, delay_level, state, attempts, max_attempts,"
                        + " next_attempt_at, last_error, created_at, updated_at",
                "msg-1", "TRADE_ORDER", "biz-1", "{\"orderId\":\"x\"}", 0, "CONFIRMED", 1, 5,
                SEED_BASE, null, SEED_BASE, SEED_BASE);
        insert(pgPool, SqlDialect.POSTGRES, PG_SCHEMA, TradeSchemaInitializer.TABLE_MESSAGE,
                "message_id, topic, biz_key, body, delay_level, state, attempts, max_attempts,"
                        + " next_attempt_at, last_error, created_at, updated_at",
                "msg-2", "TRADE_ORDER", "biz-2", "{\"orderId\":\"y\"}", 3, "INIT", 2, 5,
                SEED_BASE.plusSeconds(60), "broker 不可用", SEED_BASE, SEED_BASE.plusSeconds(9));

        insert(pgPool, SqlDialect.POSTGRES, PG_SCHEMA, TradeSchemaInitializer.TABLE_COUPON_HOLD,
                "order_id, amount_cents, state", orderId(1, 0, 1), 500L, "HELD");

        // 没有主键的那张表（本用例的关键角色）
        insert(pgPool, SqlDialect.POSTGRES, PG_SCHEMA, TradeSchemaInitializer.TABLE_STOCK_JOURNAL,
                "order_id, sku_id, quantity, kind, recorded_at",
                orderId(1, 0, 1), "SKU-A", 2, "RESERVE", SEED_BASE);
        insert(pgPool, SqlDialect.POSTGRES, PG_SCHEMA, TradeSchemaInitializer.TABLE_STOCK_JOURNAL,
                "order_id, sku_id, quantity, kind, recorded_at",
                orderId(1, 0, 2), "sku-a", 1, "RESERVE", SEED_BASE.plusSeconds(1));

        insert(pgPool, SqlDialect.POSTGRES, PG_SCHEMA, TradeSchemaInitializer.TABLE_PRODUCT,
                "sku_id, title, price_cents, category_id, description, updated_at",
                "SKU-A", "iPhone 15", 599900L, "phone", "商品描述", SEED_BASE);
    }

    private static String orderId(int gene, int tableIndex, int seq) {
        return RUN_STAMP + String.format("%02d", gene * 2 + tableIndex) + String.format("%03d", seq);
    }

    private static String legacyOrderId() {
        return RUN_STAMP + "99001";
    }

    private static void execute(HikariDataSource pool, String namespace, String sql) throws SQLException {
        try (Connection connection = pool.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static void insert(HikariDataSource pool, SqlDialect dialect, String namespace, String table,
                               String columns, Object... values) throws SQLException {
        String sql = "INSERT INTO " + namespace + "." + table + " (" + columns + ") VALUES ("
                + String.join(", ", Collections.nCopies(values.length, "?")) + ")";
        try (Connection connection = pool.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) {
                Object value = values[i];
                if (value == null) {
                    ps.setNull(i + 1, Types.VARCHAR);
                } else if (value instanceof Instant instant) {
                    ps.setObject(i + 1, dialect.toDbInstant(instant));
                } else {
                    ps.setObject(i + 1, value);
                }
            }
            ps.executeUpdate();
        }
    }

    /** 把 {@code withNanos} 写进 {@code local_tx_log.recorded_at}，再读回来 —— 用来问"纳秒去哪了"。 */
    private static Instant readInstantBack(HikariDataSource pool, SqlDialect dialect, String namespace,
                                           String bizKey, Instant withNanos) throws SQLException {
        String update = "UPDATE " + namespace + "." + TradeSchemaInitializer.TABLE_TX_LOG
                + " SET recorded_at = ? WHERE biz_key = ?";
        try (Connection connection = pool.getConnection()) {
            try (PreparedStatement ps = connection.prepareStatement(update)) {
                ps.setObject(1, dialect.toDbInstant(withNanos));
                ps.setString(2, bizKey);
                ps.executeUpdate();
            } catch (SQLException e) {
                // 走到这里只可能是"这张表没有 recorded_at"—— 那说明用例选错了表，如实上抛
                throw new IllegalStateException(TradeSchemaInitializer.TABLE_TX_LOG
                        + " 上没有可写的 recorded_at：本用例选错了表", e);
            }
            try (PreparedStatement ps = connection.prepareStatement(
                    "SELECT recorded_at FROM " + namespace + "." + TradeSchemaInitializer.TABLE_TX_LOG
                            + " WHERE biz_key = ?")) {
                ps.setString(1, bizKey);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        throw new IllegalStateException("刚写进去的行读不到了：" + bizKey);
                    }
                    return dialect.readInstant(rs, "recorded_at");
                }
            }
        }
    }

    private static long count(HikariDataSource pool, String namespace, String table) throws SQLException {
        return scalar(pool, namespace, "SELECT COUNT(*) FROM " + namespace + "." + table);
    }

    private static long scalar(HikariDataSource pool, String namespace, String sql) throws SQLException {
        try (Connection connection = pool.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getLong(1) : 0L;
        }
    }

    private static String scalarText(HikariDataSource pool, String namespace, String sql) throws SQLException {
        try (Connection connection = pool.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    /** 一张库/ schema 上真实存在的表（用方言给的元数据位置读，与工具的实现同一条路径）。 */
    private static List<String> tablesOn(HikariDataSource pool, SqlDialect dialect, String namespace)
            throws SQLException {
        SqlDialect.JdbcNamespace scope = dialect.jdbcNamespace(namespace);
        List<String> tables = new ArrayList<>();
        try (Connection connection = pool.getConnection();
             ResultSet rs = connection.getMetaData().getTables(scope.catalog(), scope.schema(), "%",
                     new String[]{"TABLE"})) {
            while (rs.next()) {
                tables.add(rs.getString("TABLE_NAME"));
            }
        }
        tables.sort(String::compareTo);
        return tables;
    }

    private static OrderShardMigrator.TableVerification verificationOf(
            List<OrderShardMigrator.TableVerification> verifications, String table) {
        return verifications.stream()
                .filter(v -> v.table().equals(table))
                .findFirst()
                .orElseThrow(() -> new AssertionError("校验报告里没有 " + table));
    }
}
