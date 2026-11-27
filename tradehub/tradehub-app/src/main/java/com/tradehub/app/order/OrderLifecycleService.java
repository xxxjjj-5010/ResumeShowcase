package com.tradehub.app.order;

import com.tradehub.common.exception.BizException;
import com.tradehub.domain.cache.DistributedLock;
import com.tradehub.domain.ledger.StockJournal;
import com.tradehub.domain.order.OrderEvent;
import com.tradehub.domain.order.OrderRecord;
import com.tradehub.domain.order.OrderRepository;
import com.tradehub.domain.order.OrderStateMachine;
import com.tradehub.domain.order.OrderStatus;
import com.tradehub.domain.stock.StockDomainService;
import com.tradehub.domain.stock.StockDomainService.SkuStock;
import com.tradehub.domain.stock.StockGate;
import com.tradehub.domain.stock.StockRepository;
import com.tradehub.domain.tx.UnitOfWork;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 订单生命周期用例：支付 / 取消 / 发货 / 确认收货。
 *
 * <h2>它补的是"状态机有了、入口没有"这个缺口</h2>
 * {@link OrderStateMachine} 从第一轮起就定义了 {@code PAY_SUCCESS} / {@code USER_CANCEL} /
 * {@code SHIP} / {@code CONFIRM_RECEIPT} 四条合法流转，但除了"超时关单"之外，
 * 没有任何一条能从 HTTP 触发。<b>一个写在状态机里、却没有任何调用点的事件，
 * 和不存在是同义的</b> —— 它只会让"支付后库存转实扣"这条链路停留在纸面上。
 *
 * <h2>与超时关单的关系：同一个竞态的两端，共用同一套裁决</h2>
 * <pre>
 *   支付  ── 读到 CREATED ─┐
 *                          ├─ compareAndSetStatus(expected=CREATED) 只有一个能赢
 *   超时关单 ─ 读到 CREATED ─┘
 * </pre>
 * 所以这里<b>不</b>另写一套并发控制，而是复用 {@link OrderStateMachine#casPrepare} +
 * {@link OrderRepository#compareAndSetStatus}。赢家做自己的副作用，输家什么都不做 ——
 * 输家若"顺手"还了库存，就等于给一个已支付订单凭空加货（见 {@link OrderTimeoutCloseService} 的类注释）。
 *
 * <h2>RLock 与 CAS 的分工（不要把它们当成两套保险）</h2>
 * <ul>
 *   <li><b>CAS 是唯一正确性来源</b>：它在数据库里、跨进程、跨实例成立，
 *       且不依赖任何中间件可用性。没有 Redis 时它照样挡住并发。</li>
 *   <li><b>RLock 只是省功</b>：同一订单的"支付"和"取消"被用户连点两次时，
 *       两把 CAS 会有一个白跑一趟（还白开一次事务）。加锁把这类碰撞挡在事务之外，
 *       但它<b>不能</b>替代 CAS —— 锁在 Redis 上，Redis 挂了就没有锁，
 *       而那时候正确性必须仍然成立。</li>
 * </ul>
 * 把这条写在这里，是因为"加了分布式锁所以不用 CAS 了"是本类最容易发生的退化。
 * 锁用 Redisson 的 {@code tryLock(waitTime)} 不带 leaseTime（看门狗续期），
 * 理由与 {@code RedissonDistributedLock} 的类注释完全相同：临界区耗时不可预知，
 * 任何手写的 leaseTime 都会在数据库变慢时提前失效。
 *
 * <h2>为什么支付要动库存，而发货/确认收货不动</h2>
 * <pre>
 *   支付成功   commit: total -= qty; reserved -= qty   预扣转实扣（货真的卖出去了）
 *   用户取消   release: reserved -= qty                预扣还回去（货还在）
 *   发货/收货  不动                                    货已经卖出，只是位置/状态在变
 * </pre>
 * 判据是 {@link OrderStatus#occupiesStock()} 的变化，而不是事件名的字面意思 ——
 * 将来若加"部分退款"，它同样能用这条判据推出该不该动库存。
 */
public class OrderLifecycleService {

    private static final Logger log = LoggerFactory.getLogger(OrderLifecycleService.class);

    /** 抢锁最多等多久。资金操作是"用户点了一下"，等太久不如直接让它去撞 CAS。 */
    private static final Duration LOCK_WAIT = Duration.ofMillis(500);

    private final OrderRepository orderRepository;
    private final StockRepository stockRepository;
    private final StockJournal stockJournal;
    private final StockGate stockGate;
    private final UnitOfWork unitOfWork;
    private final DistributedLock orderLock;
    private final Clock clock;

    private final AtomicLong applied = new AtomicLong();
    private final AtomicLong skippedIllegal = new AtomicLong();
    private final AtomicLong casLost = new AtomicLong();
    private final AtomicLong orderMissing = new AtomicLong();
    private final AtomicLong stockFailures = new AtomicLong();

    /**
     * @param orderLock 跨实例互斥。<b>可以为 {@code null}</b>：没有配置 Redis 时
     *                  （默认装配）根本没有分布式锁可拿，而 CAS 仍然保证正确性。
     *                  把它写成必填会让"零中间件可跑"这条硬约束失效。
     */
    public OrderLifecycleService(OrderRepository orderRepository,
                                 StockRepository stockRepository,
                                 StockJournal stockJournal,
                                 StockGate stockGate,
                                 UnitOfWork unitOfWork,
                                 DistributedLock orderLock,
                                 Clock clock) {
        if (orderRepository == null || stockRepository == null || stockJournal == null) {
            throw new IllegalArgumentException("orderRepository / stockRepository / stockJournal 均不可为空");
        }
        if (unitOfWork == null) {
            throw new IllegalArgumentException("unitOfWork must not be null：它决定库存写入的事务边界");
        }
        this.orderRepository = orderRepository;
        this.stockRepository = stockRepository;
        this.stockJournal = stockJournal;
        this.stockGate = stockGate == null ? StockGate.noop() : stockGate;
        this.unitOfWork = unitOfWork;
        this.orderLock = orderLock;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    /**
     * 对一笔订单施加一个事件。
     *
     * <p>不抛业务异常：与下单接口同一条约定（见 {@code OrderController}）——
     * "当前状态不允许支付"是一次<b>成功的请求处理</b>，结论放在结果里，
     * 让 Web 层决定用哪个业务码，而不是让调用方去 catch。
     */
    public LifecycleReport apply(String orderId, OrderEvent event) {
        if (event == null) {
            throw new IllegalArgumentException("event must not be null");
        }
        Optional<OrderRecord> found = orderRepository.find(orderId);
        if (found.isEmpty()) {
            orderMissing.incrementAndGet();
            return new LifecycleReport(orderId, event, Outcome.ORDER_MISSING,
                    null, null, "订单不存在，未做任何变更", Instant.now(clock));
        }

        String lockKey = lockKey(orderId);
        boolean locked = tryLock(lockKey);
        if (!locked) {
            // 拿不到锁不是失败：另一个请求正在改这一单。让它去撞 CAS，
            // 输掉的那一个会得到 CAS_LOST —— 一个用户能看懂、我们也说得清的结论。
            log.info("订单操作未取得分布式锁，直接进入 CAS 裁决 orderId={} event={}", orderId, event);
        }
        try {
            // 拿到锁之后重新读一次：等锁期间状态可能已经被别人推进了。
            // 不重读的话，下面算出的 expectedStatus 会是过期的，CAS 必然失手 ——
            // 那不算错，但会把一次本该成功的支付变成"请刷新后重试"。
            OrderRecord order = locked
                    ? orderRepository.find(orderId).orElse(null)
                    : found.get();
            if (order == null) {
                orderMissing.incrementAndGet();
                return new LifecycleReport(orderId, event, Outcome.ORDER_MISSING,
                        null, null, "订单在等待锁期间消失，未做任何变更", Instant.now(clock));
            }

            OrderStateMachine.CasUpdate cas;
            try {
                cas = OrderStateMachine.casPrepare(order.status(), event);
            } catch (BizException illegal) {
                // 状态机拒绝：这是业务结论，不是故障。不记 ERROR、不计数成失败。
                skippedIllegal.incrementAndGet();
                log.info("订单事件被状态机拒绝 orderId={} event={} status={} —— {}",
                        orderId, event, order.status(), illegal.getMessage());
                return new LifecycleReport(orderId, event, Outcome.STATUS_ILLEGAL,
                        order.status(), order.status(), illegal.getMessage(), Instant.now(clock));
            }

            boolean won;
            try {
                won = orderRepository.compareAndSetStatus(orderId, cas.expectedStatus(), cas.targetStatus());
            } catch (RuntimeException e) {
                // 仓储在"订单不存在"时会抛（见 InMemoryOrderRepository）。上面刚查到过它，
                // 所以这是并发删除一类的数据异常，不能当成"输了"静默处理。
                orderMissing.incrementAndGet();
                log.error("订单状态推进时仓储抛出异常，订单可能被并发删除 orderId={} event={}",
                        orderId, event, e);
                return new LifecycleReport(orderId, event, Outcome.ORDER_MISSING,
                        order.status(), null, "状态推进未执行（仓储异常）", Instant.now(clock));
            }

            if (!won) {
                casLost.incrementAndGet();
                OrderStatus actual = orderRepository.find(orderId).map(OrderRecord::status).orElse(null);
                log.warn("订单 CAS 失手 orderId={} event={} 期望={} 实际={} —— "
                                + "本次不产生任何副作用（不还库存、不转实扣）",
                        orderId, event, cas.expectedStatus(), actual);
                return new LifecycleReport(orderId, event, Outcome.CAS_LOST,
                        order.status(), actual, "状态已被其它请求变更，请刷新后重试", Instant.now(clock));
            }

            applied.incrementAndGet();
            String stockDetail = applyStockEffect(order, event);
            log.info("订单事件已生效 orderId={} event={} {} -> {} —— {}",
                    orderId, event, cas.expectedStatus(), cas.targetStatus(), stockDetail);
            return new LifecycleReport(orderId, event, Outcome.APPLIED,
                    order.status(), cas.targetStatus(), stockDetail, Instant.now(clock));
        } finally {
            if (locked) {
                unlock(lockKey);
            }
        }
    }

    // ------------------------------------------------------------------
    // 副作用
    // ------------------------------------------------------------------

    /**
     * 按事件改库存。<b>失败不回滚订单状态</b> —— 理由与超时关单完全相同：
     * 状态一旦落定就是既成事实，改回去会让"已支付"反复横跳。
     * 这里计数 + ERROR + 留给对账，而不是撤销。
     */
    private String applyStockEffect(OrderRecord order, OrderEvent event) {
        return switch (event) {
            case PAY_SUCCESS -> commitStock(order);
            case USER_CANCEL -> releaseStock(order);
            // 发货与确认收货不动库存：货已卖出，变的是位置与履约状态。
            // 用 default 而不是逐条列出，是为了让将来新增事件时"默认不动库存"这个选择
            // 仍然成立 —— 而"该动却没动"会立刻被对账里的余额恒等式抓到。
            default -> "无库存变更（该事件不改变库存占用）";
        };
    }

    /**
     * 预扣转实扣（支付成功）。
     *
     * <p>两个数一起减，且在同一个事务里 —— 只减一个会让总量或可用量单边虚高，见
     * {@link StockDomainService#commit} 的注释。读必须是加锁读，理由同关单路径：
     * 两个并发"减 reserved"的写入会互相覆盖。
     */
    private String commitStock(OrderRecord order) {
        try {
            Optional<SkuStock> after = unitOfWork.inTransaction(() -> {
                Optional<SkuStock> current = stockRepository.findForUpdate(order.skuId());
                if (current.isEmpty()) {
                    return Optional.<SkuStock>empty();
                }
                SkuStock committed = StockDomainService.commit(current.get(), order.quantity());
                stockRepository.save(committed);
                return Optional.of(committed);
            });
            if (after.isEmpty()) {
                stockFailures.incrementAndGet();
                log.error("支付已受理但 SKU 不存在，{} 件预扣无法转实扣，需要人工对账 orderId={} sku={}",
                        order.quantity(), order.orderId(), order.skuId());
                return "实扣未执行：SKU 记录缺失（需对账）";
            }
            // 实务上"预扣转实扣"在流水里就是一次 reserved 的减少，
            // 所以它写 RELEASE —— 余额恒等式（reserved == 流水净额之和）因此继续成立。
            // 如果这里另造一个 COMMIT 类型而不改恒等式，对账会天天报"库存泄漏"。
            stockJournal.append(StockJournal.Entry.release(order.orderId(), order.skuId(),
                    order.quantity(), Instant.now(clock)));
            stockGate.commit(order.skuId(), order.quantity());
            return "已转实扣 " + order.quantity() + " 件（sku=" + order.skuId() + "）";
        } catch (RuntimeException e) {
            stockFailures.incrementAndGet();
            log.error("支付已受理但库存转实扣失败，库存账将偏高，需要人工对账 orderId={} sku={} quantity={}",
                    order.orderId(), order.skuId(), order.quantity(), e);
            return "实扣失败：" + e.getClass().getSimpleName() + ": " + e.getMessage();
        }
    }

    /** 归还预扣（用户取消）。与超时关单走完全相同的领域规则与加锁读，只是触发者不同。 */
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
                stockFailures.incrementAndGet();
                log.error("取消已受理但 SKU 不存在，{} 件预扣无法归还，需要人工对账 orderId={} sku={}",
                        order.quantity(), order.orderId(), order.skuId());
                return "归还未执行：SKU 记录缺失（需对账）";
            }
            stockJournal.append(StockJournal.Entry.release(order.orderId(), order.skuId(),
                    order.quantity(), Instant.now(clock)));
            stockGate.release(order.skuId(), order.quantity());
            return "已归还预扣 " + order.quantity() + " 件（sku=" + order.skuId() + "）";
        } catch (RuntimeException e) {
            stockFailures.incrementAndGet();
            log.error("取消已受理但库存归还失败，出现库存泄漏，需要人工对账 orderId={} sku={} quantity={}",
                    order.orderId(), order.skuId(), order.quantity(), e);
            return "归还失败：" + e.getClass().getSimpleName() + ": " + e.getMessage();
        }
    }

    // ------------------------------------------------------------------
    // 观测
    // ------------------------------------------------------------------

    /** 生命周期统计（供自检端点）。 */
    public Stats stats() {
        return new Stats(applied.get(), skippedIllegal.get(), casLost.get(), orderMissing.get(),
                stockFailures.get(), orderLock != null);
    }

    private String lockKey(String orderId) {
        return "tradehub:lock:order:" + orderId;
    }

    private boolean tryLock(String key) {
        if (orderLock == null) {
            return false;
        }
        try {
            return orderLock.tryLock(key, LOCK_WAIT);
        } catch (RuntimeException e) {
            // 锁服务抖了一下不该让支付失败：CAS 仍然是兜底。
            log.warn("获取订单锁异常，退化为纯 CAS 裁决 key={}", key, e);
            return false;
        }
    }

    private void unlock(String key) {
        try {
            orderLock.unlock(key);
        } catch (RuntimeException e) {
            // 释放失败只可能来自"锁已被看门狗收回"这类情况，临界区已经结束，不影响正确性。
            log.debug("释放订单锁失败 key={}", key, e);
        }
    }

    /** 一次事件施加的结局。 */
    public enum Outcome {

        /** 已生效，副作用已执行（或该事件本就没有副作用）。 */
        APPLIED("已生效"),

        /** 状态机拒绝（例如对已取消订单发起支付）。业务结论，不是故障。 */
        STATUS_ILLEGAL("状态不允许"),

        /** CAS 失手：状态在读写之间被别的请求改掉，本次<b>没有任何副作用</b>。 */
        CAS_LOST("状态冲突"),

        /** 订单不存在。 */
        ORDER_MISSING("订单不存在");

        private final String label;

        Outcome(String label) {
            this.label = label;
        }

        public String getLabel() {
            return label;
        }
    }

    /**
     * @param orderId     订单号
     * @param event       施加的事件
     * @param outcome     结局
     * @param statusBefore 读取到的状态（订单不存在时为 null）
     * @param statusAfter  变更后的状态（未变更时为当前状态 / 不存在时为 null）
     * @param detail       人类可读说明（库存侧做了什么，或为什么被拒）
     * @param decidedAt    裁决时刻
     */
    public record LifecycleReport(String orderId, OrderEvent event, Outcome outcome,
                                  OrderStatus statusBefore, OrderStatus statusAfter,
                                  String detail, Instant decidedAt) {
    }

    /**
     * @param applied        成功生效次数
     * @param statusIllegal  被状态机拒绝次数
     * @param casLost        CAS 失手次数
     * @param orderMissing   订单不存在次数
     * @param stockFailures  库存副作用失败次数（<b>不为 0 就需要对账</b>）
     * @param lockAvailable  是否装配了分布式锁（{@code false} = 只有 CAS 在挡并发）
     */
    public record Stats(long applied, long statusIllegal, long casLost, long orderMissing,
                        long stockFailures, boolean lockAvailable) {
    }
}
