package com.tradehub.app.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tradehub.app.ledger.InMemoryLedgerSnapshotSource;
import com.tradehub.app.ledger.LedgerSnapshotSource;
import com.tradehub.app.ledger.ReconciliationTask;
import com.tradehub.app.mq.local.LocalMessageRelay;
import com.tradehub.app.mq.local.LocalMessageSweeper;
import com.tradehub.app.order.CouponNotificationConsumer;
import com.tradehub.app.order.OrderLifecycleService;
import com.tradehub.app.order.OrderPlacementService;
import com.tradehub.app.order.OrderTimeoutCloseConsumer;
import com.tradehub.app.order.OrderTimeoutCloseService;
import com.tradehub.app.order.OrderTimeoutSchedule;
import com.tradehub.app.order.OrderTransactionExecutor;
import com.tradehub.app.order.StockNotificationConsumer;
import com.tradehub.app.order.TradeTopics;
import com.tradehub.app.product.InMemoryProductCatalog;
import com.tradehub.app.product.ProductSeed;
import com.tradehub.app.product.ProductSeedProperties;
import com.tradehub.app.storage.InMemoryCouponHoldRepository;
import com.tradehub.app.storage.InMemoryLocalMessageStore;
import com.tradehub.app.storage.InMemoryLocalTransactionLog;
import com.tradehub.app.storage.InMemoryOrderRepository;
import com.tradehub.app.storage.InMemoryProductRepository;
import com.tradehub.app.storage.InMemoryStockJournal;
import com.tradehub.app.storage.InMemoryStockRepository;
import com.tradehub.app.tx.InMemoryUnitOfWork;
import com.tradehub.domain.ledger.ReconciliationService;
import com.tradehub.domain.ledger.StockJournal;
import com.tradehub.domain.cache.DistributedLock;
import com.tradehub.domain.mq.DelayLevel;
import com.tradehub.domain.mq.LocalMessageStore;
import com.tradehub.domain.mq.LocalTransactionLog;
import com.tradehub.domain.mq.MessagePublisher;
import com.tradehub.domain.mq.MessageSubscriber;
import com.tradehub.domain.mq.RetryPolicy;
import com.tradehub.domain.order.OrderNoGenerator;
import com.tradehub.domain.order.OrderRepository;
import com.tradehub.domain.promo.CouponHoldRepository;
import com.tradehub.domain.product.ProductCatalog;
import com.tradehub.domain.stock.StockGate;
import com.tradehub.domain.stock.StockRepository;
import com.tradehub.domain.tx.UnitOfWork;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;
import java.time.Duration;
import java.time.ZoneId;
import java.util.Map;

/**
 * 下单链路的装配。<b>与 MQ 的具体实现完全无关</b> —— 它只依赖
 * {@link MessagePublisher} / {@link MessageSubscriber} 两个端口，
 * 所以同一套装配在"进程内总线"和"真 RocketMQ"两种模式下逐字不变。
 *
 * <h2>为什么这层装配要与 {@link TradeMqConfiguration} 分开</h2>
 * 合并成一个类会诱使人在仓库实现上直接写上 {@code @ConditionalOnProperty(火箭mq开关)} ——
 * 于是"换成真 broker"这件事就同时意味着"换掉存储"。这两件事的变更理由完全不同
 * （前者是部署环境，后者是持久化选型），耦在一起之后，
 * 想单独把存储换成 PG 就必须先起一个 broker，反之亦然。
 *
 * <h2>Bean 数量刻意保持最少</h2>
 * 这里没有 "OrderService / OrderManager / OrderHelper" 那样的分层。
 * 一个用例（下单）只需要三样东西：一个执行器（本地事务）、一个用例服务、两个消费者。
 * 每多一层转发，就多一个"逻辑到底写在哪一层"的疑问，而答案通常会漂移。
 *
 * <p>超时关单（#25-4）又加了三个：一个占用仓储、一个关单用例、一个延迟消息消费者。
 * "关单"与"下单"是两条独立的链路，它们共享的只有仓储与状态机 ——
 * 所以这里分开摆，而不是塞进一个 {@code OrderService} 里让两条链路互相看见对方的细节。
 *
 * <p>本地消息表（#25-5）再加四个：一个表、一个重投策略、一个中继、一个扫描器。
 * 它们同样不属于"下单链路"本身 —— 下单链路只是往表里写一条记录，
 * 投递由中继独立完成。这个切分让"投递失败怎么办"变成一个可以被单独测试、
 * 单独观测、单独换掉（换 PG、换多副本）的话题。
 */
