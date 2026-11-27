package com.tradehub.app.web;

import com.tradehub.app.cache.CachingProductRepository;
import com.tradehub.app.config.ObjectStorageProperties;
import com.tradehub.app.ledger.ReconciliationTask;
import com.tradehub.app.mq.inprocess.InProcessMessageBus;
import com.tradehub.app.mq.local.LocalMessageRelay;
import com.tradehub.app.mq.local.LocalMessageSweeper;
import com.tradehub.app.order.CouponNotificationConsumer;
import com.tradehub.app.order.OrderPlacementService;
import com.tradehub.app.order.OrderTimeoutCloseConsumer;
import com.tradehub.app.order.OrderTimeoutCloseService;
import com.tradehub.app.order.OrderTransactionExecutor;
import com.tradehub.app.order.StockNotificationConsumer;
import com.tradehub.app.storage.InMemoryCouponHoldRepository;
import com.tradehub.app.storage.InMemoryLocalMessageStore;
import com.tradehub.app.storage.InMemoryLocalTransactionLog;
import com.tradehub.app.storage.InMemoryOrderRepository;
import com.tradehub.app.storage.InMemoryStockRepository;
import com.tradehub.app.storage.jdbc.JdbcCouponHoldRepository;
import com.tradehub.app.storage.jdbc.JdbcOrderRepository;
import com.tradehub.app.storage.object.InMemoryObjectStorage;
import com.tradehub.common.api.R;
import com.tradehub.domain.ledger.ReconciliationReport;
import com.tradehub.domain.mq.DelayLevel;
import com.tradehub.domain.mq.LocalMessageStore;
import com.tradehub.domain.mq.LocalTransactionLog;
import com.tradehub.domain.mq.MessagePublisher;
import com.tradehub.domain.order.OrderRecord;
import com.tradehub.domain.order.OrderRepository;
import com.tradehub.domain.product.ProductLocalCache;
import com.tradehub.domain.product.ProductRemoteCache;
import com.tradehub.domain.product.ProductRepository;
import com.tradehub.domain.promo.CouponHoldRepository;
import com.tradehub.domain.stock.StockDomainService.SkuStock;
import com.tradehub.domain.stock.StockRepository;
import com.tradehub.domain.storage.ObjectStorage;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 交易链路的自检端点（半消息模型的"黑匣子")。
 *
 * <h2>为什么事务消息比其它功能更需要这个端点</h2>
 * 失败的时候，事务消息的每一段都会<b>安静地</b>结束：
 * <pre>
 *   本地事务回滚了      → 接口返回"库存不足"，看起来一切正常
 *   回查一直 UNKNOWN    → 没有任何报错，只有半消息在 broker 上慢慢过期
 *   提交了但下游没收到  → 日志里只有一条 INFO，和"正常下单"长得一样
 * </pre>
 * 只看接口返回值和应用日志，这三种情况与"成功"无法区分。
 * 而它们各自的修法完全不同（改库存、修回查数据源、查消费组）。
 * 所以这里把三段状态一次性摊开：
 * <ol>
 *   <li><b>执行器统计</b> —— 提交/回滚/补偿/回查各多少次。回查次数持续增长而提交数不增长，
 *       就是"回查查不到记录"的直接证据；</li>
 *   <li><b>本地事务日志</b> —— 回查的唯一数据源。它的内容决定了每一条悬着的半消息的结局；</li>
 *   <li><b>下游消费幂等表</b> —— 消息到底有没有到达、有没有被重复投递。
 *       同时暴露<b>可见性违规次数</b>：这个数不为 0 就说明半消息机制被破坏了。</li>
 * </ol>
 *
 * <h2>为什么不放在 actuator 里</h2>
 * actuator 的 health 是给编排系统（K8s 探针）看的，语义必须稳定且机器可判定；
 * 这里返回的是业务明细，是给人和联调脚本看的。两者的读者和变更频率都不同，
 * 混在一起的结局通常是"为了加一个排障字段而动了探针的判定逻辑"。
 *
 * <h2>#25-4 新增的第三组：超时关单</h2>
 * 延迟消息的失败比事务消息更不可见：它发生在<b>下单成功的 30 分钟之后</b>，
 * 那时下单链路的日志早就滚掉了。所以这里把三件事一起摊开：
 * <ol>
 *   <li><b>排单统计</b> —— {@code timeoutScheduleFailures > 0} 表示有订单的关单消息还没投出去，
 *       库存正被占着。注意从 #25-5 起这个数<b>从消息表里算</b>，所以它会自己变回来
 *       （重投成功后归零），而不是像计数器那样永远留着一次已经不再成立的失败；</li>
 *   <li><b>关单统计 + 最近留痕</b> —— 区分"真关了"与四种"没关的原因"（已支付 / 已终态 /
 *       CAS 失手 / 订单不存在）。把这四种合成一个"跳过"计数，就等于放弃了排障能力；</li>
 *   <li><b>占用表</b> —— 券的 {@code HELD} 条数是"还没还回去的占用"，
 *       关单之后它必须减少；它不减少就说明释放路径断了。</li>
 * </ol>
 *
 * <h2>#25-5 新增的第四组：本地消息表</h2>
 * 有了本地消息表之后，"消息有没有发出去"从一个<b>只存在于日志里的事件</b>，变成了一条
 * <b>可以查现状的记录</b>。这一组就是那张表的观测面，四样东西各有各的读者：
 * <pre>
 *   relay.byState   INIT 长期不降 = 投不出去（下游或 broker 有问题）
 *                   FAILED 增长    = 有业务意图永久丢失，必须有人去查（这是唯一的真告警）
 *                   CONFIRMED      = 已投出的累计（= 有多少单排上了自动关单）
 *   relay.*         投递/重投/判死/跳过的累计；skipped 高说明中继在多副本下互相抢（或有人在手工改库）
 *   sweeper         扫描器是否还活着（lastRunAt 原地不动 = 补偿停了）+ 是否在报错（failedRuns）
 *   messages        表内容快照（仅内存实现可列举）—— 排障时"看一眼那条记录到底停在哪"
 * </pre>
 * 少了 {@code sweeper} 这一格，"补偿停了"和"没有到期记录"在端点上完全一样 ——
 * 而那两件事的处置方式正相反（一个是抢修调度，一个是等着就行）。
 */
