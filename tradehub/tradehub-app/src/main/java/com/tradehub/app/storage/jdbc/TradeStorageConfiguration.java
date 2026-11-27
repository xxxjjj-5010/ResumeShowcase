package com.tradehub.app.storage.jdbc;

import com.tradehub.app.config.StockSeedProperties;
import com.tradehub.app.config.TradeShardingProperties;
import com.tradehub.app.config.TradeStorageProperties;
import com.tradehub.app.product.ProductSeed;
import com.tradehub.app.product.ProductSeedProperties;
import com.tradehub.domain.order.OrderNoGenerator;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;
import java.time.Clock;
import java.util.Map;

/**
 * JDBC 存储装配（#25-5c / #25-9）：把 {@code tradehub.storage.enabled=true} 变成
 * "八个仓储 + 一个真事务边界"，<b>底层是 PG 还是 MySQL 由 URL 决定</b>。
 *
 * <h2>#25-9：这个类里没有一处"是哪一种库"的分支</h2>
 * 方言由 {@link #tradeSqlDialect} 判一次，之后作为参数流进连接池、工作单元与建表器。
 * 本类剩下的部分对两种库完全相同 —— 这是刻意的：装配层若开始按库分支，
 * "同一个功能在两种库上装配得不一样"就会成为常态，而那是漂移的温床。
 * 唯一一处看起来像分支的是隔离级别的来源（{@code dialect.transactionIsolation()}），
 * 那也只是"值从哪来"，不是"走哪条路"。
 *
 * <h2>它与 {@code TradeOrderConfiguration} 是"同一个开关的两面"</h2>
 * 那一侧的内存 Bean 全部带 {@code havingValue="false", matchIfMissing=true}，
 * 这一侧整体带 {@code havingValue="true"}。两边都必须<b>排他</b>：
 * 只要有一个 Bean 同时存在，注入点就会以
 * {@code NoUniqueBeanDefinitionException: expected single matching bean but found 2}
 * 失败 —— 而这个报错不会告诉你"是两台存储同时开着"，只会说"找到 2 个候选"。
 * 所以判断条件写在<b>类</b>上（而不是逐个方法），让"另一侧整体退出"这件事一眼可见。
 *
 * <h2>为什么显式 {@code new HikariDataSource} 而不引 starter-jdbc</h2>
 * 引 starter-jdbc 会带来一整套 AutoConfiguration：{@code DataSourceAutoConfiguration}、
 * {@code DataSourceTransactionManagerAutoConfiguration}、{@code JdbcTemplateAutoConfiguration}……
 * 它们在本工程里都没有用处（仓储手写 JDBC，事务边界是 {@link JdbcUnitOfWork}），
 * 却会按"类路径上有 DataSource 就自动配"的规则插一脚 —— 症状是启动日志里多出
 * 一个没人认识的 {@code dataSource} Bean，以及 {@code @Transactional} 是否生效
 * 变成一个需要考证的问题。这里只取 HikariCP 这一个池，装配完全显式。
 *
 * <h2>连接池构造即连库（刻意不让它"惰性"）</h2>
 * {@code HikariDataSource(config)} 这个构造器会立刻初始化池并取一条连接，
 * 所以"开关打开但 PG 连不上"是<b>启动失败</b>，而不是"起来之后第一次下单才炸"。
 * 这与本工程对中间件开关的一贯主张一致（见 {@code application.yml} 顶部）：
 * 打开开关 = 我确认它可用；不可用就当场失败，别把一次部署失败换成一次线上事故。
 *
 * <h2>建表与播种的顺序必须由依赖表达，不能靠"看起来是那么回事"</h2>
 * 种子数据（{@code tradehub.stock.seed}）会在启动时写进 {@code sku_stock}，
 * 而表还不存在时那句 INSERT 会失败。所以 {@link #stockRepository} 把
 * {@link TradeSchemaInitializer} 声明成<b>方法参数</b>：Spring 必须先造出建表器，
 * 才能造仓储。若改用 {@code @DependsOn("tradeSchemaInitializer")} 字符串，
 * 改个方法名就会静默退化成"没有顺序保证"。
 */