@Configuration
@EnableConfigurationProperties({StockSeedProperties.class, OrderTimeoutProperties.class,
        ProductSeedProperties.class})
public class TradeOrderConfiguration {

    private static final Logger log = LoggerFactory.getLogger(TradeOrderConfiguration.class);

    /** 订单号分片规格：2 库 × 2 表。单机演示够用，改这个值不影响订单号对外格式。 */
    private static final OrderNoGenerator.ShardSpec SHARD_SPEC = new OrderNoGenerator.ShardSpec(2, 2);

    // ------------------------------------------------------------------
    // 存储（内存实现；PG 实现在 TradeStorageConfiguration，#25-5c）
    //
    // 这一整组都按 tradehub.storage.enabled 反向条件化：打开 PG 时它们必须全部消失，
    // 否则两个 OrderRepository 会同时存在，注入点会以 NoUniqueBeanDefinitionException
    // 失败 —— 那个报错信息不会告诉你"是两台存储同时开着"，只会说"找到 2 个候选 Bean"。
    // ------------------------------------------------------------------

    /**
     * 事务边界（内存实现：透传）。
     *
     * <p>它与下面的仓储<b>必须一起被条件化</b>：真 PG 装配下必须换成
     * {@code JdbcUnitOfWork}，否则执行器会读到 {@code atomic()==false} 而走补偿分支 ——
     * 于是"以为在测 PG 同事务，实际全走显式补偿"，而这在功能上看不出区别，
     * 只有并发与崩溃场景才会露出来（那是本地最难复现的两类场景）。
     */
    @Bean
    @ConditionalOnProperty(name = "tradehub.storage.enabled", havingValue = "false", matchIfMissing = true)
    public UnitOfWork unitOfWork() {
        return new InMemoryUnitOfWork();
    }

    @Bean
    @ConditionalOnProperty(name = "tradehub.storage.enabled", havingValue = "false", matchIfMissing = true)
    public InMemoryOrderRepository orderRepository() {
        return new InMemoryOrderRepository();
    }

    /**
     * 库存仓储 + 种子数据。
     *
     * <p>种子在这里一次性写入，是为了让"库存不足"这条分支在联调时可以被<b>手工触发</b>：
     * 下 101 单就会看到第 101 单回滚，而不用去改代码造数据。
     * 一个只能在单测里触发的错误分支，上线时基本等于没验过。
     */
    @Bean
    @ConditionalOnProperty(name = "tradehub.storage.enabled", havingValue = "false", matchIfMissing = true)
    public InMemoryStockRepository stockRepository(StockSeedProperties seedProperties) {
        InMemoryStockRepository repository = new InMemoryStockRepository();
        for (Map.Entry<String, Integer> entry : seedProperties.seed().entrySet()) {
            repository.seed(entry.getKey(), entry.getValue(), 0);
            log.info("库存种子写入 sku={} total={}", entry.getKey(), entry.getValue());
        }
        if (seedProperties.seed().isEmpty()) {
            log.warn("没有配置任何库存种子（tradehub.stock.seed），下单会因 SKU_NOT_FOUND 全部回滚");
        }
        return repository;
    }

