package com.tradehub.app.storage.jdbc;

import com.tradehub.domain.order.OrderNoGenerator;
import org.apache.shardingsphere.infra.config.rule.RuleConfiguration;
import org.apache.shardingsphere.sharding.api.config.ShardingRuleConfiguration;
import org.apache.shardingsphere.sharding.api.config.rule.ShardingTableRuleConfiguration;
import org.apache.shardingsphere.single.config.SingleRuleConfiguration;
import org.apache.shardingsphere.transaction.config.TransactionRuleConfiguration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 分片装配交给 ShardingSphere 的<b>规则清单</b>的守卫（#25-7，2026-09-29）。
 *
 * <h2>它为什么值得单独一个类</h2>
 * 它<b>不需要数据库</b>：断言的对象是
 * {@code ShardingDataSourceConfiguration.rules(...)} 产出的那两个规则对象，
 * 离线的机器上也能跑。
 *
 * <p>它盯的是一个"只在真起进程时才现形、且报错方向是错的"的坑：
 * ShardingSphere <b>只给被规则提到的表装载元数据</b>。分片规则提到 {@code trade_order}，
 * 于是逻辑表进的去；而 {@code sku_stock} 这类规则之外的表达不到，
 * binder 的存在性检查就判它"不存在"，第一条 DML 报
 * {@code TableNotFoundException}（建表日志却写着 19 条语句全部成功）。
 *
 * <h2>四条断言各自守的东西</h2>
 * <ul>
 *   <li><b>两条规则都在</b> —— 只有分片规则时，规则外的表全部不可见。</li>
 *   <li><b>单表清单逐张覆盖</b> —— 漏一张，那张表在生产上就静默不可见。
 *       这条断言是与 {@link TradeSchemaInitializer#NON_SHARDED_TABLES}
 *       对同一份清单的两种读法（"我声明了哪些" vs "我建了哪些"），
 *       而集成测试还会从真库里<b>枚举实际的表</b>再查一遍，两边合起来才闭合。</li>
 *   <li><b>清单不为空</b> —— 钉住一个反直觉的实测事实：
 *       {@code new SingleRuleConfiguration()} 的空清单语义是"<b>零张</b>单表"，
 *       不是"所有表都是单表"。</li>
 *   <li><b>分片规则不越界</b> —— 它只该声明逻辑表与它的实际数据节点；
 *       把 6 张单表也塞进分片规则会让它们被当成逻辑表参与路由。</li>
 * </ul>
 */
@DisplayName("分片规则清单守卫（#25-7）")
class ShardingRulesGuardTest {

    /** 与生产装配同规格（见 TradeOrderConfiguration#SHARD_SPEC）。 */
    private static final OrderNoGenerator.ShardSpec SPEC = new OrderNoGenerator.ShardSpec(2, 2);

    @Test
    @DisplayName("清单里必须同时有分片规则与单表规则 —— 少任何一条都会让一类表静默不可见")
    void rulesContainBothShardingAndSingleTable() {
        List<RuleConfiguration> rules = ShardingDataSourceConfiguration.rules(SPEC);

        assertThat(rules).as("两条规则缺一不可：只有分片规则时规则外的表不可见，"
                + "只有单表规则时订单表根本不路由").hasSize(2);
        assertThat(rules.get(0)).isInstanceOf(ShardingRuleConfiguration.class);
        assertThat(rules.get(1)).isInstanceOf(SingleRuleConfiguration.class);
    }

    @Test
    @DisplayName("单表清单逐张覆盖规则之外的表 —— 漏一张，那张表在生产上就会报「表不存在」")
    void singleTablesCoverEveryNonShardedTable() {
        SingleRuleConfiguration single = ShardingDataSourceConfiguration.singleTableRule();

        assertThat(single.getTables())
                .as("单表的数据节点必须写成 <数据源名>.<表名>；裸表名会被 ShardingSphere 以 "
                        + "InvalidDataNodeFormatException 拒掉（实测）")
                .containsExactlyElementsOf(expectedDataNodes("ds"));
    }

    @Test
    @DisplayName("单表清单不能为空 —— 空清单的语义是「零张单表」，不是「全部表」")
    void singleTableListIsNotEmpty() {
        assertThat(TradeSchemaInitializer.NON_SHARDED_TABLES)
                .as("这条断言看起来像废话，但它钉的是一个实测出来的反直觉语义："
                        + "只加 new SingleRuleConfiguration()（空清单）时，规则外的表依然不可见")
                .isNotEmpty();
        assertThat(ShardingDataSourceConfiguration.singleTableRule().getTables()).isNotEmpty();
    }

    @Test
    @DisplayName("分片规则只声明逻辑表 trade_order 与它的数据节点，不去碰那 6 张单表")
    void shardingRuleOnlyDeclaresTheLogicTable() {
        ShardingRuleConfiguration sharding = (ShardingRuleConfiguration)
                ShardingDataSourceConfiguration.rules(SPEC).get(0);

        assertThat(sharding.getTables()).hasSize(1);
        ShardingTableRuleConfiguration tableRule = sharding.getTables().iterator().next();
        assertThat(tableRule.getLogicTable()).isEqualTo(TradeSchemaInitializer.TABLE_ORDER);
        assertThat(tableRule.getActualDataNodes()).isEqualTo("ds.trade_order_${0..1}_${0..1}");
    }

    /** 声明时应当出现的单表数据节点清单（从唯一的表名清单推导，不在这里手抄表名）。 */
    private static List<String> expectedDataNodes(String primaryDataSource) {
        List<String> dataNodes = new ArrayList<>();
        for (String table : TradeSchemaInitializer.NON_SHARDED_TABLES) {
            dataNodes.add(primaryDataSource + "." + table);
        }
        return dataNodes;
    }

    // ------------------------------------------------------------------
    // 库名与表名前缀的关系（#25-9，2026-09-30 容器里踩到后补的守卫）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("MySQL：SQL 里的表名前缀必须等于连接的库名 —— 不一致要在启动期用一句人话说出来")
    void mysqlRequiresSchemaToMatchCatalog() {
        // 对上了：不抛
        SqlDialect.MYSQL.checkShardingSchema("tradehub", "tradehub");

        // 大小写不同也算对上（MySQL 的库名比较本身不区分大小写）
        SqlDialect.MYSQL.checkShardingSchema("TradeHub", "tradehub");

        // 不一致：必须抛，且消息里要同时出现两个值 —— 排查时最需要的就是这两个值
        assertThatThrownBy(() -> SqlDialect.MYSQL.checkShardingSchema("tradehub", "agenthub"))
                .as("这不是「多写一条校验」，而是把一条 message 为 null 的 "
                        + "UnknownDatabaseException 换成能读的报错："
                        + "不开分片时前缀错了 MySQL 自己会说 Unknown database 'tradehub'，"
                        + "开了分片之后 ShardingSphere 先拦下来、报的却是一句空消息")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("tradehub")
                .hasMessageContaining("agenthub");
    }

    @Test
    @DisplayName("PostgreSQL：表名前缀是 schema、不是库名 —— 两者不同是合法形态，不得报错")
    void postgresAcceptsschemaDifferentFromCatalog() {
        // 这正是本工程 PG 侧的历史形态：库 agenthub + schema tradehub。
        // 若这里加上"必须相等"的校验，那个完全合法的部署会被判成配置错误。
        SqlDialect.POSTGRES.checkShardingSchema("tradehub", "agenthub");
        SqlDialect.POSTGRES.checkShardingSchema("tradehub_shard_it", "tradehub_shard_it_db");
    }

    // ------------------------------------------------------------------
    // 真分库（#25-10）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("数据源命名规则：1 个沿用历史名 ds，多个统一编号 ds0/ds1 —— 库分片表达式只能拼名字")
    void dataSourceNamesFollowTheNamingRule() {
        assertThat(ShardingDataSourceConfiguration.dataSourceNames(1))
                .as("单库这个名字被已归档的装配日志钉着（actual-data-nodes = ds.trade_order_…），"
                        + "为了一次纯命名的整齐去改它 = 让「关掉新功能时行为逐字节不变」破一次例")
                .containsExactly("ds");
        assertThat(ShardingDataSourceConfiguration.dataSourceNames(2)).containsExactly("ds0", "ds1");
        assertThat(ShardingDataSourceConfiguration.dataSourceNames(3))
                .containsExactly("ds0", "ds1", "ds2");
    }

    @Test
    @DisplayName("真分库：库分片策略必须在，且库维度与表维度用的是同一句算术（都来自 ShardSpec#locate）")
    void crossDatabaseRulesDeclareDatabaseStrategy() {
        List<String> names = ShardingDataSourceConfiguration.dataSourceNames(2);
        List<RuleConfiguration> rules = ShardingDataSourceConfiguration.rules(SPEC, names);

        ShardingRuleConfiguration sharding = (ShardingRuleConfiguration) rules.get(0);
        ShardingTableRuleConfiguration tableRule = sharding.getTables().iterator().next();
        assertThat(tableRule.getActualDataNodes())
                .as("⚠️ 这条断言**改过一次**（#25-14）：它原来钉的是 "
                        + "`ds${0..1}.trade_order_${0..1}_${0..1}`，而那是个笛卡尔积 —— "
                        + "展开出 8 个节点，其中 ds0.trade_order_1_* 与 ds1.trade_order_0_* "
                        + "在本形态下**物理上不存在**（库下标 1 的表只在第二个实例上）。"
                        + "它的 `as` 里当年甚至写着「两者不一致时症状是有一半数据节点根本不存在」—— "
                        + "却把「写成区间」当成结论。真库把结论推翻了：不带分片键的读会走**所有**"
                        + "声明节点，于是对账去 ds0 要 trade_order_1_0 并报「表不存在」。"
                        + "现在钉的是真实布局：每个基因恰好一个 (数据源, 表名) 对")
                .isEqualTo("ds0.trade_order_0_0,ds0.trade_order_0_1,"
                        + "ds1.trade_order_1_0,ds1.trade_order_1_1");
        assertThat(tableRule.getDatabaseShardingStrategy())
                .as("缺了它的症状是查询期报「找不到库分片策略」，而不是静默路由到 ds0 —— "
                        + "但这仍然是一条要到查询才现形的错")
                .isNotNull();

        assertThat(sharding.getShardingAlgorithms())
                .containsKeys("order-gene-inline", "order-gene-db-inline");
        // 两个表达式里的**库下标**必须是同一句算术，否则会出现"表名说 1 号库、数据源说 0 号库"，
        // 而 ShardingSphere 会拿这个组合去匹配 actual-data-nodes、匹配不到，
        // 报一句完全指不出原因的话。
        assertThat(sharding.getShardingAlgorithms().get("order-gene-db-inline")
                .getProps().getProperty("algorithm-expression"))
                .isEqualTo("ds$->{Math.floorDiv(Integer.parseInt(order_id.substring(17,19)), 2)}");
        assertThat(sharding.getShardingAlgorithms().get("order-gene-inline")
                .getProps().getProperty("algorithm-expression"))
                .isEqualTo("trade_order_$->{Math.floorDiv(Integer.parseInt(order_id.substring(17,19)), 2)}"
                        + "_$->{Integer.parseInt(order_id.substring(17,19)) % 2}");
    }

    /**
     * ★ #25-14 新增：把"声明里不许出现物理上不存在的组合"这条不变量钉住。
     *
     * <h2>为什么它值得单列一条（而不是靠上面那条字符串断言）</h2>
     * 上面那条断言钉的是<b>这一次的具体字符串</b>；这一条钉的是<b>原理</b>——
     * 表名里的库下标必须等于它所在的数据源编号。两者缺一不可：
     * 只有字符串断言时，换个一眼看不出的写法（比如把两段区间换成别的区间组合）
     * 仍然能蒙过去；只有原理断言时，改动逃得过人眼。
     *
     * <p>这条不变量值钱的地方在于它是<b>离线</b>的：那条缺陷只有在真分库 + 不带分片键的查询上
     * 才现形（需要两台真 MySQL），而它守的是一个纯配置事实 —— 所以它必须在不需要数据库的
     * 测试里被拦住。
     */
    @Test
    @DisplayName("★ 真分库：表名里的库下标必须等于它所在的数据源编号 —— 不许声明不存在的组合（#25-14）")
    void crossDatabaseDataNodesMatchThePhysicalLayout() {
        ShardingRuleConfiguration sharding = (ShardingRuleConfiguration) ShardingDataSourceConfiguration
                .rules(SPEC, ShardingDataSourceConfiguration.dataSourceNames(2)).get(0);
        ShardingTableRuleConfiguration tableRule = sharding.getTables().iterator().next();

        List<String> nodes = List.of(tableRule.getActualDataNodes().split(","));
        assertThat(nodes)
                .as("节点数必须等于分片数：不带分片键的查询会碰**每一个**声明过的节点，"
                        + "多一个就是一次「表不存在」")
                .hasSize(SPEC.shardCount());

        for (String node : nodes) {
            String[] parts = node.split("\\.");
            assertThat(parts).as("节点必须写成 <数据源名>.<表名>：%s", node).hasSize(2);
            String[] nameParts = parts[1].split("_");
            assertThat(nameParts).as("表名必须是 %s_<库下标>_<表下标>：%s",
                    TradeSchemaInitializer.TABLE_ORDER, node).hasSize(4);
            assertThat(parts[0])
                    .as("★ 表 %s 的库下标是 %s，它就只能声明在 ds%s 上。"
                            + "声明在别的数据源上的后果不是报错，而是「不带分片键的查询去问一张不存在的表」——"
                            + "#25-14 真库实测报的是 Table 'tradehub_shard_it3.trade_order_1_0' doesn't exist",
                            parts[1], nameParts[2], nameParts[2])
                    .isEqualTo("ds" + nameParts[2]);
            assertThat(Integer.parseInt(nameParts[3]))
                    .as("表下标必须在 [0, %d) 内", SPEC.tableCountPerDataSource())
                    .isBetween(0, SPEC.tableCountPerDataSource() - 1);
        }
    }

    @Test
    @DisplayName("真分库：规则之外的表仍声明在**主库**上 —— 单表规则一张表只能有一个数据节点")
    void singleTablesStayOnThePrimaryDataSourceInCrossDatabaseMode() {
        SingleRuleConfiguration single = (SingleRuleConfiguration) ShardingDataSourceConfiguration
                .rules(SPEC, ShardingDataSourceConfiguration.dataSourceNames(2)).get(1);

        assertThat(single.getTables())
                .as("这些表没有被分片规则提到，在 ShardingSphere 眼里各是一张「单表」，"
                        + "而单表只能落在一个数据源上 —— 与建表那边（ddlForShard 只在库下标 0 上建它们）"
                        + "必须是同一条事实，否则声明在 ds0、建在别处的症状是启动建表全成功、"
                        + "第一次 DML 报「表不存在」")
                .containsExactlyElementsOf(expectedDataNodes("ds0"));
    }

    @Test
    @DisplayName("分表不分库的形态一行没变：没有库分片策略、数据节点仍是 ds.…")
    void singleDataSourceShapeIsUnchanged() {
        ShardingRuleConfiguration sharding = (ShardingRuleConfiguration)
                ShardingDataSourceConfiguration.rules(SPEC).get(0);
        ShardingTableRuleConfiguration tableRule = sharding.getTables().iterator().next();

        assertThat(tableRule.getActualDataNodes()).isEqualTo("ds.trade_order_${0..1}_${0..1}");
        assertThat(tableRule.getDatabaseShardingStrategy())
                .as("单库时不注册它是**刻意的**：配上也只能是一个恒等于 ds 的常量表达式，"
                        + "而它的存在会让「这个部署到底分不分库」变成一件要读表达式才知道的事")
                .isNull();
        assertThat(sharding.getShardingAlgorithms()).containsOnlyKeys("order-gene-inline");
    }

    @Test
    @DisplayName("真分库形态的规则清单也恰好两条 —— 分片规则 + 单表规则")
    void crossDatabaseRulesAlsoContainBothRules() {
        List<RuleConfiguration> rules = ShardingDataSourceConfiguration
                .rules(SPEC, ShardingDataSourceConfiguration.dataSourceNames(2));
        assertThat(rules).hasSize(2);
        assertThat(rules.get(0)).isInstanceOf(ShardingRuleConfiguration.class);
        assertThat(rules.get(1)).isInstanceOf(SingleRuleConfiguration.class);
    }

    // ------------------------------------------------------------------
    // XA 分布式事务（#25-16）
    // ------------------------------------------------------------------

    /**
     * ★ 关掉 XA 时，规则清单必须与 #25-14 形态<b>逐字相同</b>。
     *
     * <h2>它守的是"关掉一个功能必须回到引入它之前"这条纪律</h2>
     * 这条断言<b>不需要数据库</b>，而它要守的却是一件只有在真分库上才有意义的事：
     * 本轮给装配加了第三条规则（XA 事务规则）之后，"不启用 XA"的部署必须仍然拿到
     * <b>恰好两条</b>规则 —— 多一条空的事务规则都会让 ShardingSphere 的事务管理器
     * 从 LOCAL 变成别的什么，而那正是 #25-10 已经量过、文档里已经写死的那套行为。
     *
     * <p>把它写成离线断言的理由与 #25-14 那条不变量同源：真库测试能证明"XA 开的时候对"，
     * 但它<b>不能</b>证明"XA 关的时候一点没变"—— 那需要两台真 MySQL 才跑得起来，
     * 而它其实是一个纯配置事实。
     */
    @Test
    @DisplayName("★ 不开 XA 时规则清单与 #25-14 形态逐字相同（恰好两条，没有事务规则）")
    void withoutXaTheRulesAreByteIdenticalToThePreviousShape() {
        List<RuleConfiguration> withFlagOff = ShardingDataSourceConfiguration
                .rules(SPEC, ShardingDataSourceConfiguration.dataSourceNames(2), false);
        List<RuleConfiguration> legacyOverload = ShardingDataSourceConfiguration
                .rules(SPEC, ShardingDataSourceConfiguration.dataSourceNames(2));

        assertThat(withFlagOff)
                .as("★ 「关掉 XA 得到的必须是引入 XA 之前的那份东西」—— 多一条事务规则就会"
                        + "把事务管理器从 LOCAL 换成别的，而那套行为是 #25-10 已经实测并写进文档的")
                .hasSize(2);
        assertThat(withFlagOff.get(0)).isInstanceOf(ShardingRuleConfiguration.class);
        assertThat(withFlagOff.get(1)).isInstanceOf(SingleRuleConfiguration.class);
        assertThat(legacyOverload)
                .as("两参重载（既有装配与既有测试走的路径）必须等价于「不开 XA」")
                .hasSize(2);

        // 分片规则本身也必须逐字没变 —— 否则"XA 只是多一层协调者"这句话就不成立
        ShardingTableRuleConfiguration viaFlagOff = ((ShardingRuleConfiguration) withFlagOff.get(0))
                .getTables().iterator().next();
        ShardingTableRuleConfiguration viaLegacy = ((ShardingRuleConfiguration) legacyOverload.get(0))
                .getTables().iterator().next();
        assertThat(viaFlagOff.getActualDataNodes()).isEqualTo(viaLegacy.getActualDataNodes());
        assertThat(viaFlagOff.getTableShardingStrategy()).isNotNull();
        assertThat(viaFlagOff.getDatabaseShardingStrategy()).isNotNull();
    }

    /**
     * ★ 开 XA 时：多出来的那一条必须是"默认类型 XA、provider 是 Atomikos"。
     *
     * <h2>为什么 provider 写成字符串也要守</h2>
     * {@code "Atomikos"} 这个字面量与
     * {@code AtomikosTransactionManagerProvider#getType()} 逐字对应（{@code javap -p -c}
     * 的 {@code ldc "Atomikos"}）。写错它<b>不会</b>静默退化成 LOCAL ——
     * 启动期会抛"找不到事务管理器 provider"。但那是一条只会在真跑时才出现的失败，
     * 而"少了一个字母"这种事完全可以在离线测试里拦住。
     */
    @Test
    @DisplayName("★ 开 XA 时多出的第三条规则必须是 XA + Atomikos（拼错 provider 不该等到真跑才发现）")
    void xaRuleDeclaresXaTypeAndTheAtomikosProvider() {
        List<RuleConfiguration> rules = ShardingDataSourceConfiguration
                .rules(SPEC, ShardingDataSourceConfiguration.dataSourceNames(2), true);

        assertThat(rules).as("开 XA 只多一条规则，前两条一个都不许变").hasSize(3);
        assertThat(rules.get(0)).isInstanceOf(ShardingRuleConfiguration.class);
        assertThat(rules.get(1)).isInstanceOf(SingleRuleConfiguration.class);
        assertThat(rules.get(2)).isInstanceOf(TransactionRuleConfiguration.class);

        TransactionRuleConfiguration transaction = (TransactionRuleConfiguration) rules.get(2);
        assertThat(transaction.getDefaultType())
                .as("类型只能是 XA（BASE 那条路需要一个 Seata Server，本机没有、也不为一次实验起）")
                .isEqualTo("XA");
        assertThat(transaction.getProviderType())
                .as("★ 必须逐字等于 AtomikosTransactionManagerProvider#getType() 的返回值。"
                        + "写错的症状是启动期「找不到事务管理器 provider」——"
                        + "而报错不会告诉你少了一个字母")
                .isEqualTo("Atomikos");

        // ★ 前两条必须与「不开 XA」时逐字相同：XA 是**额外一层协调者**，不是对路由的改动。
        //   这条断言让「XA 改变了路由」这种猜测在离线上就不可能成立。
        List<RuleConfiguration> without = ShardingDataSourceConfiguration
                .rules(SPEC, ShardingDataSourceConfiguration.dataSourceNames(2), false);
        assertThat(((ShardingRuleConfiguration) rules.get(0)).getTables().iterator().next()
                .getActualDataNodes())
                .as("★ 开了 XA，数据节点一个字都不该变 —— 否则就不是「加了协调者」而是「改了路由」，"
                        + "那会让本轮结论（残骸是被 XA 消掉的）失去归因")
                .isEqualTo(((ShardingRuleConfiguration) without.get(0)).getTables().iterator().next()
                        .getActualDataNodes());
        assertThat(((SingleRuleConfiguration) rules.get(1)).getTables())
                .isEqualTo(((SingleRuleConfiguration) without.get(1)).getTables());
    }
}