@Configuration
@ConditionalOnProperty(name = "tradehub.storage.enabled", havingValue = "true")
@EnableConfigurationProperties({TradeStorageProperties.class, StockSeedProperties.class,
        ProductSeedProperties.class, TradeShardingProperties.class})
public class TradeStorageConfiguration {

    private static final Logger log = LoggerFactory.getLogger(TradeStorageConfiguration.class);

    /**
     * 存储方言（#25-9）：<b>整个工程里唯一一处</b>把 JDBC URL 变成"用哪种库的语法"的地方。
     *
     * <p>做成 Bean 而不是在各自需要它的地方各 {@code detect} 一次：方言决定 SQL 文本、
     * 时间列类型与事务隔离级别，三处若各判一次，"某处判错"的表现是那条语句用错语法 ——
     * 而它可能与正确语法长得足够像，直到某次写库才炸。这里只有一个出处，
     * 并且在<b>启动期</b>就判完（连不上库也能报出"这个 URL 我不认识"）。
     */
    @Bean
    public SqlDialect tradeSqlDialect(TradeStorageProperties properties) {
        SqlDialect dialect = SqlDialect.detect(properties.requireUrl());
        log.info("存储方言已判定：{}（由 tradehub.storage.url 的前缀推出）", dialect.id());
        return dialect;
    }

    /**
     * PG 连接池。
     *
     * <p>Bean 名刻意叫 {@code tradeDataSource} 而不是 {@code dataSource}：
     * 后者是与 Spring 生态里"那个约定俗成的名字"撞名的写法，
     * 一旦将来有人补上 starter-jdbc，自动配置的 DataSource 会与此处争夺同一个名字 ——
     * 而冲突的表现是"到底注入了哪一个"要靠看启动日志才知道。
     *
     * <p>{@code destroyMethod="close"} 显式写出来：池不关会留下后台线程与连接，
     * 表现是"关不掉的应用进程"（测试里尤其明显）。虽然 Spring 对 {@code AutoCloseable}
     * 会自动推断 {@code close()}，但这里的显式声明让"必须关闭"这件事可读。
     *
     * <h2>池名与隔离级别都跟着方言走（#25-9）</h2>
     * 池名从 {@code tradehub-pg} 改成 {@code tradehub-<方言>}：排障时一眼能看出这个进程连的是哪种库
     * —— 在"同一个工程能连两种库"之后，这句话不再是显然的。
     *
     * <p>隔离级别<b>显式设成方言声明的那一个</b>（两库当前都是 READ COMMITTED）。
     * 这不是"顺手对齐一下"：{@code JdbcLocalMessageStore#enqueue} 的"查-插-回查"链
     * 依赖第三次查询能看见前两跳之后别人提交的行，而 InnoDB 的默认是 REPEATABLE READ，
     * 会让它读到第一跳的旧快照。显式写出来的另一个好处是：PG 侧本来是默认值，
     * 现在它成了<b>写在代码里的依赖</b>，而不是一个"恰好如此"的事实。
     */
    @Bean(destroyMethod = "close")
    public HikariDataSource tradeDataSource(TradeStorageProperties properties, SqlDialect dialect) {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(properties.requireUrl());
        config.setUsername(properties.requireUsername());
        config.setPassword(properties.requirePassword());
        config.setMaximumPoolSize(properties.poolSizeOrDefault());
        config.setPoolName("tradehub-" + dialect.id());
        config.setTransactionIsolation(dialect.transactionIsolation());
        // 池上限不是随便配的：一次下单只占一条连接、且持有时间 = 一次本地事务的耗时（毫秒级），
        // 所以这里真正限制的是"同时有多少个事务在飞"。8 对单机演示够用，
        // 压测时它会是第一个需要调大的值 —— 症状是下单接口开始等连接而不是等锁。
        return new HikariDataSource(config);
    }