    /**
     * 商品仓储（内存实现）+ 种子数据。
     *
     * <p>Bean 名固定为 {@code productRepository}：{@code ProductCacheConfiguration} 里的
     * 缓存装饰器要用 {@code @Qualifier("productRepository")} 拿到"被包装者"，
     * 而这个名字是两种存储装配之间唯一的约定 —— 改成别的名字，装饰器就会变成自己注入自己。
     *
     * <p>种子是<b>生成</b>的（{@code ProductSeed}）而不是写在这里的一大串配置，理由见
     * {@link ProductSeed}：几百条商品写进 YAML 没人会读，也没人会核对。
     * 只留"数量 + 前缀"两个参数，一样可复现，而且报告里贴两行就够了。
     */
    @Bean
    @ConditionalOnProperty(name = "tradehub.storage.enabled", havingValue = "false", matchIfMissing = true)
    public InMemoryProductRepository productRepository(ProductSeedProperties seedProperties) {
        InMemoryProductRepository repository = new InMemoryProductRepository();
        int count = seedProperties.countOrDefault();
        String prefix = seedProperties.prefixOrDefault();
        for (int i = 0; i < count; i++) {
            repository.seed(ProductSeed.at(prefix, i));
        }
        if (count == 0) {
            log.warn("没有预置任何商品（tradehub.product.seed-count=0），"
                    + "/api/products 会全部返回「商品不存在」—— 读路径压测需要把商品分布配出来");
        } else {
            log.info("商品种子写入 {} 条（前缀 {}，编号 0000..{}）", count, prefix,
                    String.format("%04d", count - 1));
        }
        return repository;
    }

    @Bean
    @ConditionalOnProperty(name = "tradehub.storage.enabled", havingValue = "false", matchIfMissing = true)
    public ProductCatalog productCatalog(InMemoryProductRepository productRepository) {
        // 快照在装配期取一次：内存装配下商品是启动时一次性播种的，之后不会再变。
        // 若将来支持动态上下架，这里要改成每次按需读（代价是一次 Map 遍历，无关紧要）。
        return new InMemoryProductCatalog(productRepository.snapshot());
    }

    @Bean
    @ConditionalOnProperty(name = "tradehub.storage.enabled", havingValue = "false", matchIfMissing = true)
    public LocalTransactionLog localTransactionLog() {
        return new InMemoryLocalTransactionLog();
    }

    /**
     * 本地消息表（#25-5）。
     *
     * <p>它必须与订单仓储在<b>同一个装配层</b>被创建：下单事务要往它里面写一条 {@code INIT}
     * 记录，中继要从它里面捞出到期记录 —— 两个调用方各自持有一份就永远不会互相看见，
     * 而症状是"下单成功却一直等不到关单"，没有任何报错。
     *
     * <p>返回类型写具体类而不是端口 {@link LocalMessageStore}：自检端点要列举表内容
     * （{@code snapshot()}），那是内存实现才有的能力 —— 按端口声明会让它在注入时
     * {@code NoSuchBeanDefinitionException}（这个坑在下面的 {@code localTransactionExecutor} 上
     * 已经踩过一次，见那段注释）。#25-5c 起自检端点已改为按端口注入 + {@code instanceof}
     * 判定"能否列举"，所以换 PG 实现时这里不再需要跟着改。
     */
    @Bean
    @ConditionalOnProperty(name = "tradehub.storage.enabled", havingValue = "false", matchIfMissing = true)
    public InMemoryLocalMessageStore localMessageStore(Clock tradeClock) {
        return new InMemoryLocalMessageStore(tradeClock);
    }

    /**
     * 优惠占用仓储。
     *
     * <p>它必须与订单仓储在<b>同一个装配层</b>被创建，而不是在营销消费者里 {@code new} 一个：
     * 占用是"下单侧写入、关单侧读出"的共享状态，两个消费者各自持有一份就永远不会互相看见，
     * 而症状是"关单时查不到占用 → 静默跳过 → 券被永久占住"，没有任何报错。
     */
    @Bean
    @ConditionalOnProperty(name = "tradehub.storage.enabled", havingValue = "false", matchIfMissing = true)
    public InMemoryCouponHoldRepository couponHoldRepository() {
        return new InMemoryCouponHoldRepository();
    }