@RestController
@RequestMapping("/api/trade")
public class TradeDiagnosticsController {

    private static final String NOT_LISTABLE = "（当前存储实现不支持列举，请在库里按条件查询）";

    private final OrderTransactionExecutor transactionExecutor;
    private final LocalTransactionLog transactionLog;

    /**
     * 三个仓储按<b>端口</b>注入（#25-5c 起的改动）。
     *
     * <p>改之前它们写的是 {@code InMemory*} 具体类型 —— 那在内存装配下能跑，
     * 但 PG 装配下容器里根本没有这些 Bean，于是应用启动即
     * {@code NoSuchBeanDefinitionException}。而这个故障的表现极具误导性：
     * 它能编译、单测全绿，只在"打开 PG 开关"时炸，看起来像"PG 装配有问题"，
     * 实际是端点把内存实现写进了自己的类型签名里。
     *
     * <p>列举能力仍然只存在于内存实现上（{@code snapshot()} 是它们的便利方法，
     * 不在端口里 —— 端口是业务契约，"把全表倒出来"不属于业务契约）。
     * 所以下面用 {@code instanceof} 判定"能不能列举"：
     * <b>按端口注入 + 能力探测</b>，而不是"按实现注入"。
     */
    private final OrderRepository orderRepository;
    private final StockRepository stockRepository;
    private final CouponHoldRepository couponHoldRepository;
    private final StockNotificationConsumer stockConsumer;
    private final CouponNotificationConsumer promoConsumer;
    private final OrderPlacementService placementService;
    private final OrderTimeoutCloseService timeoutCloseService;
    private final OrderTimeoutCloseConsumer timeoutCloseConsumer;
    private final MessagePublisher publisher;

    /** 本地消息表的读取面（按端口注入：端点只用到"数一数"，不需要实现细节）。 */
    private final LocalMessageStore localMessageStore;
    private final LocalMessageRelay localMessageRelay;