    /**
     * 仓储与事务边界真正使用的数据源（#25-7）。
     *
     * <h2>为什么多了这一层间接</h2>
     * 打开 {@code tradehub.sharding.enabled} 之后，订单表要被 ShardingSphere 拆到多张物理表上，
     * 而那件事只能通过「换一个被包装过的 {@code DataSource}」实现 —— 仓储代码一行都不该动。
     * 于是"用哪个数据源"必须从一个开关推导出来，而不能让仓储直接注入 {@link #tradeDataSource}。
     *
     * <p>两个实现<b>同名同类型</b>（都叫 {@code storageDataSource}、都是 {@code DataSource}），
     * 条件恰好互斥：不开分片时就是本方法 —— 它<b>返回那个 Hikari 池本身</b>，
     * 不包一层代理、不产生任何额外对象。所以"分片关掉"的路径与引入本层之前
     * 逐字节相同（第十五轮的缓存装饰器用的是同一条纪律：对照臂不能因为"多了一层壳"而变慢）。
     *
     * <p>刻意<b>不</b>把它做成 {@code @Primary}：一旦某个注入点没写 {@code @Qualifier}，
     * 它就应当在启动期以"找到 2 个 DataSource 候选"失败，而不是安静地拿到其中一个 ——
     * 因为这里有两个语义不同的数据源（真实库 vs 可能被分片包装的库），拿错是查不出来的。
     *
     * <p>与之对照：{@link #tradeSchemaInitializer} 注入的是<b>真实数据源</b>，
     * 因为建表语句必须直达数据库（见该类注释里"分片模式"那一节）。
     */
    @Bean("storageDataSource")
    @ConditionalOnProperty(name = "tradehub.sharding.enabled", havingValue = "false", matchIfMissing = true)
    public DataSource storageDataSource(HikariDataSource tradeDataSource, SqlDialect dialect) {
        log.info("订单表分片未启用（tradehub.sharding.enabled=false）：仓储直连 tradehub-{}，无路由层",
                dialect.id());
        return tradeDataSource;
    }

    /**
     * 事务边界：{@code atomic()==true}。
     *
     * <p>Bean 的<b>声明返回类型</b>是具体类 {@link JdbcUnitOfWork}，而注入点有两类：
     * {@code UnitOfWork}（执行器要问 {@code atomic()}）与 {@code JdbcUnitOfWork}
     * （仓储要 {@code withConnection}）。一个 Bean 同时满足两者，不需要注册两个 ——
     * 注册两个反而会让"执行器拿到的边界"与"仓储拿到的边界"有机会不是同一个对象，
     * 而那种情况下事务会静默地不共享连接。
     */
    @Bean
    public JdbcUnitOfWork unitOfWork(@Qualifier("storageDataSource") DataSource storageDataSource,
                                     SqlDialect dialect) {
        return new JdbcUnitOfWork(storageDataSource, dialect);
    }

    /**
     * 幂等建表。
     *
     * <p>{@code initialize()} 在<b>工厂方法里</b>执行（而不是 {@code @PostConstruct}）：
     * 这样"建表已经跑完"与"这个 Bean 可用了"是同一件事，任何声明它为参数的 Bean
     * 都能确定表已经在了。用 {@code @PostConstruct} 则要靠调用顺序的约定。
     *
     * <p>{@code tradehub.storage.init-schema=false} 时跳过，并打一条 WARN：
     * 这是"表由 DBA 手工建"的部署形态。关掉它必须留痕 ——
     * 否则表不存在时的报错会出现在第一次下单，而没人会想到是配置把建表关了。
     */
    @Bean
    public TradeSchemaInitializer tradeSchemaInitializer(@Qualifier("tradeDataSource") DataSource tradeDataSource,
                                                         TradeStorageProperties properties,
                                                         OrderNoGenerator.ShardSpec orderShardSpec,
                                                         TradeShardingProperties shardingProperties,
                                                         SqlDialect dialect) {
        // 分片开着时按 ShardSpec 展开建表（trade_order_0_0 … trade_order_1_1）；
        // 关着时订单表就是一张 trade_order —— 两种情况都由同一个 ddl() 生成，没有第二条代码路径。
        //
        // ★ #25-10：真分库打开时，这个数据源只是"库下标 0"那一个库，于是它不该再建
        //   库下标 1 的那两张分表（那两张会被第二个数据源建）。判据就是
        //   "分片开着 **且** 配了第二个数据源"—— 少任何一条都是历史形态。
        //   漏了这一步的症状很隐蔽：主库上多出两张**永远没人读写**的表，
        //   而"数据到底分布在几个库里"这件事从此要多一次人工核对才能回答。
        Integer shardDataSourceIndex =
                (shardingProperties.isEnabled() && shardingProperties.hasSecondDataSource()) ? 0 : null;
        TradeSchemaInitializer initializer = new TradeSchemaInitializer(tradeDataSource,
                properties.requireSchema(), shardingProperties.isEnabled() ? orderShardSpec : null,
                dialect, shardDataSourceIndex);
        if (properties.initSchemaOrDefault()) {
            initializer.initialize();
        } else {
            log.warn("tradehub.storage.init-schema=false：跳过建表，假设 {} 的 schema={} 下的表已存在",
                    dialect.id(), properties.requireSchema());
        }
        return initializer;
    }

