package com.tradehub.app.order;

import com.tradehub.domain.ledger.StockJournal;
import com.tradehub.domain.order.OrderEvent;
import com.tradehub.domain.order.OrderRecord;
import com.tradehub.domain.order.OrderRepository;
import com.tradehub.domain.order.OrderStateMachine;
import com.tradehub.domain.order.OrderStatus;
import com.tradehub.domain.promo.CouponHold;
import com.tradehub.domain.promo.CouponHoldRepository;
import com.tradehub.domain.stock.StockDomainService;
import com.tradehub.domain.stock.StockDomainService.SkuStock;
import com.tradehub.domain.stock.StockGate;
import com.tradehub.domain.stock.StockRepository;
import com.tradehub.domain.tx.UnitOfWork;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 超时关单用例：把"30 分钟未支付"这条规则落到"关单 + 归还占用"这一组动作上。
 *
 * <h2>它与支付回调是同一个竞态的两端</h2>
 * <pre>
 *   超时关单   读到 CREATED  ─┐
 *                            ├─ 两者都认为自己该推进
 *   支付回调   读到 CREATED  ─┘
 * </pre>
 * 谁先写到数据库谁赢。裁决点只能是
 * {@link OrderRepository#compareAndSetStatus}（真实现里是
 * {@code UPDATE ... WHERE status = 'CREATED'} 的 {@code affectedRows}）。
 *
 * <h2>顺序：<b>先赢得裁决，再归还占用</b>（本类最关键的一行）</h2>
 * 这两步的先后不能交换，也不能"顺手一起做"：
 * <ul>
 *   <li>先关单、后归还：若关单失手（支付抢先），占用<b>一点没动</b>，订单照常进入已支付，
 *       用户和平台都没有损失。代价只是"白读了几次存储"。</li>
 *   <li>先归还、后关单：若关单失手，就等于给一个<b>已支付</b>的订单把库存加了回去 ——
 *       可售量凭空变大，别人可以买走本已卖掉的货。<b>这就是超卖</b>，
 *       而且它在事后对账里表现为"库存账实不符"，要盘库才能发现。</li>
 * </ul>
 * 这与 {@link OrderTransactionExecutor} 里的顺序<b>相反</b>，
 * 不是因为两处规则不一致，而是因为两处的"不可逆动作"是不同的东西：
 * 下单链路的不可逆动作是<b>写订单</b>（写成了就得让库存跟上），
 * 关单链路的不可逆动作是<b>改状态</b>（改成了才轮到还东西）。
 * <b>规律是"先做那个一旦落定就无法撤销的决定"，而不是"先做某张表"。</b>
 *
 * <h2>关单之后的两个归还是"尽力而为"，不是"必须成功"</h2>
 * 订单状态一旦变成 CANCELLED 就是既成事实（它本身就是持久化的裁决），
 * 此时库存归还或券释放失败，<b>不能</b>把订单改回 CREATED ——
 * 那会让"已取消"这个已经对外生效的状态反复横跳。
 * 正确处理是：计数 + 打 ERROR 日志 + 交给对账任务（#25-6）补齐。
 * 这类"主流程已成功、收尾动作失败"的分支必须有独立的 {@code *Failures} 计数器，
 * 否则它只会是一条被淹没在 INFO 里的日志。
 */
public class OrderTimeoutCloseService {

    private static final Logger log = LoggerFactory.getLogger(OrderTimeoutCloseService.class);

    /** 观测用的保留条数：够排障，又不会让内存随订单量增长。 */
    private static final int MAX_RECENT = 50;

    private final OrderRepository orderRepository;
    private final StockRepository stockRepository;
    private final CouponHoldRepository couponHoldRepository;
    private final StockJournal stockJournal;
    private final UnitOfWork unitOfWork;
    private final Clock clock;

    private final AtomicLong closed = new AtomicLong();
    private final AtomicLong skippedAlreadyPaid = new AtomicLong();
    private final AtomicLong skippedAlreadyClosed = new AtomicLong();
    private final AtomicLong casLost = new AtomicLong();
    private final AtomicLong orderMissing = new AtomicLong();
    private final AtomicLong stockReleased = new AtomicLong();
    private final AtomicLong stockReleaseFailures = new AtomicLong();
    private final AtomicLong couponReleased = new AtomicLong();
    private final AtomicLong couponReleaseFailures = new AtomicLong();

    private final Deque<CloseReport> recent = new ArrayDeque<>();

    /**
     * 库存闸门（{@code Redis Lua 原子预扣} 那一层的影子账本）。
     *
     * <p>关单与下单是同一个"库存占用"的两端，所以归还必须同时落到两处：
     * 数据库的 {@code reserved} 与闸门的影子。只还一处的结果不对称，而且<b>方向相反</b>：
     * <ul>
     *   <li>只还数据库 → 影子偏高 → 该 SKU 之后一直被闸门误拒（明明有货却说没货）；</li>
     *   <li>只还影子 → 数据库偏高 → 少卖，且对账会报"库存泄漏"。</li>
     * </ul>
     * 两者都不会超卖，但都会让系统在没有任何报错的情况下慢慢跑偏。
     */
    private final StockGate stockGate;

    public OrderTimeoutCloseService(OrderRepository orderRepository,
                                    StockRepository stockRepository,
                                    CouponHoldRepository couponHoldRepository,
                                    StockJournal stockJournal,
                                    UnitOfWork unitOfWork,
                                    Clock clock) {
        this(orderRepository, stockRepository, couponHoldRepository, stockJournal, unitOfWork, clock,
                StockGate.noop());
    }

    public OrderTimeoutCloseService(OrderRepository orderRepository,
                                    StockRepository stockRepository,
                                    CouponHoldRepository couponHoldRepository,
                                    StockJournal stockJournal,
                                    UnitOfWork unitOfWork,
                                    Clock clock,
                                    StockGate stockGate) {
        this.orderRepository = orderRepository;
        this.stockRepository = stockRepository;
        this.couponHoldRepository = couponHoldRepository;
        this.stockJournal = stockJournal;
        this.unitOfWork = unitOfWork;
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.stockGate = stockGate == null ? StockGate.noop() : stockGate;
    }

    /**
     * 若订单仍停在待支付，则关单并归还库存与优惠占用。
     *
     * <p>本方法对同一订单号<b>可重复调用</b>（延迟消息至少一次投递、进程重启后重放、
     * 人工补单都会再进来一次），且只有第一次会产生副作用。幂等性<b>不靠消费端去重表</b>，
     * 而靠两处真实裁决：
     * <ol>
     *   <li>状态检查 —— 已经不是 {@code CREATED} 就什么都不做；</li>
     *   <li>CAS —— 状态检查与写入之间的窗口由数据库的带条件更新兜住。</li>
     * </ol>
     * 关单的幂等键就是订单号本身（订单状态即账本），所以多加一层内存去重表
     * 只会把真正的裁决路径藏起来，而且它一重启就失效。
     *
     * @return 本次裁决的完整留痕（供自检端点与测试断言使用）
     */
    public CloseReport closeIfTimedOut(String orderId) {
        Optional<OrderRecord> found = orderRepository.find(orderId);
        if (found.isEmpty()) {
            orderMissing.incrementAndGet();
            log.error("超时关单消息指向一个不存在的订单 orderId={} —— "
                    + "可能是本地事务其实回滚了但延迟消息已发出，也可能是订单被清理。需要人工确认", orderId);
            return record(new CloseReport(orderId, CloseOutcome.ORDER_MISSING,
                    null, null, "订单不存在，未做任何变更", null, Instant.now(clock)));
        }

        OrderRecord order = found.get();
        if (order.status() != OrderStatus.CREATED) {
            // 分两种记账：已推进到支付之后（关单来晚了，无害）与已是终态（重复投递，幂等）。
            // 合成一个"跳过"会让排障时分不清"消息延迟投递了"和"消息被重复消费了"。
            boolean terminal = order.status().isTerminal();
            if (terminal) {
                skippedAlreadyClosed.incrementAndGet();
            } else {
                skippedAlreadyPaid.incrementAndGet();
            }
            log.info("超时关单跳过 orderId={} 当前状态={} —— {}",
                    orderId, order.status(),
                    terminal ? "订单已是终态，本次为重复投递（幂等）" : "订单已推进到支付之后，关单必须放弃");
            return record(new CloseReport(orderId, terminal ? CloseOutcome.SKIPPED_ALREADY_CLOSED
                    : CloseOutcome.SKIPPED_ALREADY_PAID,
                    order.status(), order.status(), "未做任何变更（不需要归还）", "未做任何变更（不需要释放）",
                    Instant.now(clock)));
        }

        // 目标状态由状态机给出，而不是在这里手写 CANCELLED —— 手写会绕过合法流转校验，
        // 将来若把 TIMEOUT_CLOSE 改成别的目标（例如"进入待关闭"），这里会静默不一致。
        OrderStateMachine.CasUpdate cas = OrderStateMachine.casPrepare(order.status(), OrderEvent.TIMEOUT_CLOSE);

        boolean won;
        try {
            won = orderRepository.compareAndSetStatus(orderId, cas.expectedStatus(), cas.targetStatus());
        } catch (RuntimeException e) {
            // 仓储在"订单不存在"时会抛（见 InMemoryOrderRepository），而它在上面已经查到了 ——
            // 说明这是并发删除一类的数据异常。不能当成"输了"静默处理。
            orderMissing.incrementAndGet();
            log.error("超时关单时仓储抛出异常，订单可能在读写之间被删除 orderId={}", orderId, e);
            return record(new CloseReport(orderId, CloseOutcome.ORDER_MISSING,
                    order.status(), null, "关单未执行（仓储异常）", null, Instant.now(clock)));
        }

        if (!won) {
            casLost.incrementAndGet();
            OrderStatus actual = orderRepository.find(orderId).map(OrderRecord::status).orElse(null);
            log.warn("超时关单 CAS 失手 orderId={} 期望={} 实际={} —— "
                            + "说明支付/取消抢先了一步，本次<b>不归还任何占用</b>（归还了就是给已支付订单加库存）",
                    orderId, cas.expectedStatus(), actual);
            return record(new CloseReport(orderId, CloseOutcome.CAS_LOST,
                    order.status(), actual, "未归还（关单未获胜）", "未释放（关单未获胜）", Instant.now(clock)));
        }

        // ---- 到这里关单已经落定。以下是"关单之后要还的东西"，失败不回滚状态 ----
        closed.incrementAndGet();
        String stockDetail = releaseStock(order);
        String couponDetail = releaseCoupon(orderId);
        log.warn("超时关单完成 orderId={} user={} sku={} —— 库存：{}；优惠：{}",
                orderId, order.userId(), order.skuId(), stockDetail, couponDetail);
        return record(new CloseReport(orderId, CloseOutcome.CLOSED,
                order.status(), cas.targetStatus(), stockDetail, couponDetail, Instant.now(clock)));
    }

    /**
     * 归还预扣库存，并补一条归还流水（#25-6）。
     *
     * <h2>⚠️ 为什么"读 → 算 → 写"必须整体落在一个事务里、且读是加锁读</h2>
     * 这与下单路径是<b>同一个</b>正确性条件，只是资源方向相反：
     * <pre>
     *   两个并发关单，同一 SKU，各还 1 件，当前 reserved = 7
     *     不加锁（本类修复前的写法）：都读到 7 → 都算出 6 → 都写回 6
     *                                   ⇒ 归还了 2 件，余额只减了 1 件
     *     加锁：                        A 拿行锁读到 7、写 6、提交；B 拿到锁读到 6、写 5
     *                                   ⇒ 余额减 2 件
     * </pre>
     * 2026-09-28 在真 PG 上被实测抓出：{@code tradehub_bench} 里 32,456 张订单集中在同一 SKU
     * 超时关单，流水 32,456 条、订单 32,456 笔、券归还全部正确，<b>只有 {@code sku_stock.reserved}
     * 停在 28,829（应为 384）</b> —— 28,445 件库存被泄漏，可售量凭空少了 28,445 件。
     * 它没有任何异常、也没有让任何计数器增长（{@code stockReleaseFailures} 为 0），
     * 因为 {@link StockDomainService#release} 的"不得超过已预扣"守卫<b>抓不到它</b>：
     * 每次"7 → 6"单独看都是合法的，错的是"另一次归还被覆盖掉了"。
     *
     * <p>所以这里不复用非加锁的 {@code find}，而是走
     * {@link StockRepository#findForUpdate} —— 它本身就是"必须在事务内"的守门人
     * （在事务外直接抛异常，而不是静默降级成一次没用的加锁读）。
     *
     * <p>内存装配下这次改动是<b>语义中性</b>的：{@code InMemoryUnitOfWork} 是透传，
     * {@code findForUpdate} 的端口默认实现直接委托给 {@code find} ——
     * 那个装配下本来就没有并发写入这四个 Map 的可能。
     */
    private String releaseStock(OrderRecord order) {
        try {
            Optional<SkuStock> after = unitOfWork.inTransaction(() -> {
                Optional<SkuStock> current = stockRepository.findForUpdate(order.skuId());
                if (current.isEmpty()) {
                    return Optional.<SkuStock>empty();
                }
                SkuStock released = StockDomainService.release(current.get(), order.quantity());
                stockRepository.save(released);
                return Optional.of(released);
            });
            if (after.isEmpty()) {
                stockReleaseFailures.incrementAndGet();
                log.error("关单成功但 SKU 已不存在，{} 件预扣库存无法归还，需要人工对账 orderId={} sku={}",
                        order.quantity(), order.orderId(), order.skuId());
                return "归还未执行：SKU 记录缺失（需对账）";
            }
            // 余额归还成功后再记流水：先证明"余额真的减了"，再写"为什么减"。
            // 反过来的话，流水里会出现一条"归还"，而余额没动 —— 对账会报
            // STOCK_BALANCE_VS_JOURNAL（余额偏高），但那条流水本身是真的，
            // 排障时反而要先解释"这条流水为什么没生效"。
            //
            // ⚠️ 流水刻意留在事务<b>外</b>：关单由延迟消息驱动，不是本地事务的一环，
            // 也不该为此引入一条跨 broker 的事务链。代价是"余额已归还、流水还没补上"
            // 这个窗口真实存在 —— 这正是逐笔对账（ORDER_STOCK_JOURNAL_MISMATCH）要抓的东西。
            // 但余额自身的并发正确性不能交给对账兜底：对账只能事后发现差异，
            // 而差额一旦产生，"到底少还了哪几单"在流水里已经不可区分（流水是全对的）。
            stockJournal.append(StockJournal.Entry.release(order.orderId(), order.skuId(),
                    order.quantity(), Instant.now(clock)));
            // 闸门的影子也要还。放在流水之后是刻意的：流水是"这台机器自己记的账"，
            // 影子是"外部中间件里的一份缓存"。先确保自己的账落定，再去动外部状态 ——
            // 否则"影子还了、流水没写上"会造出一条看起来像"凭空归还"的差异。
            // 闸门的失败是自吞的（见 RedisLuaStockGate#settle），不会让关单变成失败。
            stockGate.release(order.skuId(), order.quantity());
            stockReleased.incrementAndGet();
            return "已归还 " + order.quantity() + " 件（sku=" + order.skuId() + "）";
        } catch (RuntimeException e) {
            stockReleaseFailures.incrementAndGet();
            log.error("关单成功但库存归还失败，出现库存泄漏，需要人工对账 orderId={} sku={} quantity={}",
                    order.orderId(), order.skuId(), order.quantity(), e);
            return "归还失败：" + e.getClass().getSimpleName() + ": " + e.getMessage();
        }
    }

    /**
     * 释放优惠占用。
     *
     * <p>三种结果分开记账，因为它们指向完全不同的处置：
     * <ul>
     *   <li>查不到占用 → 这一单<b>本来就没用券</b>（正常，不计数）；</li>
     *   <li>{@code tryRelease()} 返回空 → 占用<b>已经是释放态</b>（重复归还想定，幂等跳过）；</li>
     *   <li>写回成功 → 本次真的释放了（计数）。</li>
     * </ul>
     * 若把前两种都算成"释放成功"，重复投递时就<b>看不出来</b>到底有没有重复归还 ——
     * 而券的重复释放就是一次资损。
     */
    private String releaseCoupon(String orderId) {
        try {
            Optional<CouponHold> found = couponHoldRepository.find(orderId);
            if (found.isEmpty()) {
                return "无占用记录（本单未用券）";
            }
            Optional<CouponHold> released = found.get().tryRelease();
            if (released.isEmpty()) {
                log.info("优惠占用已是释放态，幂等跳过 orderId={} —— 重复投递或重复归还，未产生二次释放", orderId);
                return "占用已是释放态，幂等跳过（未重复释放）";
            }
            couponHoldRepository.save(released.get());
            couponReleased.incrementAndGet();
            return "已释放占用 " + found.get().amountCents() + " 分";
        } catch (RuntimeException e) {
            couponReleaseFailures.incrementAndGet();
            log.error("关单成功但优惠占用释放失败，占用可能被永久占住，需要人工对账 orderId={}", orderId, e);
            return "释放失败：" + e.getClass().getSimpleName() + ": " + e.getMessage();
        }
    }

    // ------------------------------------------------------------------
    // 观测
    // ------------------------------------------------------------------

    private CloseReport record(CloseReport report) {
        synchronized (recent) {
            recent.addLast(report);
            while (recent.size() > MAX_RECENT) {
                recent.removeFirst();
            }
        }
        return report;
    }

    /** 关单统计。 */
    public Stats stats() {
        return new Stats(closed.get(), skippedAlreadyPaid.get(), skippedAlreadyClosed.get(),
                casLost.get(), orderMissing.get(), stockReleased.get(), stockReleaseFailures.get(),
                couponReleased.get(), couponReleaseFailures.get());
    }

    /** 最近的关单留痕（最多 {@value #MAX_RECENT} 条，最近的在后）。 */
    public List<CloseReport> recentCloses() {
        synchronized (recent) {
            return new ArrayList<>(recent);
        }
    }

    /** 本次裁决的结局。用枚举 + 穷尽 {@code switch}（见自检端点）保证新增结局时有编译错误而非静默兜底。 */
    public enum CloseOutcome {

        /** 关单成功，并已归还占用。 */
        CLOSED("已关单"),

        /** 订单已推进到支付之后（PAID/SHIPPED/COMPLETED/REFUNDING），关单放弃。 */
        SKIPPED_ALREADY_PAID("关单放弃：已支付"),

        /** 订单已是终态（CANCELLED/REFUNDED），本次为重复投递，幂等跳过。 */
        SKIPPED_ALREADY_CLOSED("幂等跳过：已终态"),

        /** CAS 失手：状态在读写之间被别人改掉，本次不产生任何副作用。 */
        CAS_LOST("CAS 失手"),

        /** 消息指向的订单不存在（数据或时序异常，需要人工确认）。 */
        ORDER_MISSING("订单不存在");

        private final String label;

        CloseOutcome(String label) {
            this.label = label;
        }

        public String getLabel() {
            return label;
        }

        /** 是否产生了实际变更（用于"关单数"与"跳过数"的分组统计）。 */
        public boolean changedAnything() {
            return this == CLOSED;
        }
    }

    /**
     * @param orderId       订单号
     * @param outcome       裁决结局
     * @param statusBefore  本次读到的状态（订单不存在时为 {@code null}）
     * @param statusAfter   变更后的状态（没变或不存在时为当前状态 / {@code null}）
     * @param stockDetail   库存归还详情（人类可读）
     * @param couponDetail  优惠占用释放详情（人类可读）
     * @param decidedAt     裁决时刻
     */
    public record CloseReport(String orderId, CloseOutcome outcome, OrderStatus statusBefore,
                              OrderStatus statusAfter, String stockDetail, String couponDetail,
                              Instant decidedAt) {
    }

    /**
     * @param closed                关单成功次数
     * @param skippedAlreadyPaid    因已支付而放弃的次数
     * @param skippedAlreadyClosed  因已是终态而幂等跳过的次数
     * @param casLost               CAS 失手次数
     * @param orderMissing          订单不存在次数
     * @param stockReleased         成功归还库存次数
     * @param stockReleaseFailures  库存归还失败次数（<b>不为 0 就需要对账</b>）
     * @param couponReleased        成功释放优惠占用次数
     * @param couponReleaseFailures 优惠释放失败次数
     */
    public record Stats(long closed, long skippedAlreadyPaid, long skippedAlreadyClosed, long casLost,
                        long orderMissing, long stockReleased, long stockReleaseFailures,
                        long couponReleased, long couponReleaseFailures) {

        /**
         * 已裁决的消息总条数（五种结局之和）。
         *
         * <p>它的用途不是"好看"，而是<b>幂等性的判据</b>：
         * 投递两条消息而 {@code decided() == 2}、{@code closed == 1}，就说明第二条被真正挡下来了 ——
         * 这个结论无法从 {@code closed == 1} 单独得出（那也可能意味着第二条消息根本没送到）。
         */
        public long decided() {
            return closed + skippedAlreadyPaid + skippedAlreadyClosed + casLost + orderMissing;
        }
    }
}