    /**
     * 扫描器用 {@link ObjectProvider}：它由 {@code tradehub.local-message.sweep-enabled}
     * 条件装配，关掉时容器里没有这个 Bean。写成直接注入会让"关掉扫描器"和"应用起不来"
     * 变成同一件事 —— 而关掉扫描器是单测里的正常操作。
     */
    private final ObjectProvider<LocalMessageSweeper> localMessageSweeper;

    /**
     * 对账任务用 {@link ObjectProvider}：它由 {@code tradehub.reconciliation.enabled}
     * 条件装配，关掉时容器里没有这个 Bean。理由与扫描器相同 ——
     * 关掉定时对账是单测里的正常操作，不该让端点跟着起不来。
     */
    private final ObjectProvider<ReconciliationTask> reconciliationTask;

    /**
     * 商品读路径（多级缓存）。
     *
     * <p>仓储按<b>端口</b>注入：缓存打开时拿到的是装饰器，关掉时拿到的是裸仓储 ——
     * 同一个注入点，两种情况都能工作（这正是"缓存是装饰器"这个设计的顺带好处：
     * 端点不需要知道缓存存不存在）。
     *
     * <p>两级缓存用 {@link ObjectProvider}：{@code tradehub.cache.enabled=false} 时
     * 容器里<b>根本没有</b>这些 Bean（不是"有但不工作"），直接注入会让"关掉缓存"
     * 与"应用起不来"变成同一件事 —— 而那正是 A/B 对照实验要跑的那一臂。
     */
    private final ProductRepository productRepository;
    private final ObjectProvider<ProductLocalCache> productLocalCache;
    private final ObjectProvider<ProductRemoteCache> productRemoteCache;

    /**
     * 对象存储（#25-8：发票 / 售后凭证 / 对账文件）。
     *
     * <p>与上面几个条件装配的 Bean 不同，它<b>总是存在</b> —— 开关
     * {@code tradehub.object-storage.enabled} 决定的是"真 MinIO 还是进程内替身"，
     * 不是"有没有这个能力"。所以直接注入，不用 {@link ObjectProvider}。
     *
     * <p>{@code properties} 一起注入只为了在端点上回答"现在是哪一臂"：
     * 替身签出来的是 {@code memory://} 占位串，不把这件事说出来，
     * 排障的人会去 MinIO 侧找一个根本不存在的对象。
     */
    private final ObjectStorage objectStorage;
    private final ObjectStorageProperties objectStorageProperties;

    public TradeDiagnosticsController(OrderTransactionExecutor transactionExecutor,
                                      LocalTransactionLog transactionLog,
                                      OrderRepository orderRepository,
                                      StockRepository stockRepository,
                                      CouponHoldRepository couponHoldRepository,
                                      StockNotificationConsumer stockConsumer,
                                      CouponNotificationConsumer promoConsumer,
                                      OrderPlacementService placementService,
                                      OrderTimeoutCloseService timeoutCloseService,
                                      OrderTimeoutCloseConsumer timeoutCloseConsumer,
                                      MessagePublisher publisher,
                                      LocalMessageStore localMessageStore,
                                      LocalMessageRelay localMessageRelay,
                                      ObjectProvider<LocalMessageSweeper> localMessageSweeper,
                                      ObjectProvider<ReconciliationTask> reconciliationTask,
                                      ProductRepository productRepository,
                                      ObjectProvider<ProductLocalCache> productLocalCache,
                                      ObjectProvider<ProductRemoteCache> productRemoteCache,
                                      ObjectStorage objectStorage,
                                      ObjectStorageProperties objectStorageProperties) {
        this.transactionExecutor = transactionExecutor;
        this.transactionLog = transactionLog;
        this.orderRepository = orderRepository;
        this.stockRepository = stockRepository;
        this.couponHoldRepository = couponHoldRepository;
        this.stockConsumer = stockConsumer;
        this.promoConsumer = promoConsumer;
        this.placementService = placementService;
        this.timeoutCloseService = timeoutCloseService;
        this.timeoutCloseConsumer = timeoutCloseConsumer;
        this.publisher = publisher;
        this.localMessageStore = localMessageStore;
        this.localMessageRelay = localMessageRelay;
        this.localMessageSweeper = localMessageSweeper;
        this.reconciliationTask = reconciliationTask;
        this.productRepository = productRepository;
        this.productLocalCache = productLocalCache;
        this.productRemoteCache = productRemoteCache;
        this.objectStorage = objectStorage;
        this.objectStorageProperties = objectStorageProperties;
    }

