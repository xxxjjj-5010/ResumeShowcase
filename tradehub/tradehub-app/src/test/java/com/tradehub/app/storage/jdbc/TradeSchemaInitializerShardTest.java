package com.tradehub.app.storage.jdbc;

import com.tradehub.domain.order.OrderNoGenerator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 建表 DDL 的分片形态（#25-7）—— 纯离线，不需要数据库。
 *
 * <h2>这份测试凭什么值得写（而不是"DDL 反正跑得起来"）</h2>
 * 分片这件事的全部风险都集中在"表名"上：建表建了 {@code trade_order_1_1}、
 * 而路由往 {@code trade_order_1_0} 写 —— 这种错的症状是
 * "写订单报 relation does not exist"，但建表日志里明明写着建过了，
 * 于是排障方向会歪向"权限/搜索路径/连错库"。
 *
 * <p>所以这里要钉的不是"建了几张表"，而是<b>表名从哪来</b>：
 * {@link TradeSchemaInitializer#orderTableNames} 必须由
 * {@link OrderNoGenerator.ShardSpec#locate} 推导。路由那一侧（{@code ShardingDataSourceConfiguration}）
 * 用的是同一条推导路径，所以这份测试覆盖的正是"两边表名会不会漂移"。
 *
 * <h2>另一条更重要的断言：分片<b>只</b>影响订单表</h2>
 * "拆订单表"这件事一旦蔓延到库存表 / 消息表，后果不是变慢，而是
 * "订单在库 1、扣库存在库 0"的跨库写 —— 而 {@code JdbcUnitOfWork} 的事务边界是一条连接，
 * 跨库之后本地消息表的原子性就没了。所以第 5 条用例用<b>等值</b>断言
 * （不是"包含"）把非订单表的语句逐条比出来：包含断言会放过空格与顺序的漂移，
 * 而漂移正是这类回归的入口。
 */
@DisplayName("TradeSchemaInitializer 分片形态（#25-7）")
class TradeSchemaInitializerShardTest {

    /** 与生产装配同规格：2 库 × 2 表 = 4 片（见 TradeOrderConfiguration#SHARD_SPEC）。 */
    private static final OrderNoGenerator.ShardSpec SPEC = new OrderNoGenerator.ShardSpec(2, 2);

    private static final String SCHEMA = "tradehub";

    @Test
    @DisplayName("不分片时订单表只有一张，且名字就是 trade_order")
    void plainModeHasSingleOrderTable() {
        assertThat(TradeSchemaInitializer.orderTableNames(null))
                .containsExactly(TradeSchemaInitializer.TABLE_ORDER);
    }

    @Test
    @DisplayName("分片时按规格推导出四张表，命名与 ShardSpec#locate 一致")
    void shardedModeDerivesFourTables() {
        // 期望值刻意**手写**（而不是在测试里再调一次 locate）：
        // 这份测试的意义就是"独立地"确认推导结果长什么样。
        // 如果两边都调 locate，那它只能证明 locate 等于自己。
        assertThat(TradeSchemaInitializer.orderTableNames(SPEC))
                .as("基因 0/1/2/3 → (库0,表0) (库0,表1) (库1,表0) (库1,表1)")
                .containsExactly("trade_order_0_0", "trade_order_0_1",
                        "trade_order_1_0", "trade_order_1_1");
    }

    @Test
    @DisplayName("每张分表都有自己的建表语句与索引，且索引名互不相同")
    void everyShardHasItsOwnTableAndIndex() {
        String[] ddl = TradeSchemaInitializer.ddl(SCHEMA, SPEC);
        String all = String.join("\n", ddl);

        for (String table : TradeSchemaInitializer.orderTableNames(SPEC)) {
            assertThat(all).as("%s 的建表语句", table)
                    .contains("CREATE TABLE IF NOT EXISTS " + SCHEMA + "." + table + " (");
            assertThat(all).as("%s 的 created_at 索引", table)
                    .contains("CREATE INDEX IF NOT EXISTS ix_" + table + "_created_at ON "
                            + SCHEMA + "." + table + " (created_at)");
        }

        // 索引名在 PG 里是 schema 内唯一的：四张分表若共用一个索引名，
        // 第二张表建索引时会报重名失败 —— 而那条报错长得像环境问题。
        List<String> indexNames = Arrays.stream(ddl)
                .filter(sql -> sql.startsWith("CREATE INDEX IF NOT EXISTS ix_trade_order"))
                .map(sql -> sql.substring("CREATE INDEX IF NOT EXISTS ".length(),
                        sql.indexOf(" ON ")))
                .collect(Collectors.toList());
        assertThat(indexNames).doesNotHaveDuplicates().hasSize(SPEC.shardCount());
    }

    @Test
    @DisplayName("分片只影响订单表：其余语句与不分片模式逐字节相同")
    void shardingTouchesOnlyTheOrderTable() {
        String[] plain = TradeSchemaInitializer.ddl(SCHEMA);
        String[] sharded = TradeSchemaInitializer.ddl(SCHEMA, SPEC);

        assertThat(nonOrderStatements(sharded))
                .as("拆订单表不该改动任何其它表的 DDL —— 一旦蔓延过去，"
                        + "订单与库存就会落在不同的物理库上，本地消息表的原子性随之消失")
                .isEqualTo(nonOrderStatements(plain));
    }

    @Test
    @DisplayName("两种模式的语句数都对得上，且全部带 IF NOT EXISTS")
    void statementCountsAndIdempotence() {
        String[] plain = TradeSchemaInitializer.ddl(SCHEMA);
        String[] sharded = TradeSchemaInitializer.ddl(SCHEMA, SPEC);

        // 不分片：1 schema + 订单表 2 + 其余 10 = 13
        assertThat(plain).hasSize(13);
        // 分片：1 schema + 订单表 4×2 + 其余 10 = 19
        assertThat(sharded).hasSize(19);

        // 幂等是"每次启动都跑一遍"这个部署形态的前提。新增一条漏了保护子句的语句，
        // 症状是"第二次启动才崩"，而那时通常是发布当晚。
        for (String sql : sharded) {
            assertThat(sql).as("语句必须幂等：%s", sql.length() > 60 ? sql.substring(0, 60) + "…" : sql)
                    .matches("(?s).*IF NOT EXISTS.*");
        }
    }

    @Test
    @DisplayName("规格变更（2×2 → 2×4）时表名与语句数自动跟着变，没有第二处要改")
    void biggerSpecExpandsAutomatically() {
        OrderNoGenerator.ShardSpec spec = new OrderNoGenerator.ShardSpec(2, 4);
        assertThat(TradeSchemaInitializer.orderTableNames(spec))
                .containsExactly("trade_order_0_0", "trade_order_0_1", "trade_order_0_2", "trade_order_0_3",
                        "trade_order_1_0", "trade_order_1_1", "trade_order_1_2", "trade_order_1_3");
        // 1 + 8×2 + 10 = 27
        assertThat(TradeSchemaInitializer.ddl(SCHEMA, spec)).hasSize(27);
    }

    /** 剔掉订单表与订单索引那几条语句，用来做"其余表逐字节相同"的对比。 */
    private static List<String> nonOrderStatements(String[] ddl) {
        return Arrays.stream(ddl)
                .filter(sql -> !sql.contains(TradeSchemaInitializer.TABLE_ORDER + "_")
                        && !sql.contains("." + TradeSchemaInitializer.TABLE_ORDER + " "))
                .collect(Collectors.toList());
    }

    // ------------------------------------------------------------------
    // 真分库形态（#25-10）：建表被拆到两个物理库上
    // ------------------------------------------------------------------

    @Test
    @DisplayName("真分库：两个库的建表语句并起来，恰好等于单库形态的全部语句 —— 不多一张、不少一张")
    void perShardDdlPartitionsTheWholeSchema() {
        List<String> whole = withoutNamespace(TradeSchemaInitializer.ddl(SCHEMA, SPEC));
        List<String> union = new ArrayList<>();
        for (int lib = 0; lib < SPEC.dataSourceCount(); lib++) {
            union.addAll(withoutNamespace(
                    TradeSchemaInitializer.ddlForShard(SCHEMA, SPEC, SqlDialect.POSTGRES, lib)));
        }

        assertThat(union)
                .as("拆库时漏建一张表的症状是**运行期某次写库报「表不存在」**，"
                        + "而那时距离改这段代码已经很远。这条等式是唯一能在离线拦住它的东西")
                .containsExactlyInAnyOrderElementsOf(whole);
    }

    @Test
    @DisplayName("真分库：每个库各自建自己的命名空间（否则第二个库里一条语句都执行不了）")
    void everyShardDatabaseCreatesItsOwnNamespace() {
        for (int lib = 0; lib < SPEC.dataSourceCount(); lib++) {
            String[] ddl = TradeSchemaInitializer.ddlForShard(SCHEMA, SPEC, SqlDialect.POSTGRES, lib);
            assertThat(ddl[0])
                    .as("库下标 %d 的第一条语句必须是建库", lib)
                    .isEqualTo("CREATE SCHEMA IF NOT EXISTS " + SCHEMA);
        }
    }

    @Test
    @DisplayName("真分库：规则之外的表只建在库下标 0 上 —— 库下标 1 上的影子表比少一张表更危险")
    void nonShardedTablesLiveOnlyInThePrimaryShardDatabase() {
        List<String> primary = Arrays.asList(
                TradeSchemaInitializer.ddlForShard(SCHEMA, SPEC, SqlDialect.POSTGRES, 0));
        List<String> secondary = Arrays.asList(
                TradeSchemaInitializer.ddlForShard(SCHEMA, SPEC, SqlDialect.POSTGRES, 1));

        // 库下标 1 上只有它自己的那两张分表（加上建库那一条）。
        assertThat(secondary).hasSize(1 + SPEC.tableCountPerDataSource() * 2);
        assertThat(secondary).allMatch(sql ->
                sql.startsWith("CREATE SCHEMA") || sql.contains("trade_order_1_"));

        // 库下标 0 上不该出现库下标 1 的分表 —— 那两张由第二个数据源建。
        assertThat(primary).noneMatch(sql -> sql.contains("trade_order_1_"));

        // 规则之外的表必须逐张出现在主库、且一张都不出现在第二个库。
        for (String table : TradeSchemaInitializer.NON_SHARDED_TABLES) {
            assertThat(primary).as("主库应当有 %s", table)
                    .anyMatch(sql -> sql.contains("." + table + " ("));
            assertThat(secondary).as("第二个库不该有 %s —— 那是一份永远没人读写的影子表，"
                            + "而它比「少一张表」更危险：有人从库侧点名查时会读到它，且看不出它是影子",
                    table)
                    .noneMatch(sql -> sql.contains("." + table + " ("));
        }
    }

    @Test
    @DisplayName("真分库：库下标越界要显式报错，而不是返回一句都建不出来的空清单")
    void shardIndexOutOfRangeFailsLoudly() {
        assertThat(org.assertj.core.api.Assertions.catchThrowable(() ->
                TradeSchemaInitializer.ddlForShard(SCHEMA, SPEC, SqlDialect.POSTGRES, 2)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("越界");
        assertThat(org.assertj.core.api.Assertions.catchThrowable(() ->
                TradeSchemaInitializer.ddlForShard(SCHEMA, null, SqlDialect.POSTGRES, 0)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /** 去掉"建库"那一条，让"两个库的并集 vs 单库"可以直接比较。 */
    private static List<String> withoutNamespace(String[] ddl) {
        return Arrays.stream(ddl)
                .filter(sql -> !sql.startsWith("CREATE SCHEMA"))
                .collect(Collectors.toList());
    }
}