    /**
     * 库存流水（#25-6）。
     *
     * <p>它必须与库存仓储在<b>同一个装配层</b>被创建，理由与优惠占用完全相同：
     * 余额在"下单侧"被改，流水也在"下单侧"被写；逐笔对账在"对账任务"里读它。
     * 两个调用方各自持有一份就永远不会互相看见，而症状是"逐笔对账里每个订单都没有流水"
     * —— 差异率会一下跳到接近 100%，看起来像对账坏了，实际是装配错了。
     */
    @Bean
    @ConditionalOnProperty(name = "tradehub.storage.enabled", havingValue = "false", matchIfMissing = true)
    public InMemoryStockJournal stockJournal() {
        return new InMemoryStockJournal();
    }

    /**
     * 内存装配下的账本取数（#25-6）。
     *
     * <p>它把六个内存仓库的 {@code snapshot()} 拼成一份账本快照。返回类型写具体类
     * 是为了让"它确实只服务于内存装配"这件事在代码里成立；装配条件是
     * {@code storage.enabled=false}，与它依赖的六个 Bean 完全一致。
     */
    @Bean
    @ConditionalOnProperty(name = "tradehub.storage.enabled", havingValue = "false", matchIfMissing = true)
    public InMemoryLedgerSnapshotSource ledgerSnapshotSource(InMemoryOrderRepository orderRepository,
                                                             InMemoryStockRepository stockRepository,
                                                             InMemoryCouponHoldRepository couponHoldRepository,
                                                             InMemoryLocalTransactionLog localTransactionLog,
                                                             InMemoryLocalMessageStore localMessageStore,
                                                             InMemoryStockJournal stockJournal) {
        return new InMemoryLedgerSnapshotSource(orderRepository, stockRepository, couponHoldRepository,
                localTransactionLog, localMessageStore, stockJournal);
    }

    // ------------------------------------------------------------------
    // 本地消息表（#25-5）：重投策略、中继、定时扫描
    // ------------------------------------------------------------------

    /**
     * 重投退避策略。
     *
     * <p>把它装配成一个 Bean 而不是在两处各读一次配置，是为了消掉一个会漂移的隐患：
     * 每条消息会把 {@code maxAttempts} <b>固化进自己</b>（{@link com.tradehub.domain.mq.LocalMessage} 的
     * 设计要点），而中继用它来决定"还能试几次"。若两边各写一份配置，
     * 一次手滑就会得到"消息以为自己有 5 次、中继按 3 次判死"这种要靠读代码才能解释的行为。
     */
    @Bean
    public RetryPolicy localMessageRetryPolicy(
            @Value("${tradehub.local-message.max-attempts:5}") int maxAttempts,
            @Value("${tradehub.local-message.initial-backoff-ms:5000}") long initialBackoffMillis,
            @Value("${tradehub.local-message.max-backoff-ms:300000}") long maxBackoffMillis,
            @Value("${tradehub.local-message.multiplier:2.0}") double multiplier) {
        // 校验在 RetryPolicy 的紧凑构造器里：非法值（maxAttempts=0、退避为负、倍数<1）
        // 直接让应用启动失败 —— 这些值出错时的表现是"投递诡异但日志正常"，只能靠启动期拦住。
        return new RetryPolicy(maxAttempts, Duration.ofMillis(initialBackoffMillis),
                Duration.ofMillis(maxBackoffMillis), multiplier);
    }

    /**
     * 关单消息的规格与观测入口（#25-5）。
     *
     * <p>延迟档位在这里被"取出并校验"（而不是在业务对象内部读配置）：
     * 装配期拿到的是一个已经确认合法的 int，于是业务对象只需做一次防御性校验，
     * 不需要认识 Spring 的配置体系 —— 但同时<b>它自己也会再校验一次</b>，
     * 因为"配置层守住了"与"任何人都不会传错"是两件事（测试、将来的第二个调用方都绕过配置层）。
     *
     * <p>返回类型是具体类：自检端点通过 {@link OrderPlacementService} 间接读它的
     * {@code stats()}，而它是<b>从消息表里算</b>出来的当前状态，不是历史计数器
     * （理由见 {@link OrderTimeoutSchedule} 的类注释）。
     */
    @Bean
    public OrderTimeoutSchedule orderTimeoutSchedule(ObjectMapper objectMapper,
                                                     OrderTimeoutProperties timeoutProperties,
                                                     RetryPolicy localMessageRetryPolicy,
                                                     LocalMessageStore localMessageStore) {
        return new OrderTimeoutSchedule(objectMapper, timeoutProperties.requireValidDelayLevel(),
                localMessageRetryPolicy.maxAttempts(), localMessageStore);
    }

