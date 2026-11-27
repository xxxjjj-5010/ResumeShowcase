package com.tradehub.app.storage.jdbc;

import com.tradehub.app.config.TradeShardingProperties;
import com.tradehub.app.config.TradeStorageProperties;
import com.tradehub.domain.order.OrderNoGenerator;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.apache.shardingsphere.driver.api.ShardingSphereDataSourceFactory;
import org.apache.shardingsphere.infra.algorithm.core.config.AlgorithmConfiguration;
import org.apache.shardingsphere.infra.config.mode.ModeConfiguration;
import org.apache.shardingsphere.infra.config.rule.RuleConfiguration;
import org.apache.shardingsphere.sharding.api.config.ShardingRuleConfiguration;
import org.apache.shardingsphere.sharding.api.config.rule.ShardingTableRuleConfiguration;
import org.apache.shardingsphere.sharding.api.config.strategy.sharding.StandardShardingStrategyConfiguration;
import org.apache.shardingsphere.single.config.SingleRuleConfiguration;
import org.apache.shardingsphere.mode.repository.standalone.StandalonePersistRepositoryConfiguration;
import org.apache.shardingsphere.transaction.api.TransactionType;
import org.apache.shardingsphere.transaction.config.TransactionRuleConfiguration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * 订单表分片装配（#25-7）：把 {@code tradehub.sharding.enabled=true} 变成
 * "一个逻辑表 {@code trade_order}，落在 {@code ShardSpec} 规定的那几张物理分表上"。
 *
 * <h2>分片键为什么是 {@code order_id} 而不是 {@code user_id}</h2>
 * 这是本工程订单号设计的<b>收口</b>，不是随手选的列。
 *
 * <p>{@link OrderNoGenerator} 里那 2 位"分片基因"就是 {@code floorMod(userId.hashCode(), shardCount)}，
 * 而它被<b>写进了订单号本身</b>。于是"按订单号查订单"这件事只看订单号就能定位到唯一分片 ——
 * 这正是基因法存在的全部意义（见该类的类注释："查询退化成一次主键点查"）。
 *
 * <p>反过来说：<b>如果这里拿 {@code user_id} 当分片键，订单号里那两个基因位就白写了</b> ——
 * {@link JdbcOrderRepository} 的三条核心语句（{@code find} / {@code compareAndSetStatus} /
 * {@code exists}）条件里都只有 {@code order_id}，没有 {@code user_id}，
 * 于是一次按订单号查询会被广播到全部 4 张分表再归并。基因法的成本（分片数不能变）
 * 就白付了。
 *
 * <h2>路由规则与基因必须由同一份规格推导</h2>
 * 分片表达式直接从 {@link OrderNoGenerator.ShardSpec} 生成：
 * <pre>
 *   gene       = floorMod(userId.hashCode(), shardCount)     ← 写进订单号第 18~19 位
 *   库下标     = gene / tableCountPerDataSource              ← 与 ShardSpec#locate 逐字一致
 *   表下标     = gene % tableCountPerDataSource              ← 同上
 * </pre>
 * 这两行算法与 {@link OrderNoGenerator.ShardSpec#locate} 是<b>同一件事的两种表达</b>。
 * 正因为如此，这里<b>不</b>提供"分几个库/几张表"的配置项：
 * 规格只能有一个出处，多一个就多一次漂移的机会，而漂移的后果是订单被静默写进错误的分片
 * （写入不报错、按订单号也查得回来 —— 路由用的是同一份错规则；只有业务侧的查询会莫名其妙地丢数据）。
 *
 * <h2>两种形态：分表不分库（默认），以及真分库（#25-10 起的显式 opt-in）</h2>
 * 分片把订单表拆开之后，"下单"这个事务要同时写订单表与库存表（{@code sku_stock}，
 * 它是 SKU 维度、按 {@code sku_id} 分片，与订单不是同一把键）。
 *
 * <p><b>默认形态（{@code tradehub.sharding.second-url} 不给）</b>：
 * 把全部 {@code ShardSpec} 分片映射到<b>同一个物理数据源</b>的不同表名上
 * （{@code trade_order_<库下标>_<表下标>}）。库下标仍然出现在表名里，
 * 于是"下一步扩到真分库"只需要把这些表按库下标搬到第二个数据源上 ——
 * 表名、基因、路由规则一个都不用改。这正是本文件从 #25-7 起就在注释里承诺的那一步。
 *
 * <p><b>真分库形态（给了 {@code second-url}）</b>：
 * 库下标 1 的那两张分表被路由到一个<b>独立的物理数据源</b>上，库下标第一次真的是一个库。
 * 代价是明确的、而且不在路由层：
 * <pre>
 *   BEGIN  ← JdbcUnitOfWork 拿到的是一条**逻辑**连接
 *     UPDATE sku_stock ...          → 真正落到 ds0 的一条物理连接
 *     INSERT INTO trade_order_1_0 … → 真正落到 ds1 的**另一条**物理连接
 *   COMMIT ← 逻辑提交 = 两条物理连接各自提交
 * </pre>
 * 于是一次 {@code inTransaction} 变成<b>两次相互独立的服务端提交</b>，
 * 本地消息表（本项目事务消息的核心机制）赖以成立的原子性随之失效 ——
 * 它不再靠"要么三样都在、要么三样都不在"做到，而是靠"通常都成功"碰巧做到。
 * 具体退化到什么形状、在什么条件下留残骸，全部实测在
 * {@code order-sharding-report.md} 与 {@code infra/README.md} 第十一节，这里不写推测。
 *
 * <p>为什么它必须是 opt-in 而不是默认：一个"会因为环境里多出一个配置项而静默改变
 * 事务语义"的开关，是本工程最不想要的东西。开关的名字与位置也要能被一眼找到，
 * 所以它住在 {@code tradehub.sharding} 下，而不是藏在 URLs 列表里。
 *
 * <h2>★ 规则之外的表必须显式声明为"单表"（2026-09-29 真起进程才现形）</h2>
 * 这是本类代价最大的一条约束，也是它背后的排障过程值得完整留下的一条。
 *
 * <h3>症状</h3>
 * 打开分片后应用启动失败，第一条 DML 报
 * <pre>
 *   TableNotFoundException: Table or view 'sku_stock' does not exist.
 * </pre>
 * 而<b>建表日志就在上面几行、19 条语句全部成功</b> —— 表确实都在库里。
 * 集成测试的 4 条用例全绿（它们只碰逻辑表 {@code trade_order}），
 * 也就是说这个坑<b>测不到</b>：逻辑表是分片规则<b>直接注册</b>进元数据的，
 * 所以哪怕其余表一张都没进元数据，那 4 条也照样过。
 *
 * <h3>真实根因（逐层证伪后得到）</h3>
 * 第一轮把它误判成"schema 必须是 {@code public}"：因为 ShardingSphere 装载元数据时
 * 确实会去问 PG 方言的默认 schema（{@code PostgreSQLDatabaseMetaData#getDefaultSchema()}
 * 返回 {@code Optional.of("public")}）。<b>这个判断是错的</b>，实测把它推翻了：
 * 在专用 schema（{@code probe_schema}）上建好表、连接池不设 search_path，
 * 分片路由与规则外表查询都正常（见报告里的探针记录）。
 *
 * <p>真正的原因是：<b>ShardingSphere 只给"被规则提到的表"装载元数据。</b>
 * {@code GenericSchemaBuilder#build} 的表名白名单来自
 * {@code getAllTableNames(rules)} —— 各规则的 {@code TableMapperRuleAttribute} 之并集，
 * 对只有分片规则的情形就是 {@code trade_order} 及其实际数据节点。
 * 白名单里没有的表，元数据里就没有；而 binder 的存在性检查
 * （{@code ShardingSphereSchema#containsTable}）会因此判"表不存在"。
 *
 * <h3>修法：补一条"单表"规则</h3>
 * {@link #singleTableRule(String)} 把 {@link TradeSchemaInitializer#NON_SHARDED_TABLES} 逐张声明为单表。
 * 两个实测细节都写在那里（数据节点必须是 {@code <数据源名>.<表名>}；空清单等于零张单表，
 * 而不是"全部表"—— {@code new SingleRuleConfiguration()} 什么也没解决）。
 *
 * <p>真分库之后这条规则多一层含义：单表只能声明在<b>一个</b>数据源上，
 * 所以它们全部落在主库 {@code ds0} 上（见 {@link #singleTableRule(String)}）。
 *
 * <h3>为什么这里不写死成"把表建到 public 去"</h3>
 * 那是一条<b>关于第三方实现记忆</b>的约束（将来上游行为一变，它就成了错的常识）。
 * 而现在这条约束是"本工程自己的事实"（我建了 6 张非订单表 → 我得声明 6 张单表），
 * 它由 {@code ShardingSchemaGuardTest} 与集成测试共同盯着。
 *
 * <h2>装配形态：{@code storageDataSource} 这个名字是一个接口</h2>
 * 分片开与不开，仓储拿到的都必须是一个 {@code DataSource}，而
 * {@link JdbcUnitOfWork} 只认这个接口。所以这里与 {@code TradeStorageConfiguration}
 * 各提供一个<b>同名</b> Bean（条件恰好互斥）：不开分片时它就是那个 Hikari 池本身
 * （零开销、行为逐字节不变），开了才换成 ShardingSphere 的包装。
 * 仓储与事务边界代码因此一行都不用改。
 */
@Configuration
@ConditionalOnExpression("${tradehub.storage.enabled:false} and ${tradehub.sharding.enabled:false}")
@EnableConfigurationProperties(TradeShardingProperties.class)
public class ShardingDataSourceConfiguration {

    private static final Logger log = LoggerFactory.getLogger(ShardingDataSourceConfiguration.class);

    /**
     * 单数据源形态（分表不分库）的逻辑数据源名。
     *
     * <p>它<b>刻意保持 {@code ds} 而没有跟着多库形态改成 {@code ds0}</b>：
     * 这个名字会被写进 {@code actual-data-nodes}（{@code ds.trade_order_${0..1}_${0..1}}），
     * 而那条字符串是已归档的实测证据的一部分（见 {@code order-sharding-report.md} §4.2
     * 的装配日志与 {@code ShardingRulesGuardTest} 的断言）。
     * 为了一次纯命名的整齐去改它，等于让"关掉新功能时行为逐字节不变"这条纪律
     * 在多一个字节的地方破一次例 —— 不值得。
     */
    private static final String LOGIC_DATASOURCE = "ds";

    /**
     * 多数据源（真分库）形态下数据源名的前缀：{@code ds0}、{@code ds1}…
     *
     * <p>必须是<b>规则</b>而不是一张手写的名单，因为库分片算法的表达式要生产出这些名字
     * （见 {@link #databaseAlgorithmExpression}）：表达式只能拼，不能查表。
     * {@link #dataSourceName(int, int)} 是这份规则的唯一实现。
     */
    private static final String MULTI_DATASOURCE_PREFIX = "ds";

    /** 分片算法在规则里的注册名（表维度）。 */
    private static final String GENE_ALGORITHM = "order-gene-inline";

    /** 分片算法在规则里的注册名（库维度）。只有真分库形态才注册它。 */
    private static final String GENE_DATABASE_ALGORITHM = "order-gene-db-inline";

    /**
     * XA 事务管理器的 SPI 类型名（#25-16）—— 字面量必须与
     * {@code AtomikosTransactionManagerProvider#getType()} 逐字一致。
     *
     * <p>它<b>不是</b>从源码里"看着像"抄来的：{@code javap -p -c} 出来那一句就是
     * {@code ldc "Atomikos"}。写错这个字符串的症状是启动期
     * "找不到事务管理器 provider"，而报错不会告诉你"你少了一个字母"。
     */
    private static final String XA_PROVIDER_TYPE = "Atomikos";

    /**
     * 真分库的第二个物理数据源（#25-10）。
     *
     * <h2>它只在 {@code tradehub.sharding.second-url} 给了的时候才存在</h2>
     * 条件写在 {@link ConditionalOnProperty} 上，于是"没有第二个库"的部署里根本不会
     * 多出一个 Hikari 池 —— 而不是"建出来但没人用"。这一点很重要：
     * 一个多出来的空连接池会让"分片前后连接数有没有变化"这件事多一个与被测对象无关的变量
     * （与 {@link #buildShardedDataSource} 里"包装而不新建池"是同一条纪律）。
     *
     * <h2>为什么池的构造与主数据源逐字同规格</h2>
     * 池名、隔离级别、"构造即连库"三条都与 {@code TradeStorageConfiguration#tradeDataSource}
     * 一致。第三条约定了失败时机：<b>开关打开但第二个库连不上 = 启动失败</b>，
     * 而不是"起来之后每次落到库下标 1 的订单才炸" —— 后者是典型的"部署失败换成线上事故"。
     * 刻意<b>不</b>复用主数据源的 URL：那样第二个池只是主库的第二个池，
     * 分库这件事就成了一句注释。
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = "tradehub.sharding.second-url")
    public HikariDataSource tradeShardDataSource(TradeShardingProperties sharding, SqlDialect dialect) {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(sharding.requireSecondUrl());
        config.setUsername(sharding.requireSecondUsername());
        config.setPassword(sharding.requireSecondPassword());
        config.setMaximumPoolSize(sharding.secondPoolSizeOrDefault());
        // 池名带 shard1 而不是 ds1：排障时 `SHOW PROCESSLIST` 里看到的连接是这个名字，
        // 而它要能一眼回答"这条连接属于第二个库，不是主库的第二个池"。
        config.setPoolName("tradehub-shard1-" + dialect.id());
        config.setTransactionIsolation(dialect.transactionIsolation());
        return new HikariDataSource(config);
    }

    /**
     * 分片后的数据源。
     *
     * <p>Spring 侧的入口只做一件事：把"可能不存在的第二个池"从一个
     * {@link ObjectProvider} 里解出来，然后交给
     * {@link #buildShardedDataSource} —— 于是装配逻辑只有一份，
     * 集成测试可以直接调那一份（它不依赖 Spring，也不需要"造一个假的容器"）。
     *
     * <p>用 {@code ObjectProvider} 而不是直接注入 {@code HikariDataSource}：
     * 后者在"没配第二个库"的部署里会让整个上下文以
     * {@code NoSuchBeanDefinitionException} 启动失败 ——
     * 而那正是<b>绝大多数</b>部署的形态。{@code ObjectProvider} 在缺 Bean 时
     * 如实给出 {@code null}，缺与不缺各走各的路，不需要再包一层 {@code Optional}。
     */
    @Bean("storageDataSource")
    public DataSource storageDataSource(HikariDataSource tradeDataSource,
                                        @Qualifier("tradeShardDataSource")
                                        ObjectProvider<HikariDataSource> shardDataSource,
                                        OrderNoGenerator.ShardSpec orderShardSpec,
                                        TradeStorageProperties storageProperties,
                                        TradeShardingProperties shardingProperties,
                                        SqlDialect dialect,
                                        TradeSchemaInitializer initializer) throws SQLException {
        return buildShardedDataSource(tradeDataSource, shardDataSource.getIfAvailable(),
                orderShardSpec, storageProperties, shardingProperties, dialect, initializer);
    }

    /**
     * 分片数据源的装配逻辑（不依赖 Spring，测试可直接调用）。
     *
     * <p>不接分片配置的重载等价于"不启用 XA"（见下方 {@code xaEnabled} 参数）——
     * 保留它是为了让那些只关心"分片怎么路由"的既有测试与装配路径<b>一行不改</b>，
     * 同时也把"XA 是额外的一层"这件事写在签名里。
     */
    public DataSource buildShardedDataSource(HikariDataSource tradeDataSource,
                                             HikariDataSource secondDataSource,
                                             OrderNoGenerator.ShardSpec orderShardSpec,
                                             TradeStorageProperties storageProperties,
                                             SqlDialect dialect,
                                             TradeSchemaInitializer initializer) throws SQLException {
        return buildShardedDataSource(tradeDataSource, secondDataSource, orderShardSpec,
                storageProperties, null, dialect, initializer);
    }

    /**
     * 分片数据源的装配逻辑（不依赖 Spring，测试可直接调用）。
     *
     * <h2>为什么这里要有一个用不到的 {@code initializer} 参数</h2>
     * 它的唯一作用是<b>建立依赖顺序</b>：主库建表必须早于这里。元数据加载<b>发生在
     * {@code createDataSource} 里、只加载一次</b>，之后不会再刷新；而加载方式是
     * "按白名单去数据库里查这些表长什么样"。所以若表还没建（全新 schema 上的第一次部署），
     * 白名单里的表一张都查不到，元数据就是空的 —— 首次 DML 报
     * {@code TableNotFoundException}，而建表日志随后（或之前几毫秒）写着"全部成功"。
     * 与 {@code TradeStorageConfiguration#stockRepository} 是同一个写法、同一条理由。
     *
     * <h2>★ 第二个库的建表与库名校验都在这里做，而且必须在元数据加载之前</h2>
     * 顺序不是"顺手排的"：元数据只加载一次，它要读的表必须已经在那个库里。
     * 所以第二个库的 {@link TradeSchemaInitializer#initialize()} 被显式安排在上面那句
     * {@code shardingSphere(...)} 之前 —— 与主库靠 Bean 依赖顺序达成的效果相同，
     * 只是这里没有 Bean 可依赖，就只能靠代码顺序，于是把理由写在这里。
     *
     * <p>库名校验（{@link SqlDialect#checkShardingSchema}）同样对第二个库做一遍：
     * MySQL 上"SQL 里的表名前缀 = 连接的库名"是硬条件，第二个库若不满足，
     * 症状是一条 <b>message 为 null</b> 的 {@code UnknownDatabaseException}。
     * 只校验主库等于只校验了一半 —— 而报错的方向会指向主库，
     * 于是排查会从对的地方开始、往错的方向走。
     *
     * <h2>{@code secondDataSource == null} 时行为逐字节等于历史形态</h2>
     * 数据源名仍是 {@code ds}、没有库分片策略、{@code actual-data-nodes} 仍是
     * {@code ds.trade_order_${0..1}_${0..1}}、单表规则仍在 {@code ds} 上。
     * 这不是"顺便保持兼容"，而是本工程对开关的一贯要求：
     * <b>关掉一个功能，得到的必须是引入它之前的那份东西</b>。
     *
     * @param secondDataSource 第二个物理数据源；{@code null} = 分表不分库
     * @param shardingProperties 分片配置；{@code null} 或 {@code xa-enabled=false} = LOCAL 事务
     *                           （#25-16；不启用 XA 时装配结果与本轮之前<b>逐字节相同</b>）
     */
    public DataSource buildShardedDataSource(HikariDataSource tradeDataSource,
                                             HikariDataSource secondDataSource,
                                             OrderNoGenerator.ShardSpec orderShardSpec,
                                             TradeStorageProperties storageProperties,
                                             TradeShardingProperties shardingProperties,
                                             SqlDialect dialect,
                                             TradeSchemaInitializer initializer) throws SQLException {
        String schema = storageProperties.requireSchema();
        String catalog = catalogOf(tradeDataSource);
        // MySQL 上"SQL 里的表名前缀"必须等于连接的库名，否则下面这一步装配出来的数据源
        // 会在第一次 DML 时抛一条 message 为 null 的 UnknownDatabaseException（见 SqlDialect）。
        // PG 上这是空操作。
        dialect.checkShardingSchema(schema, catalog);

        boolean crossDatabase = secondDataSource != null;
        if (crossDatabase && orderShardSpec.dataSourceCount() < 2) {
            throw new IllegalStateException("配了 tradehub.sharding.second-url（第二个物理数据源），"
                    + "但分片规格只有 " + orderShardSpec.dataSourceCount() + " 个库 —— "
                    + "库下标 1 不存在，第二个库上不会有任何一张表，它会是一个永远空的实例。"
                    + "要么去掉 second-url，要么把订单号的分片规格改成 2 库（注意："
                    + "规格由 OrderNoGenerator.ShardSpec 唯一决定，改它会改变订单号里那两位基因的含义）");
        }

        // ★ #25-16：XA 只对"真分库"有意义（见 TradeShardingProperties#isXaEnabled）。
        //   只开 XA 而没配第二个库时**当场拒绝** —— 那种配置下 XA 什么也不会做
        //   （一次逻辑提交本来就只有一次物理提交），却会让人以为原子性已经解决了。
        boolean xaEnabled = shardingProperties != null && shardingProperties.isXaEnabled();
        if (xaEnabled && !crossDatabase) {
            throw new IllegalStateException("开了 tradehub.sharding.xa-enabled 但没有第二个物理数据源"
                    + "（tradehub.sharding.second-url 未配）：XA 是给**跨库**写用的 —— "
                    + "只有一个库时一次逻辑提交本来就只有一次物理提交，引入 XA 只会多一层协调者，"
                    + "却会让人误以为原子性已经被解决了。要么配 second-url，要么关掉 xa-enabled");
        }

        List<String> dataSourceNames =
                dataSourceNames(crossDatabase ? orderShardSpec.dataSourceCount() : 1);
        Map<String, DataSource> pools = new LinkedHashMap<>();
        pools.put(dataSourceNames.get(0), tradeDataSource);
        if (crossDatabase) {
            // 库名校验 + 建表都要早于元数据加载（见方法注释）。
            dialect.checkShardingSchema(schema, catalogOf(secondDataSource));
            new TradeSchemaInitializer(secondDataSource, schema, orderShardSpec, dialect, 1).initialize();
            pools.put(dataSourceNames.get(1), secondDataSource);
        }

        DataSource sharded = shardingSphere(pools, rules(orderShardSpec, dataSourceNames, xaEnabled), catalog);

        log.info("订单表分片已装配：schema={} 逻辑表 {} → {} 张物理分表（{}）；分片键 {}，规格 {} 库 × {} 表/库",
                schema, TradeSchemaInitializer.TABLE_ORDER,
                orderShardSpec.shardCount(), actualDataNodes(orderShardSpec, dataSourceNames),
                TradeSchemaInitializer.COLUMN_ORDER_ID,
                orderShardSpec.dataSourceCount(), orderShardSpec.tableCountPerDataSource());
        log.info("分片表达式（基因法，与 OrderNoGenerator.ShardSpec#locate 同源）：表={}；库={}",
                geneAlgorithmExpression(orderShardSpec),
                crossDatabase ? databaseAlgorithmExpression(orderShardSpec, dataSourceNames.size())
                        : "（未启用 —— 全部分片在同一个物理数据源上）");
        if (crossDatabase) {
            // 这条日志是"真分库到底有没有生效"的唯一直接证据：路由层自己说它把库下标 1
            // 的写入交给了哪一个数据源。没有它，"配了第二个 URL 但路由没变"这件事
            // 只能在事后的数据分布里看出来。
            log.warn("真分库已启用（#25-10）：库下标 0 → 数据源 {}；库下标 1 → 数据源 {}。"
                            + "注意，代价是：JdbcUnitOfWork 的事务边界是一条**逻辑**连接，"
                            + "而跨库写 = 两次独立的服务端提交 —— 本地消息表的原子性不再由事务保证",
                    dataSourceNames.get(0) + "(" + catalog + ")", dataSourceNames.get(1) + "(第二个实例)");
        } else {
            log.info("分表不分库：全部 {} 个分片落在同一个数据源 {} 上", orderShardSpec.shardCount(),
                    dataSourceNames.get(0));
        }
        log.info("规则之外的 {} 张表已声明为单表（否则不会进 ShardingSphere 元数据），落在数据源 {} 上：{}",
                TradeSchemaInitializer.NON_SHARDED_TABLES.size(), dataSourceNames.get(0),
                TradeSchemaInitializer.NON_SHARDED_TABLES);
        if (xaEnabled) {
            // 这条日志是"XA 到底有没有生效"的唯一直接证据 —— 它必须说出**这一层协调者是谁**，
            // 因为"规则是 XA、但 provider 找不到"这种失败在启动期就会炸，
            // 而"规则是 XA 且 provider 找到了、但某个数据源没能包成 XA 资源"只会在
            // 第一次跨库提交时以一条 XAER_ 错误暴露（见 xaTransactionRule 的注释）。
            log.warn("XA 分布式事务已启用（#25-16）：跨库提交将由 {} 两阶段提交协调。"
                            + "代价是真实的：每次提交多一次 prepare 往返、连接被持有更久，"
                            + "且 Atomikos 会写事务日志（见 transactions.properties 的 log_base_dir）",
                    XA_PROVIDER_TYPE);
        } else if (crossDatabase) {
            log.info("跨库提交仍是 LOCAL 事务（未开 tradehub.sharding.xa-enabled）："
                    + "一次逻辑提交 = 两条物理连接各自提交，失败时可能留下半边残骸"
                    + "（实测见 order-sharding-report.md §2.3 / §2.4）");
        }
        return sharded;
    }

    /**
     * 建分片数据源，<b>并把库名显式告诉 ShardingSphere</b>。
     *
     * <h2>★ 为什么必须显式给库名（2026-09-30 在容器里真踩到）</h2>
     * 不给库名的那三参重载（{@code createDataSource(map, rules, props)}）并<b>不会</b>
     * 去读数据源的 catalog，而是用 ShardingSphere 自己的默认名 —— 实测（探针
     * {@code E:\Projects\_tmp\deploy\mysql-probe\ShardingSphereDatabaseNameProbe.java}）：
     *
     * <pre>
     *   原始连接池的 catalog        = tradehub / schema=null       ← MySQL 自己认的
     *   A. createDataSource(map, rules, props)     → catalog=null / schema=logic_db   ← 库名是假的
     *   B. createDataSource(name, null, map, ...)  → catalog=null / schema=tradehub   ← 库名是真的
     * </pre>
     *
     * A 那一行在 MySQL 上是致命的：仓储发的语句带 {@code tradehub.} 前缀，ShardingSphere
     * 拿它去问 {@code containsDatabase("tradehub")}，而它自己注册的库叫 {@code logic_db} ——
     * 于是启动期就抛 {@code UnknownDatabaseException: null}。PG 上同样的装配却能跑，
     * 因为 PG 方言有"默认 schema"概念、那个前缀被当成 schema 处理（完整推导见
     * {@link SqlDialect#checkShardingSchema}）。
     *
     * <h2>库名取"数据源自己的 catalog"，而不是配置里的 schema</h2>
     * 因为在 PG 上这两者<b>本来就该不同</b>（库 agenthub + schema tradehub 是合法形态），
     * 而 ShardingSphere 的"逻辑库"对应的正是 catalog。取 catalog 于是同时满足两边：
     * MySQL 上它就等于 schema（由 {@link SqlDialect#checkShardingSchema} 保证），
     * PG 上它是真正的库名 —— 不是 {@code logic_db} 那种编出来的名字。
     *
     * <p>除库名之外的参数与不给库名的那条路径逐字相同：{@code ModeConfiguration} 那边传的
     * 也是 {@code null}（见工厂方法字节码），所以这次改动没有夹带任何别的东西。
     */
    private static DataSource shardingSphere(Map<String, DataSource> pools,
                                             List<RuleConfiguration> rules,
                                             String catalog) throws SQLException {
        if (catalog == null || catalog.isBlank()) {
            // URL 里没写库名时无从显式指定，退回 ShardingSphere 的默认行为。
            // 这不是"兜底逻辑"：那条路径要么本来就对（PG 的前缀当 schema 用），
            // 要么由 MySQL 的连接自己报一条指名道姓的 "Unknown database"。
            log.warn("连接串里没写库名，分片数据源将沿用 ShardingSphere 的默认逻辑库名；"
                    + "MySQL 上这种形态会在第一次 DML 时失败，建议在 URL 里写明库名");
            return ShardingSphereDataSourceFactory.createDataSource(
                    modeWithInMemoryRepository(), pools, rules, new Properties());
        }
        return ShardingSphereDataSourceFactory.createDataSource(
                catalog, modeWithInMemoryRepository(), pools, rules, new Properties());
    }

    /**
     * Standalone 模式 + <b>纯内存</b>配置仓库（#25-17）—— 用来自觉地替掉 H2。
     *
     * <h2>不写它会发生什么（实测）</h2>
     * ShardingSphere 5.5.2 在 Standalone 下的默认配置仓库是 {@code JDBCRepository}，
     * 它<b>在进程内起一个 H2 内存库</b>当持久化层：
     * <pre>
     *   HikariPool-1 - Added connection conn0: url=jdbc:h2:mem:config user=SA
     * </pre>
     * 后果是"类路径上多了 H2 驱动"+"进程内多了一个没人配过的连接池"。
     *
     * <h2>为什么是"自己实现"而不是"换个 mode 类型"</h2>
     * 查过 {@code shardingsphere-standalone-mode-repository-jdbc:5.5.2} 的 SPI 注册文件：
     * {@code StandalonePersistRepository} 在 5.5.2 里<b>只有那一个实现</b>。
     * 所以"换一种仓库"在配置层面做不到 —— 除非自己提供一个（见
     * {@link InMemoryStandalonePersistRepository}）。
     *
     * <h2>安全的前提：本工程不靠这个仓库持久化任何东西</h2>
     * 配置的真值源是<b>代码</b>（本类每次启动重新构造规则），仓库里那份只是
     * ShardingSphere 自己算出来的运行时快照，所以"重启后仓库是空的"完全无所谓。
     * ⚠️ 反过来说：**若将来要做多实例共享配置（Cluster 模式），这里必须换成
     * ZooKeeper / Etcd 那类真仓库** —— 把内存实现拿去集群用会静默地"各存各的"。
     *
     * <p>另：类型字符串取 {@link InMemoryStandalonePersistRepository#TYPE}
     * （唯一真值源），命名空间取 ShardingSphere 的 {@code StandaloneMode} 字面量 ——
     * 后者是查 {@code ModeConfiguration#isCluster()} 的字节码确认的（它判的是
     * {@code type.contains("Cluster")}）。
     *
     * <p>可见性是<b>包可见</b>而不是 {@code private}：这样"构造期不需要 H2 类"这件事
     * 能在**不需要数据库**的测试里被验证（见 {@code ShardingRepositoryGuardTest}）——
     * 而"排除一个依赖会不会在构造期炸"恰恰是 §5.4 那条教训的正面问题。
     */
    static ModeConfiguration modeWithInMemoryRepository() {
        return new ModeConfiguration("Standalone",
                new StandalonePersistRepositoryConfiguration(
                        InMemoryStandalonePersistRepository.TYPE, new Properties()));
    }

    /**
     * 物理数据源名清单（按库下标顺序）。
     *
     * <h2>为什么单库形态叫 {@code ds}、多库形态叫 {@code ds0/ds1}</h2>
     * 单库那个名字是历史形态、被已归档的证据钉着（见 {@link #LOGIC_DATASOURCE}），
     * 而多库形态必须让名字可以由表达式拼出来（见 {@link #databaseAlgorithmExpression}）——
     * {@code ds$->{0}} 与 {@code ds$->{1}}。两件事各自成立，所以命名规则是
     * "库里只有 1 个数据源就沿用旧名，多于 1 个就统一编号"。
     *
     * <p>这条规则是<b>唯一实现</b>：任何"按库下标算数据源名"的地方都必须走这里 ——
     * 既包括 {@code actual-data-nodes} 里那些逐个列出的节点
     * （见 {@link #crossDatabaseDataNodes}），也包括库分片表达式拼出来的名字
     * （见 {@link #databaseAlgorithmExpression}）。两边不走同一条规则的症状是启动期报
     * "数据源 ds1 不存在"，或查询期"找不到数据节点"。
     */
    static List<String> dataSourceNames(int count) {
        if (count <= 1) {
            return List.of(LOGIC_DATASOURCE);
        }
        List<String> names = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            names.add(dataSourceName(i, count));
        }
        return names;
    }

    /** 第 {@code index} 个物理数据源的名字（见 {@link #dataSourceNames}）。 */
    static String dataSourceName(int index, int count) {
        return count <= 1 ? LOGIC_DATASOURCE : MULTI_DATASOURCE_PREFIX + index;
    }

    /**
     * 读数据源"自己认的库名"。
     *
     * <p>取一条连接问 {@code getCatalog()}，而不是去解析 JDBC URL 字符串 ——
     * URL 可能带参数、可能有多层转发，而"驱动认为我连在哪个库"只有一个答案。
     */
    private static String catalogOf(DataSource dataSource) {
        try (Connection connection = dataSource.getConnection()) {
            return connection.getCatalog();
        } catch (SQLException e) {
            throw new IllegalStateException("读取数据源的当前库名失败：" + e.getMessage(), e);
        }
    }

    /**
     * 交给 ShardingSphere 的规则清单：一条分片规则 + 一条单表规则。
     *
     * <p>抽成 {@code static} 而不是内联在 {@link #storageDataSource} 里，
     * 是为了让<b>不需要数据库</b>的守卫测试能直接断言"这两条都在、且单表清单正确"
     * （见 {@code ShardingSchemaGuardTest}）。清单错了的症状是"某张表在生产上静默不可见"，
     * 那是启动期才会暴露、且报错方向指向"表没建好"的一类事故；
     * 能在离线测试里拦住它，比事后读启动日志便宜得多。
     */
    static List<RuleConfiguration> rules(OrderNoGenerator.ShardSpec shardSpec) {
        return rules(shardSpec, dataSourceNames(1));
    }

    /**
     * 规则清单（多数据源形态）。
     *
     * <h2>库维度分片策略只在真的多库时才注册</h2>
     * 单库形态下{@link ShardingTableRuleConfiguration#setDatabaseShardingStrategy}
     * 即使配上，也只能是一个恒等于 {@code ds} 的常量表达式 —— 一条没有信息量的规则。
     * 它的代价不是性能，是<b>可读性</b>：以后想知道"这个部署到底分不分库"，
     * 就得去读表达式的字面量，而"没有这条策略"是一眼可判断的。
     *
     * <p>反过来，多库形态<b>必须</b>有它：{@code actual-data-nodes} 里的 4 个节点分布在
     * 两个数据源上（{@code ds0.trade_order_0_*} 与 {@code ds1.trade_order_1_*}），
     * 而"这条订单该去哪个数据源"唯一的信息来源就是这条策略。
     * 缺了它的症状是查询期报"找不到库分片策略"，而不是静默路由到 ds0。
     *
     * <p>不接 {@code xaEnabled} 的重载（见下一条）等价于"不启用 XA"。
     */
    static List<RuleConfiguration> rules(OrderNoGenerator.ShardSpec shardSpec,
                                         List<String> dataSourceNames) {
        return rules(shardSpec, dataSourceNames, false);
    }

    /**
     * 规则清单（多数据源形态，可带 XA 事务规则）。
     *
     * <h2>#25-16：第三条规则是可选的 —— {@code XA} 事务规则</h2>
     * {@code xaEnabled=false}（默认）时这里返回的清单与 #25-14 形态<b>逐字相同</b>：
     * 两条规则、没有事务规则 → ShardingSphere 的事务管理器退回 {@code LOCAL}，
     * 行为与真分库做出来的那一轮（{@code secondDataSource == null} 那条纪律的同一件事）
     * 完全一致。这正是"关掉一个功能必须回到引入它之前"在本轮的位置。
     */
    static List<RuleConfiguration> rules(OrderNoGenerator.ShardSpec shardSpec,
                                         List<String> dataSourceNames,
                                         boolean xaEnabled) {
        ShardingTableRuleConfiguration tableRule = new ShardingTableRuleConfiguration(
                TradeSchemaInitializer.TABLE_ORDER, actualDataNodes(shardSpec, dataSourceNames));
        tableRule.setTableShardingStrategy(new StandardShardingStrategyConfiguration(
                TradeSchemaInitializer.COLUMN_ORDER_ID, GENE_ALGORITHM));

        Map<String, AlgorithmConfiguration> algorithms = new LinkedHashMap<>();
        algorithms.put(GENE_ALGORITHM,
                new AlgorithmConfiguration("INLINE", expression(geneAlgorithmExpression(shardSpec))));

        if (dataSourceNames.size() > 1) {
            tableRule.setDatabaseShardingStrategy(new StandardShardingStrategyConfiguration(
                    TradeSchemaInitializer.COLUMN_ORDER_ID, GENE_DATABASE_ALGORITHM));
            algorithms.put(GENE_DATABASE_ALGORITHM, new AlgorithmConfiguration("INLINE",
                    expression(databaseAlgorithmExpression(shardSpec, dataSourceNames.size()))));
        }

        ShardingRuleConfiguration sharding = new ShardingRuleConfiguration();
        sharding.setTables(List.of(tableRule));
        sharding.setShardingAlgorithms(algorithms);

        if (xaEnabled) {
            // 顺序：分片规则、单表规则、事务规则。前两条的顺序有意义吗？没有 —— 
            // ShardingSphere 按类型收集规则；把事务规则放最后只是因为它是可选的那一条。
            return List.of(sharding, singleTableRule(dataSourceNames.get(0)),
                    xaTransactionRule());
        }
        return List.of(sharding, singleTableRule(dataSourceNames.get(0)));
    }

    /**
     * XA 事务规则（#25-16）：把 ShardingSphere 的事务管理器从 {@code LOCAL} 换成 {@code XA}，
     * 并指定外部事务管理器为 Atomikos。
     *
     * <h2>为什么只需要这一条配置 —— 数据源是怎么变成 XA 资源的</h2>
     * 本工程交给 ShardingSphere 的是两个 <b>Hikari 连接池</b>（{@code HikariDataSource}），
     * 它们<b>不是</b> {@link javax.sql.XADataSource}。但 XA 并没有因此做不成：
     * {@code shardingsphere-transaction-xa-core} 里有一层
     * {@code DataSourceSwapper#swap(DataSource) → XADataSource}，它按数据库类型挑一份
     * {@code XADataSourceDefinition}（MySQL 那份给的是 {@code com.mysql.cj.jdbc.MysqlXADataSource}），
     * 再把池里的连接参数搬过去 —— <b>于是"给普通池"这件事由 ShardingSphere 自己补齐</b>。
     *
     * <p>代价（必须知道，否则会误判）：swap 出来的 XA 资源<b>不再走 Hikari 池</b>，
     * 连接由驱动提供的 XA 数据源直接开。所以"XA 模式下的连接上限"不等于
     * {@code second-pool-size} —— 这一条由 {@code ShardingXaIntegrationTest} 的代价量测
     * 从侧面体现（它量的是延迟，不是连接数）。
     *
     * <h2>为什么是 Atomikos 而不是 Seata</h2>
     * 两条路的依赖都探过（见根 pom 的注释）：Seata 需要一个 <b>Seata Server</b>
     * （本机没有、也不打算为一次实验起一个），而 Atomikos 是<b>进程内</b>的 JTA 实现 ——
     * 它让"XA 到底能不能消掉残骸"这个问题的变量只剩一个。
     *
     * <h2>★ {@code providerType} 必须是 {@code "Atomikos"}</h2>
     * 这个字符串与 {@code AtomikosTransactionManagerProvider#getType()} 逐字对应
     * （{@code javap -p -c} 的 {@code ldc "Atomikos"}）。写成别的值不会"退化成 LOCAL"，
     * 而是启动期直接抛"找不到事务管理器 provider" —— 这条失败是显式的，这是好事。
     */
    static TransactionRuleConfiguration xaTransactionRule() {
        return new TransactionRuleConfiguration(
                TransactionType.XA.name(), XA_PROVIDER_TYPE, new Properties());
    }

    private static Properties expression(String algorithmExpression) {
        Properties props = new Properties();
        props.setProperty("algorithm-expression", algorithmExpression);
        return props;
    }

    /** 单数据源形态的单表规则（历史形态：全部规则外表都落在 {@code ds} 上）。 */
    static SingleRuleConfiguration singleTableRule() {
        return singleTableRule(LOGIC_DATASOURCE);
    }

    /**
     * 规则之外的表的"单表"规则 —— 不加它，那些表在分片数据源上就是不可见的（见类注释）。
     *
     * <h2>数据节点必须写成 {@code <数据源名>.<表名>}</h2>
     * 裸表名会被直接拒掉：
     * <pre>
     *   InvalidDataNodeFormatException: Invalid format for actual data node 'coupon_hold'
     * </pre>
     * 顺带说明一下 {@code new SingleRuleConfiguration(tables, defaultDataSource)} 那个两参构造
     * <b>并不能</b>把裸表名补全成 {@code <defaultDataSource>.<表名>} —— 实测同样报上面那条错。
     *
     * <h2>为什么显式调 {@code setTables} 而不是留空构造</h2>
     * 因为空的单表配置语义是<b>"零张单表"</b>，不是"所有表都是单表" ——
     * 这是实测（真库探针）确认的：只加 {@code new SingleRuleConfiguration()} 时，
     * 规则外的表依然不可见。这条语义反直觉，所以在这里写下来。
     *
     * <h2>真分库之后这些表单表 <b>只能</b>落在一个数据源上</h2>
     * 单表规则里每张表只能有一个数据节点，所以"规则之外的表"天生不能跨库 ——
     * 全部落在主库（{@code dataSourceNames.get(0)}）。
     * 这与建表那边是同一条事实的两种表达（{@link TradeSchemaInitializer#ddlForShard}
     * 只在库下标 0 上建这些表），两边必须一致：声明在 A 库、建在 B 库的症状是
     * 启动建表全部成功、第一次 DML 报"表不存在"。
     */
    static SingleRuleConfiguration singleTableRule(String primaryDataSource) {
        List<String> dataNodes = new ArrayList<>(TradeSchemaInitializer.NON_SHARDED_TABLES.size());
        for (String table : TradeSchemaInitializer.NON_SHARDED_TABLES) {
            dataNodes.add(primaryDataSource + "." + table);
        }
        SingleRuleConfiguration rule = new SingleRuleConfiguration();
        rule.setTables(dataNodes);
        return rule;
    }

    /**
     * 实际数据节点。
     *
     * <pre>
     *   单数据源（分表不分库）：ds.trade_order_${0..1}_${0..1}
     *                           ← 区间；展开出的 4 个节点**全部真实存在**（都在同一个库上）
     *   多数据源（真分库）    ：ds0.trade_order_0_0, ds0.trade_order_0_1,
     *                           ds1.trade_order_1_0, ds1.trade_order_1_1
     *                           ← 逐个列出（#25-14 修）；由 ShardSpec#locate 推出
     * </pre>
     *
     * <h2>★ 为什么真分库形态<b>不能</b>写成 {@code ds${0..1}.trade_order_${0..1}_${0..1}}（#25-14 真库逼出来的）</h2>
     * 那是个<b>笛卡尔积</b>：8 个节点，其中一半在本形态下<b>物理上不存在</b> ——
     * {@link TradeSchemaInitializer#ddlForShard} 只在库下标 0 的实例上建 {@code trade_order_0_*}、
     * 只在库下标 1 的实例上建 {@code trade_order_1_*}（这一点由
     * {@code ShardingTwoDataSourceIntegrationTest#eachInstanceHasOnlyItsOwnShardTables} 取证）。
     *
     * <p><b>带分片键</b>的查询看不见这个错：库维度表达式会算出唯一的数据源，声明里多出来的
     * 那些节点根本不参与。而<b>不带分片键</b>的查询（对账的全表读、按 {@code user_id} 查、
     * 管理端扫描）会走<b>所有</b>声明过的节点 —— 于是 ShardingSphere 去问 ds0 要
     * {@code trade_order_1_0}：
     * <pre>
     *   Table 'tradehub_shard_it3.trade_order_1_0' doesn't exist
     * </pre>
     * 而它该问的是 ds1。修复前实测（{@code ShardingReconciliationIntegrationTest}）：
     * 真分库臂上 {@link JdbcLedgerSnapshotSource} 的六条读全部失败，
     * {@code ReconciliationTask} 每轮记一条 ERROR、{@code lastReport} 永远为 {@code null} ——
     * 也就是说<b>一开真分库，对账就整个失效</b>；而"点查与写入都是好的"，
     * 所以 #25-10 那一轮（只测跨库写）看不见它。
     *
     * <h2>修法是"逐个推导"，不是"再补一段表达式"</h2>
     * "哪张表在哪个库上"已经有唯一真值源：{@code ShardSpec#locate(gene)} ——
     * 建表、{@link TradeSchemaInitializer#orderTableNames}、以及这里用的是同一次推导。
     * 区间写法等于把这份知识用另一种形式再写一遍，而<b>那一次它写错了</b>：
     * 声明里出现了物理上不存在的组合。逐个推导出来的清单不会有这种节点。
     *
     * <p>单数据源那一支<b>刻意保持区间不变</b>：在它上面 4 个节点都真实存在、表达式是对的，
     * 且它被已归档的装配日志与守卫断言钉着 —— 关掉新功能要逐字节回到引入它之前。
     */
    private static String actualDataNodes(OrderNoGenerator.ShardSpec shardSpec,
                                          List<String> dataSourceNames) {
        int libs = shardSpec.dataSourceCount();
        int tables = shardSpec.tableCountPerDataSource();
        if (dataSourceNames.size() <= 1) {
            return dataSourceNames.get(0) + "." + TradeSchemaInitializer.TABLE_ORDER
                    + "_${0.." + (libs - 1) + "}"
                    + "_${0.." + (tables - 1) + "}";
        }
        return crossDatabaseDataNodes(shardSpec, dataSourceNames);
    }

    /**
     * 真分库形态的数据节点清单：每个基因恰好一个 {@code (数据源, 表名)} 对。
     *
     * <p>清单里不可能出现"声明了但物理上不存在"的节点 —— 因为它与建表走的是同一次
     * {@code ShardSpec#locate}。数据源名走 {@link #dataSourceNames}（命名规则的唯一实现），
     * 表名走 {@code ShardLocation#tableName}（表名规则的唯一实现）。
     *
     * <p>节点数即分片数：{@code ShardSpec(2,2)} → 4 个。于是一次广播查询只碰这 4 张真实存在的表。
     */
    private static String crossDatabaseDataNodes(OrderNoGenerator.ShardSpec shardSpec,
                                                 List<String> dataSourceNames) {
        // 库分片表达式是按 dataSourceName 拼名字的，两者不一致的症状是启动期报"数据源 dsN 不存在"。
        // 这条校验只值一行，保留 —— 但它保的是**命名规则**，不再是"能不能写成区间"。
        String expectedFirst = dataSourceName(0, dataSourceNames.size());
        if (!expectedFirst.equals(dataSourceNames.get(0))) {
            throw new IllegalStateException("多数据源形态的数据源名必须以 " + expectedFirst
                    + " 开头（库分片表达式按这个规则拼名字），实际第一个是 " + dataSourceNames.get(0));
        }
        List<String> nodes = new ArrayList<>(shardSpec.shardCount());
        for (int gene = 0; gene < shardSpec.shardCount(); gene++) {
            OrderNoGenerator.ShardLocation location = shardSpec.locate(gene);
            nodes.add(dataSourceNames.get(location.dataSourceIndex())
                    + "." + location.tableName(TradeSchemaInitializer.TABLE_ORDER));
        }
        return String.join(",", nodes);
    }

    /**
     * 基因法分片表达式（Groovy）—— <b>表维度</b>。
     *
     * <p>逐字复刻 {@link OrderNoGenerator.ShardSpec#locate}：
     * {@code 库下标 = gene / tableCount}、{@code 表下标 = gene % tableCount}。
     * 除法刻意用 {@code Math.floorDiv} 而不是 Groovy 的 {@code /} ——
     * 后者对整数会返回 {@code BigDecimal}（{@code 3 / 2} 得 1.5 而不是 1），
     * 拼出来会是一个不存在的表名，而报错信息是一句"表 trade_order_1.5_1 不存在"。
     *
     * <p>基因从订单号第 {@value OrderNoGenerator#TIMESTAMP_LEN} 位起取
     * {@value OrderNoGenerator#GENE_LEN} 位 —— 与 {@link OrderNoGenerator#geneOf} 同一段。
     * <b>表达式信任订单号格式</b>：长度不足或非数字会在这里抛异常、路由失败。
     * 这是刻意的 —— 与 {@code locate} 的"显式失败而不是猜一个位置"一致：
     * 一条格式非法的订单号若被静默路由到某个分片，症状是"数据偶尔查不到"，
     * 而失败至少能定位到是谁写进来的。
     *
     * <p>注意它算出来的<b>只是表名部分</b>（含库下标，因为表名里带库下标）：
     * {@code trade_order_1_0}。库维度由 {@link #databaseAlgorithmExpression} 单独回答 ——
     * 两者必须从同一个基因出发，否则会出现"表名说 1 号库、数据源说 0 号库"。
     */
    private static String geneAlgorithmExpression(OrderNoGenerator.ShardSpec shardSpec) {
        int libs = shardSpec.dataSourceCount();
        int tables = shardSpec.tableCountPerDataSource();
        if (libs <= 1) {
            // 单库时库下标恒为 0，表达式里不必出现 floorDiv（少一次解析、少一个出错点）。
            return TradeSchemaInitializer.TABLE_ORDER + "_0_$->{" + geneValue() + " % " + tables + "}";
        }
        return TradeSchemaInitializer.TABLE_ORDER
                + "_$->{Math.floorDiv(" + geneValue() + ", " + tables + ")}"
                + "_$->{" + geneValue() + " % " + tables + "}";
    }

    /**
     * 基因法分片表达式（Groovy）—— <b>库维度</b>（#25-10 真分库才注册）。
     *
     * <p>取值与 {@link #geneAlgorithmExpression} 里的库下标用的是<b>同一句算术</b>
     * （{@code Math.floorDiv(gene, tableCount)}），因为它们是同一件事：
     * {@code ShardSpec#locate(gene).dataSourceIndex()}。这两处若各写各的，
     * 症状是"表名说 1 号库、数据源说 0 号库" —— 而 ShardingSphere 会拿这个组合去
     * 匹配 {@code actual-data-nodes}，于是匹配不到任何节点，报的是一句
     * "找不到数据节点"，完全指不出是算术漂移。
     *
     * <p>输出必须是数据源名（{@code ds0}/{@code ds1}），它由
     * {@link #MULTI_DATASOURCE_PREFIX} 拼出来 —— 所以数据源命名规则也只有一个实现
     * （{@link #dataSourceName}）。
     */
    private static String databaseAlgorithmExpression(OrderNoGenerator.ShardSpec shardSpec,
                                                      int dataSourceCount) {
        if (dataSourceCount <= 1) {
            throw new IllegalStateException("单数据源形态没有库分片策略，不应生成库维度表达式");
        }
        int tables = shardSpec.tableCountPerDataSource();
        return MULTI_DATASOURCE_PREFIX + "$->{Math.floorDiv(" + geneValue() + ", " + tables + ")}";
    }

    /** 从分片键列解析基因的 Groovy 片段。 */
    private static String geneValue() {
        int from = OrderNoGenerator.TIMESTAMP_LEN;
        int to = OrderNoGenerator.TIMESTAMP_LEN + OrderNoGenerator.GENE_LEN;
        return "Integer.parseInt(" + TradeSchemaInitializer.COLUMN_ORDER_ID + ".substring(" + from + "," + to + "))";
    }
}