    @GetMapping("/diagnostics")
    public R<Map<String, Object>> diagnostics() {
        Map<String, Object> body = new LinkedHashMap<>();

        body.put("transactionExecutor", transactionExecutor.stats());

        // 换成 JDBC 实现后这个字段应当变成"查最近的 N 条"，而不是打全表。
        // 当前只在内存实现上直接列全量 —— 顺便提醒：这个字段的语义取决于实现。
        Object logView = transactionLog instanceof InMemoryLocalTransactionLog inMemory
                ? inMemory.snapshot()
                : "（当前实现的本地事务日志不可列举，仅支持按 key 查询）";
        body.put("localTransactionLog", logView);

        // 订单：内存实现可以全量列举；JDBC 实现只报总数 —— 真库上"把全表倒出来"不是一个可用的
        // 动作（订单表会长到几十万行），所以明细请在库里按条件查，端点上只给"表里有没有东西"。
        if (orderRepository instanceof InMemoryOrderRepository inMemory) {
            List<OrderRecord> orders = inMemory.snapshot();
            body.put("orderCount", orders.size());
            body.put("orders", orders);
        } else {
            body.put("orderCount", orderRepository instanceof JdbcOrderRepository jdbc ? jdbc.count() : -1);
            body.put("orders", NOT_LISTABLE);
        }

        if (stockRepository instanceof InMemoryStockRepository inMemory) {
            List<SkuStock> stocks = inMemory.snapshot();
            body.put("stock", stocks.stream().map(s -> Map.of(
                    "skuId", s.skuId(),
                    "total", s.total(),
                    "reserved", s.reserved(),
                    "available", s.available())).toList());
        } else {
            body.put("stock", NOT_LISTABLE);
        }

        Map<String, Object> consumers = new LinkedHashMap<>();
        consumers.put("stock", Map.of(
                "handled", stockConsumer.handledCount(),
                "visibilityViolations", stockConsumer.visibilityViolations(),
                "orderIds", stockConsumer.handled().keySet().stream().sorted().toList()));
        consumers.put("promo", Map.of(
                "handled", promoConsumer.grantedCount(),
                "orderIds", promoConsumer.grantedOrderIds()));
        consumers.put("timeout", Map.of(
                "received", timeoutCloseConsumer.receivedCount(),
                "unparsable", timeoutCloseConsumer.unparsableCount()));
        body.put("consumers", consumers);

        // ---- 超时关单链路（#25-4）----
        Map<String, Object> timeout = new LinkedHashMap<>();
        timeout.put("delayLevel", placementService.timeoutDelayLevel());
        timeout.put("delayLabel", DelayLevel.describe(placementService.timeoutDelayLevel()));
        timeout.put("schedule", placementService.scheduleStats());
        timeout.put("close", timeoutCloseService.stats());
        // 最近留痕按时间倒序（最近的在前）：排障时先看刚发生的那几条。
        List<OrderTimeoutCloseService.CloseReport> recent = timeoutCloseService.recentCloses();
        List<OrderTimeoutCloseService.CloseReport> newestFirst = new ArrayList<>(recent);
        Collections.reverse(newestFirst);
        timeout.put("recentCloses", newestFirst);
        body.put("orderTimeout", timeout);

        // ---- 本地消息表（#25-5）----
        Map<String, Object> localMessage = new LinkedHashMap<>();
        localMessage.put("relay", localMessageRelay.stats());
        LocalMessageSweeper sweeper = localMessageSweeper.getIfAvailable();
        localMessage.put("sweeper", sweeper == null
                ? "（tradehub.local-message.sweep-enabled=false：定时补偿已关闭，投递只发生在下单提交后的那一脚）"
                : sweeper.stats());
        // 表内容快照：与 localTransactionLog 同样的口径 —— 只在内存实现上可列举，
        // 换 JDBC 实现后这里要改成"查最近的 N 条"。
        Object tableView = localMessageStore instanceof InMemoryLocalMessageStore inMemory
                ? inMemory.snapshot()
                : "（当前实现的消息表不可列举，仅支持按 ID / 业务键查询）";
        localMessage.put("messages", tableView);
        localMessage.put("note", "判读口径：byState.INIT 长期不降 = 投不出去；"
                + "byState.FAILED 增长 = 有业务意图永久丢失、需要人工介入"
                + "（把记录改回 INIT 并清零 attempts）；sweeper.lastRunAt 不动 = 定时补偿停了");
        body.put("localMessage", localMessage);

        // ---- 券占用（关单要还的东西必须可查询）----
        Map<String, Object> couponHolds = new LinkedHashMap<>();
        couponHolds.put("held", heldCount());
        couponHolds.put("all", couponHoldRepository instanceof InMemoryCouponHoldRepository inMemory
                ? inMemory.snapshot()
                : NOT_LISTABLE);
        body.put("couponHolds", couponHolds);

        // ---- 对账（#25-6）----
        // 这一格回答的是"六本账现在平不平、差在哪一本"，而不是"历史上差过几次"。
        // 判读口径（与 §1.10 的 localMessage.note 同一纪律）：
        //   emptyScope=true  → 没有可比对的账，差异率 0 不具意义（不是"通过"）
        //   discrepancyCount>0 → 立刻按 byKind 定位是哪本账，再按 discrepancies 明细找订单号
        //   runs 长期不增     → 对账任务停了（与"一直很平"必须能分辨）
        Map<String, Object> reconciliation = new LinkedHashMap<>();
        ReconciliationTask task = reconciliationTask.getIfAvailable();
        if (task == null) {
            reconciliation.put("enabled", false);
            reconciliation.put("note", "tradehub.reconciliation.enabled=false：定时对账已关闭");
        } else {
            reconciliation.put("enabled", true);
            reconciliation.put("stats", task.stats());
            ReconciliationReport last = task.lastReport();
            if (last == null) {
                reconciliation.put("lastReport", "（尚未跑过一轮：initialDelay 未到，或任务刚启动）");
            } else {
                Map<String, Object> view = new LinkedHashMap<>();
                view.put("checkedAt", last.checkedAt());
                view.put("checkedItems", last.checkedItems());
                view.put("discrepancyCount", last.discrepancyCount());
                view.put("discrepancyRate", last.discrepancyRate());
                view.put("clean", last.clean());
                view.put("emptyScope", last.emptyScope());
                view.put("byKind", last.byKind());
                view.put("discrepancies", last.discrepancies());
                reconciliation.put("lastReport", view);
            }
            reconciliation.put("note", "判读口径：emptyScope=true 表示没有账可比（不是「平」）；"
                    + "byKind 指向是哪本账不平；差异非 0 时逐条看 discrepancies 里的 subject（订单号 / SKU）");
        }
        body.put("reconciliation", reconciliation);

        // ---- 商品读路径的多级缓存 ----
        // 这一格回答的是"缓存到底干了什么"，而不是"接口返回了什么"。
        // 关键判读（与 §1.10 的 localMessage.note 同一纪律）：
        //   enabled=false        → 这一格就是 A/B 对照的「无缓存」臂，下面各计数不存在
        //   lookups.dbLoads      → 缓存<b>回源</b>的次数。它是解释数据库 QPS 的依据，
        //                          但<b>不</b>等于数据库承受的查询数（见下面 note）
        //   dbLoadsWithoutLock>0 → 单飞没有完全生效：有请求等锁超时后各自回源
        //   l2.errors>0          → 共享缓存侧有问题，读路径已静默退化为直连数据库
        Map<String, Object> productCache = new LinkedHashMap<>();
        boolean cacheEnabled = productRepository instanceof CachingProductRepository;
        productCache.put("enabled", cacheEnabled);
        if (cacheEnabled) {
            CachingProductRepository caching = (CachingProductRepository) productRepository;
            ProductLocalCache l1 = productLocalCache.getIfAvailable();
            ProductRemoteCache l2 = productRemoteCache.getIfAvailable();
            productCache.put("l1", l1 == null ? "（未装配）" : l1.stats());
            productCache.put("l2", l2 == null ? "（未装配）" : l2.stats());
            productCache.put("lookups", caching.stats());
            productCache.put("note", "判读口径：l1 的 staleServed 是「交出了逻辑过期的旧值」的次数"
                    + "（它同时计入 hits —— 这条数据既命中又已经旧了，只记命中会掩盖「响应在变旧」）；"
                    + "lookups.dbLoads 是缓存回源的次数，是解释数据库 QPS 的依据，"
                    + "但不等价于数据库承受的查询数 —— 报数一律以数据库侧统计为准；"
                    + "dbLoadsWithoutLock > 0 说明单飞没完全生效；"
                    + "l2.errors > 0 说明共享缓存侧有问题、读路径已退化为直连数据库；"
                    + "l2.entries = -1 表示该实现问不到条目数（Redis 的 SCAN 在大库上不划算），"
                    + "不是「缓存是空的」");
        } else {
            productCache.put("note", "tradehub.cache.enabled=false：读路径直连数据库"
                    + "（这是 A/B 对照实验的「无缓存」臂，不是故障）");
        }
        // count() 在缓存打开时也照样透传到真仓储（计数不参与缓存，见 ProductRepository 的注释），
        // 所以这个数永远是库里的真实条数 —— 而它是核对"缓存有没有骗人"时唯一可信的参照。
        productCache.put("productCount", productRepository.count());
        body.put("productCache", productCache);

        // ---- 对象存储（#25-8）----
        // 这一格回答的是"文件类内容的落点现在是哪一臂"，而不是"接口返回了什么"。
        // 关键判读（与上面几格同一纪律）：
        //   implementation=in-memory → 对象只在内存里、重启即丢，且链接是 memory:// 占位串（开关没开，不是故障）
        //   stats.errors > 0         → 与 MinIO 的交互真的失败过（对象存储没有可退化的路径，失败会直接抛）
        //   stats.objects = -1       → 该实现问不到对象数，不是"一个对象都没有"
        Map<String, Object> objectStorageView = new LinkedHashMap<>();
        boolean minioEnabled = objectStorageProperties.isEnabled();
        objectStorageView.put("implementation", minioEnabled ? "minio" : "in-memory");
        objectStorageView.put("endpoint", minioEnabled ? objectStorageProperties.endpointOrDefault() : null);
        objectStorageView.put("bucket", minioEnabled ? objectStorageProperties.requireBucket() : null);
        objectStorageView.put("presignTtl", objectStorageProperties.presignTtlOrDefault().toString());
        objectStorageView.put("stats", objectStorage.stats());
        // 对象清单只在替身上可列举（真实现列桶在大桶上不划算）—— 与订单 / 库存 / 消息表同一口径。
        objectStorageView.put("objects", objectStorage instanceof InMemoryObjectStorage inMemory
                ? inMemory.snapshot()
                : "（真实现不提供对象清单，请在 MinIO 控制台按前缀查看）");
        objectStorageView.put("note", "判读口径：implementation=in-memory 表示对象只在本进程内存里、重启即丢，"
                + "链接是 memory:// 占位串；stats.errors>0 表示与 MinIO 的交互失败过"
                + "（对象存储没有可退化的路径，失败会直接抛给调用方）；"
                + "stats.objects=-1 表示问不到对象数，不是「一个对象都没有」");
        body.put("objectStorage", objectStorageView);

        if (publisher instanceof InProcessMessageBus bus) {
            body.put("inProcessBusStats", bus.stats());
        }
        return R.ok(body);
    }

    /**
     * 还在占用中的券数。
     *
     * <p>{@code heldCount()} 不在端口里（端口只回答"某个订单占了多少券"，
     * "一共欠着多少"是排障口径而不是业务契约），所以这里按能力探测两种实现。
     * 返回 {@code null} 表示当前实现不提供这个数 —— 与"0 条占用"必须能分辨，
     * 因为后者的含义是"券都还回去了"，前者的含义是"我问不到"。
     */
    private Long heldCount() {
        if (couponHoldRepository instanceof InMemoryCouponHoldRepository inMemory) {
            return inMemory.heldCount();
        }
        if (couponHoldRepository instanceof JdbcCouponHoldRepository jdbc) {
            return jdbc.heldCount();
        }
        return null;
    }
}