    /**
     * 本地消息表的中继：<b>全工程唯一会发关单消息的地方</b>。
     *
     * <p>批大小做成配置（默认 200）是因为"一轮扫描有界"这件事在积压时会决定系统的形态：
     * 上限太小 → 积压清得慢；太大 → 一轮扫描长时间占着线程，且 broker 被一次打太多。
     * 它同时被暴露在自检端点上：{@code selected} 长期等于 {@code batchSize}
     * 就是"积压已经超过单批容量"的直接证据。
     */
    @Bean
    public LocalMessageRelay localMessageRelay(LocalMessageStore localMessageStore,
                                               MessagePublisher publisher,
                                               RetryPolicy localMessageRetryPolicy,
                                               Clock tradeClock,
                                               @Value("${tradehub.local-message.batch-size:200}") int batchSize) {
        return new LocalMessageRelay(localMessageStore, publisher, localMessageRetryPolicy, tradeClock, batchSize);
    }

    /**
     * 定时补偿扫描器（缺了它，整张表就只是一张"记录了该发什么的表"，没人来按按钮）。
     *
     * <p>可以整体关掉（{@code tradehub.local-message.sweep-enabled=false}）：
     * 单测里若只关心"下单那一刻投递成功了没有"，一个每 5 秒插一脚的扫描器会让断言多一个变量。
     * 默认开着 —— 一个默认关闭的补偿机制，等于一个不存在的补偿机制。
     */
    @Bean
    @ConditionalOnProperty(name = "tradehub.local-message.sweep-enabled",
            havingValue = "true", matchIfMissing = true)
    public LocalMessageSweeper localMessageSweeper(LocalMessageRelay localMessageRelay, Clock tradeClock) {
        return new LocalMessageSweeper(localMessageRelay, tradeClock);
    }

    // ------------------------------------------------------------------
    // 对账（#25-6）：六本账交叉验证。它与中间件无关 —— 只读仓储，且两种存储装配下都一样工作。
    // ------------------------------------------------------------------

    /**
     * 对账服务（纯函数）。
     *
     * <p>主题名在这里被"取出并注入"，而不是在服务里写死常量：
     * 主题名是<b>跨系统契约</b>，它变化时应该只有一处改（{@link TradeTopics}），
     * 而对账服务不该是那一处。缺了它，对账就分不清哪种消息代表"关单意图"，
     * 那一门账会静默变空 —— 所以服务的构造器会拒绝空主题。
     */
    @Bean
    public ReconciliationService reconciliationService() {
        return new ReconciliationService(TradeTopics.ORDER_TIMEOUT);
    }

    /**
     * 定时对账任务。
     *
     * <p><b>默认开启</b>：一个默认关闭的对账与没有对账是同一件事
     * （与 {@code LocalMessageSweeper} 同一条准则）。单测里若只关心"下单那一刻的账"，
     * 可以把 {@code tradehub.reconciliation.enabled=false} 关掉，避免一个每分钟插一脚的任务
     * 让断言多一个变量。
     *
     * <p>依赖 {@link LedgerSnapshotSource}，它由存储装配层提供（内存 / PG 各一份、互斥），
     * 所以本 Bean 在两种装配下都能拿到恰好一份取数口。
     */
    @Bean
    @ConditionalOnProperty(name = "tradehub.reconciliation.enabled",
            havingValue = "true", matchIfMissing = true)
    public ReconciliationTask reconciliationTask(LedgerSnapshotSource ledgerSnapshotSource,
                                                 ReconciliationService reconciliationService,
                                                 Clock tradeClock) {
        return new ReconciliationTask(ledgerSnapshotSource, reconciliationService, tradeClock);
    }