    @Bean
    public JdbcOrderRepository orderRepository(JdbcUnitOfWork unitOfWork,
                                              TradeStorageProperties properties) {
        return new JdbcOrderRepository(unitOfWork, properties.requireSchema());
    }

    /**
     * 库存仓储 + 种子数据（{@code ON CONFLICT DO NOTHING}）。
     *
     * <p>参数里的 {@code initializer} <b>不被使用</b>，它存在的唯一目的是建立依赖顺序：
     * 建表必须早于播种。这一点与内存实现恰好相反 —— 那边是构造期覆盖写，
     * 因为内存 Map 每次重启都是空的，覆盖写没有副作用；
     * 而这里是真库，覆盖写会<b>把每次重启都变成一次库存重置</b>（见
     * {@link JdbcStockRepository#seedIfAbsent}）。所以同一份配置在两种装配下
     * 语义不同，而这件事必须是刻意的。
     */
    @Bean
    public JdbcStockRepository stockRepository(JdbcUnitOfWork unitOfWork,
                                               TradeStorageProperties properties,
                                               StockSeedProperties seedProperties,
                                               TradeSchemaInitializer initializer) {
        String schema = properties.requireSchema();
        JdbcStockRepository repository = new JdbcStockRepository(unitOfWork, schema);
        int inserted = 0;
        int kept = 0;
        for (Map.Entry<String, Integer> entry : seedProperties.seed().entrySet()) {
            if (repository.seedIfAbsent(entry.getKey(), entry.getValue())) {
                inserted++;
                log.info("库存种子写入（首次） sku={} total={}", entry.getKey(), entry.getValue());
            } else {
                kept++;
            }
        }
        if (kept > 0) {
            // 这条日志是"重启没有重置库存"的直接证据。没有它，验证持久化时
            // 只能靠对比两次查询的结果 —— 而那两次查询之间可能什么都没发生。
            log.info("库存种子 {} 个已存在、保持现有预扣量未重置", kept);
        }
        if (seedProperties.seed().isEmpty()) {
            log.warn("没有配置任何库存种子（tradehub.stock.seed），下单会因 SKU_NOT_FOUND 全部回滚");
        }
        return repository;
    }

    @Bean
    public JdbcLocalTransactionLog localTransactionLog(JdbcUnitOfWork unitOfWork,
                                                       TradeStorageProperties properties,
                                                       Clock tradeClock) {
        // 带 Clock：裁决记录的时间戳要能被测试固定住（与内存实现同一理由）。
        return new JdbcLocalTransactionLog(unitOfWork, properties.requireSchema(), tradeClock);
    }

    /**
     * 商品仓储（PG 实现）+ 种子数据（{@code ON CONFLICT DO NOTHING}）。
     *
     * <p>Bean 名固定为 {@code productRepository}，理由与内存侧完全相同：
     * 缓存装饰器用 {@code @Qualifier("productRepository")} 找"被包装者"。
     *
     * <p>种子用 {@code DO NOTHING} 而不是 upsert：这个应用会被重启很多次，
     * 而"每次重启都把商品表重置一遍"会让缓存命中率凭空变化 ——
     * 那种"重启治好了问题"的现象最难查，因为它在重启后就消失了。
     *
     * <p>参数 {@code initializer} 不被使用，它存在的唯一目的是建立依赖顺序：
     * 建表必须早于播种（与上面的库存仓储同一写法，那里的注释解释了为什么不写
     * {@code @DependsOn("...")} 字符串）。
     */
    @Bean
    public JdbcProductRepository productRepository(JdbcUnitOfWork unitOfWork,
                                                   TradeStorageProperties properties,
                                                   ProductSeedProperties seedProperties,
                                                   TradeSchemaInitializer initializer) {
        JdbcProductRepository repository =
                new JdbcProductRepository(unitOfWork, properties.requireSchema());
        int count = seedProperties.countOrDefault();
        String prefix = seedProperties.prefixOrDefault();
        int inserted = 0;
        for (int i = 0; i < count; i++) {
            if (repository.seedIfAbsent(ProductSeed.at(prefix, i))) {
                inserted++;
            }
        }
        if (inserted > 0) {
            log.info("商品种子首次写入 {} 条（前缀 {}，编号 0000..{}）", inserted, prefix,
                    String.format("%04d", count - 1));
        }
        if (count > 0 && inserted < count) {
            // 与库存那条日志同一目的：它是"重启没有重置数据"的直接证据。
            log.info("商品种子 {} 条已存在、保持现有内容未重置", count - inserted);
        }
        if (count == 0) {
            log.warn("没有预置任何商品（tradehub.product.seed-count=0），"
                    + "/api/products 会全部返回「商品不存在」");
        }
        return repository;
    }