    // ------------------------------------------------------------------
    // 下单链路
    // ------------------------------------------------------------------

    /**
     * 分片规格作为 Bean 暴露（#25-7）。
     *
     * <p>它本来是这里的 {@code private static final}，只喂给 {@link #orderNoGenerator()}。
     * 分片接入之后它有了<b>第二个读者</b>：{@code ShardingDataSourceConfiguration} 要用它
     * 推导路由规则（分几个库、每库几张表）。
     *
     * <p>所以它必须是一个 Bean 而不是两处各写一份常量 —— 订单号里的"分片基因"与
     * 运行时路由必须出自同一份规格。两份规格漂移的后果不是报错，而是
     * <b>订单被静默写进错误的分片</b>：写入成功，按订单号也查得回来
     * （路由用的是同一份错规则），只有按用户查订单时会莫名其妙地少数据。
     */
    @Bean
    public OrderNoGenerator.ShardSpec orderShardSpec() {
        return SHARD_SPEC;
    }

    @Bean
    public OrderNoGenerator orderNoGenerator() {
        // 进程内自增序列：单实例够用。多实例部署必须换成 Redis INCR（见 OrderNoGenerator 注释），
        // 否则同一毫秒内两个实例会生成相同订单号。
        return OrderNoGenerator.forSingleInstance(SHARD_SPEC);
    }

    @Bean
    public Clock tradeClock() {
        return Clock.system(ZoneId.of("Asia/Shanghai"));
    }

    /**
     * 本地事务执行器。它<b>同时</b>是：
     * <ul>
     *   <li>事务消息的回调目标（{@code execute} / {@code check}）；</li>
     *   <li>下单链路的真正业务实现（写库存、写关单消息、写订单、记裁决）。</li>
     * </ul>
     * 把两件事放在同一个对象上不是偷懒：回查必须能只凭订单号复原裁决，
     * 而裁决正是这个对象写的。拆成两个类之后，"谁写的日志、谁来回查"
     * 就变成了一个需要靠注释维持的约定。
     *
     * <p>{@code orderTimeoutSchedule} 是 #25-5 加的：关单消息必须与订单落在<b>同一条本地事务</b>里，
     * 而"同一条事务"这件事在物理上的落点就是<b>同一个方法体</b>。
     * 所以入表动作只能发生在这里，不能在下单用例里（那里已经在事务之外了）。
     *
     * <p>{@code unitOfWork} 是 #25-5c 加的，它决定执行器走哪条写入路径
     * （{@code atomic()==true} → 一个事务失败即整体回滚；{@code false} → 显式补偿）。
     * 所以它必须与仓储实现<b>同源</b>：谁提供仓储，谁就提供匹配的事务边界。
     *
     * <p>⚠️ 返回类型写具体类 {@link OrderTransactionExecutor} 而不是端口
     * {@code LocalTransactionExecutor}：{@code @Bean} 方法的 Bean 类型由<b>声明返回类型</b>决定，
     * 写成端口之后 {@code TradeDiagnosticsController} 按具体类型注入就会
     * {@code NoSuchBeanDefinitionException} —— 而 {@code ObjectProvider<LocalTransactionExecutor>}
     * 那边的注入照样正常，于是故障只在一个角落里出现，很难联想到是装配写法的问题。
     */
    @Bean
    public OrderTransactionExecutor localTransactionExecutor(OrderRepository orderRepository,
                                                             StockRepository stockRepository,
                                                             LocalTransactionLog transactionLog,
                                                             StockJournal stockJournal,
                                                             UnitOfWork unitOfWork,
                                                             Clock tradeClock,
                                                             OrderTimeoutSchedule orderTimeoutSchedule,
                                                             StockGate stockGate) {
        return new OrderTransactionExecutor(orderRepository, stockRepository, transactionLog, stockJournal,
                unitOfWork, tradeClock, orderTimeoutSchedule, stockGate);
    }

    @Bean
    public OrderPlacementService orderPlacementService(MessagePublisher publisher,
                                                       OrderNoGenerator orderNoGenerator,
                                                       OrderRepository orderRepository,
                                                       LocalTransactionLog transactionLog,
                                                       ObjectMapper objectMapper,
                                                       OrderTimeoutSchedule orderTimeoutSchedule,
                                                       LocalMessageRelay localMessageRelay) {
        return new OrderPlacementService(publisher, orderNoGenerator, orderRepository,
                transactionLog, objectMapper, orderTimeoutSchedule, localMessageRelay);
    }

    /**
     * 超时关单用例。
     *
     * <p>⚠️ 返回类型仍然是具体类：{@code @Bean} 方法的 Bean 类型由声明返回类型决定，
     * 这个坑在 {@link #localTransactionExecutor} 上已经踩过一次（见那段注释）。
     * 这里 DiagnosticsController 同样要按具体类型注入它的 {@code stats()} 与 {@code recentCloses()}。
     */
    @Bean
    public OrderTimeoutCloseService orderTimeoutCloseService(OrderRepository orderRepository,
                                                             StockRepository stockRepository,
                                                             CouponHoldRepository couponHoldRepository,
                                                             StockJournal stockJournal,
                                                             UnitOfWork unitOfWork,
                                                             Clock tradeClock,
                                                             StockGate stockGate) {
        return new OrderTimeoutCloseService(orderRepository, stockRepository,
                couponHoldRepository, stockJournal, unitOfWork, tradeClock, stockGate);
    }

    /**
     * 订单生命周期用例（支付 / 取消 / 发货 / 确认收货）。
     *
     * <p>{@code DistributedLock} 用 {@link ObjectProvider} 取而不是直接注入：
     * 那个 Bean 只在 {@code tradehub.cache.enabled=true} 时存在（它本来是给缓存单飞用的）。
     * 直接注入会让"默认装配（缓存关着）下应用起不来"—— 而支付/取消的正确性
     * 从来不依赖那把锁（CAS 才是裁决点，见 {@link OrderLifecycleService} 的类注释）。
     * 拿不到就传 null，服务会如实记录 {@code lockAvailable=false}。
     */
    @Bean
    public OrderLifecycleService orderLifecycleService(OrderRepository orderRepository,
                                                       StockRepository stockRepository,
                                                       StockJournal stockJournal,
                                                       StockGate stockGate,
                                                       UnitOfWork unitOfWork,
                                                       ObjectProvider<DistributedLock> orderLockProvider,
                                                       Clock tradeClock) {
        return new OrderLifecycleService(orderRepository, stockRepository, stockJournal, stockGate,
                unitOfWork, orderLockProvider.getIfAvailable(), tradeClock);
    }

    // ------------------------------------------------------------------
    // 下游消费者
    // ------------------------------------------------------------------

    @Bean
    public StockNotificationConsumer stockNotificationConsumer(OrderRepository orderRepository,
                                                               MessageSubscriber subscriber) {
        return new StockNotificationConsumer(orderRepository, subscriber);
    }

    @Bean
    public CouponNotificationConsumer couponNotificationConsumer(OrderRepository orderRepository,
                                                                 CouponHoldRepository couponHoldRepository,
                                                                 MessageSubscriber subscriber) {
        return new CouponNotificationConsumer(orderRepository, couponHoldRepository, subscriber);
    }

    /**
     * 超时关单消费者：订阅 {@link TradeTopics#ORDER_TIMEOUT} 的独立消费组。
     *
     * <p>它注册的订阅是<b>延迟投递</b>的落点，所以它必须与下游两个消费者同时装配 ——
     * 少装配它不会有任何报错，只会表现为"订单到了 30 分钟还在待支付、库存一直被占着"。
     * 这类"缺一个消费者"的故障在日志里是静默的（消息被投递到无人订阅的主题），
     * 所以自检端点会把它的 {@code receivedCount} 打出来。
     */
    @Bean
    public OrderTimeoutCloseConsumer orderTimeoutCloseConsumer(OrderTimeoutCloseService closeService,
                                                              MessageSubscriber subscriber,
                                                              ObjectMapper objectMapper) {
        return new OrderTimeoutCloseConsumer(closeService, subscriber, objectMapper);
    }
}