    /**
     * 商品目录（分页浏览）。
     *
     * <p>它<b>不被缓存装饰器包住</b>，也不与 {@code productRepository} 共用 Bean 名 ——
     * 理由见 {@link com.tradehub.domain.product.ProductCatalog} 的类注释：
     * 分页查询没有可缓存的 key，混进详情端口会让缓存里堆满永不再命中的条目。
     */
    @Bean
    public JdbcProductCatalog productCatalog(JdbcUnitOfWork unitOfWork,
                                             TradeStorageProperties properties) {
        return new JdbcProductCatalog(unitOfWork, properties.requireSchema());
    }

    @Bean
    public JdbcCouponHoldRepository couponHoldRepository(JdbcUnitOfWork unitOfWork,
                                                         TradeStorageProperties properties) {
        return new JdbcCouponHoldRepository(unitOfWork, properties.requireSchema());
    }

    /**
     * 库存流水（PG 实现，#25-6）。
     *
     * <p>它必须与 {@code stockRepository} 同源（同一个 {@link JdbcUnitOfWork}）：
     * "余额 + 流水同生共死"在物理上意味着<b>同一条连接</b>。两者都由上面那个
     * unitOfWork 提供连接，所以这件事是结构上成立的，不靠约定 ——
     * 与 {@code localMessageStore} 的理由完全相同。
     */
    @Bean
    public JdbcStockJournal stockJournal(JdbcUnitOfWork unitOfWork, TradeStorageProperties properties) {
        return new JdbcStockJournal(unitOfWork, properties.requireSchema());
    }

    /**
     * 账本取数（PG 实现，#25-6）：对账任务的输入口。
     *
     * <p>它直接读六张表，不复用六个仓储 —— 因为端口上刻意没有"列全表"这个动作
     * （见 {@link JdbcLedgerSnapshotSource} 的类注释）。依赖 {@link TradeSchemaInitializer}
     * 只是为了建立顺序：表必须先建好，取数才可能成功。
     */
    @Bean
    public JdbcLedgerSnapshotSource ledgerSnapshotSource(JdbcUnitOfWork unitOfWork,
                                                         TradeStorageProperties properties,
                                                         TradeSchemaInitializer initializer) {
        return new JdbcLedgerSnapshotSource(unitOfWork, properties.requireSchema());
    }

    /**
     * 本地消息表（PG 实现）。
     *
     * <p>它必须与 {@code orderRepository} 同源：下单事务往它里面写 {@code INIT} 记录，
     * 而"同一个事务"在物理上意味着<b>同一条连接</b>。两者都由上面那个
     * {@link JdbcUnitOfWork} 提供连接，所以这件事是结构上成立的，不靠约定。
     *
     * <p>注入 {@code Clock} 而不是直接 {@code Instant.now()}：重投退避的断言要能把
     * "现在几点"钉住，否则测试只能写成"大约在 5 秒后"这种抓不到差一错误的区间断言。
     */
    @Bean
    public JdbcLocalMessageStore localMessageStore(JdbcUnitOfWork unitOfWork,
                                                   TradeStorageProperties properties,
                                                   Clock tradeClock) {
        return new JdbcLocalMessageStore(unitOfWork, properties.requireSchema(), tradeClock);
    }
}
