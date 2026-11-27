package com.tradehub.app.order;

import com.tradehub.domain.ledger.StockJournal;
import com.tradehub.domain.mq.LocalTransactionExecutor;
import com.tradehub.domain.mq.LocalTransactionLog;
import com.tradehub.domain.mq.LocalTransactionLog.RollbackCause;
import com.tradehub.domain.mq.LocalTransactionState;
import com.tradehub.domain.order.OrderRecord;
import com.tradehub.domain.order.OrderRepository;
import com.tradehub.domain.order.PlaceOrderCommand;
import com.tradehub.domain.stock.StockDomainService;
import com.tradehub.domain.stock.StockDomainService.DeductOutcome;
import com.tradehub.domain.stock.StockDomainService.SkuStock;
import com.tradehub.domain.stock.StockGate;
import com.tradehub.domain.stock.StockRepository;
import com.tradehub.domain.tx.UnitOfWork;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 下单链路的本地事务执行器 —— <b>事务消息里"本地事务"这四个字的落点</b>。
 *
 * <h2>它在整个半消息流程里的位置</h2>
 * <pre>
 *   publisher.sendInTransaction(topic, orderId, body, cmd)
 *        │
 *        ├─ 1. 半消息先进 broker（对消费者不可见）
 *        ├─ 2. 回调本类 execute(cmd) ────► 写订单 + 预扣库存 + 写本地事务日志
 *        ├─ 3. 按返回值裁决：COMMIT 投递 / ROLLBACK 丢弃 / UNKNOWN 等回查
 *        └─ 4. 若第 3 步是 UNKNOWN，稍后 broker 回调 check(orderId)
 *                                 └─ 读本地事务日志（本类 check 方法）
 * </pre>
 * 所以本类必须同时满足两个约束：{@link #execute} 里的所有判断依据都能被
 * {@link #check} <b>只凭订单号</b>重新得到；且 execute 的副作用与返回的裁决必须一致。
 *
 * <h2>为什么本地事务里"写订单"和"预扣库存"要一起成功或一起失败</h2>
 * 只写订单不扣库存 → 超卖；只扣库存不写订单 → 库存被幽灵订单吃掉，
 * 用户看不到订单、库存却少了。两者是同一个本地事务的两半。
 *
 * <h2>同一个方法体，两种装配下的两套正确写法（#25-5c 收紧，#25-6 扩了一处写入）</h2>
 * 执行器的写入分三组（库存<b>余额+流水</b> / 关单消息 / 订单），它们必须<b>同生共死</b>。
 * 但"怎么做到同生共死"取决于底层有没有真事务，而这个事实由
 * {@link UnitOfWork#atomic()} 如实回答。所以 {@link #execute} 在<b>读库存之前</b>分派
 * （读库存也要分派：见 {@link #execute} 里关于"丢失更新"的那段注释）：
 * <pre>
 *   atomic() == false（默认装配，内存实现）
 *       → {@link #executeWithCompensation}：先读快照、内存判定，再按顺序写；
 *         后续失败时用<b>领域规则</b>（{@link StockDomainService#release}）把库存还回去。
 *         补偿而不是"假装回滚"，是因为这里的 {@code save} 只是覆盖一个 Map，
 *         写下去就撤不回来了 —— 依赖回滚的代码在这个装配下是错的。
 *
 *   atomic() == true（PG 装配）
 *       → {@link #executeInOneTransaction}：读（加锁）、判定、三处写入全在一个 JDBC 事务里。
 *         任一步失败 ⇒ 整体回滚 ⇒ 一个字节都没落下。
 *         于是"补偿"与"孤儿关单消息"这两件事在这里<b>都不存在</b>，代码也因此更短。
 * </pre>
 * 两种写法都保留、而不是"只留一份然后让另一份将就"，是因为它们是两种真实存在的
 * 存储能力，不是两种风格：把 {@code atomic()==false} 的装配硬套真事务写法，
 * 会写出"抛异常就当没事发生"的代码；反过来把补偿逻辑留给 PG，
 * 则等于在一个能整体回滚的地方手工重造回滚，撤不干净还会撤重复。
 *
 * <p>⚠️ 内存装配下的已知边界：{@code save} 是覆盖写，补偿以"重新读到的当前快照"为基准，
 * 极端并发下仍与真实 SQL 的原子性有差异（见 {@link #compensateReservation}）。
 * PG 装配下这条边界不存在：{@link #executeInOneTransaction} 里没有"读-改-写"补偿，
 * 只有一条事务内的覆盖写，失败即整体消失。
 *
 * <h2>#25-5：本地事务里多写了第四样东西 —— 一条 {@code INIT} 关单消息</h2>
 * 第 #25-4 轮把"排超时关单消息"放在了本地事务<b>之外</b>（提交成功之后），
 * 于是"订单已提交、关单消息没排上"是一个真实可能且不可发现的中间态。
 * 现在这条消息与订单在同一个方法体里落表：
 * <pre>
 *   本地事务 = { 库存预扣, 关单消息(INIT), 订单, 裁决日志 }
 *   ↓ 提交成功 —— 至此"这一单该在 30 分钟后被关"已经是持久事实
 *   中继在事务提交后被踢一脚（毫秒级投递），此后由定时扫描兜底重投
 * </pre>
 *
 * <h3>为什么顺序是「库存 → 关单消息 → 订单」而不是「订单 → 消息」</h3>
 * ⚠️ 这条纪律<b>只对 {@code atomic() == false} 的装配成立</b>（即内存装配）。
 * 内存实现没有回滚，所以顺序的唯一依据是<b>失败方向是否安全</b>：
 * <pre>
 *   消息在订单之前：订单写失败 ⇒ 表里多一条孤儿关单消息。
 *                   消费方读不到订单 → 记为"订单不存在"并跳过。代价是一条噪音记录。
 *   消息在订单之后：消息写失败 ⇒ 订单存在但永远没有关单消息。
 *                   库存被永久占用，且没有任何记录能证明这条消息本该存在 ——
 *                   这正是本轮要消灭的那个缺口本身。
 * </pre>
 * 多一条消息与少一条消息的代价不对称，所以宁可多。这不是"内存实现的将就"：
 * 与 {@code commit()} 里"宁可投递也不要丢"是同一条准则 ——
 * <b>重复投递由消费方幂等兜住，漏投只能靠人工对账发现。</b>
 *
 * <p>真 PG 实现（#25-5c，{@link UnitOfWork#atomic()} 为 {@code true}）里这三处写入
 * 在同一条 SQL 事务里，顺序无关紧要：任何一处失败，三处一起消失。
 * 上面那段不对称的推理在那里不成立，也不需要成立。
 * {@link #executeInOneTransaction} 里仍沿用同一顺序，理由只有一个 ——
 * <b>让两种装配读起来是同一条链路</b>，而不是因为顺序在那里还有意义。
 */
public class OrderTransactionExecutor implements LocalTransactionExecutor {

    private static final Logger log = LoggerFactory.getLogger(OrderTransactionExecutor.class);

    private final OrderRepository orderRepository;
    private final StockRepository stockRepository;
    private final LocalTransactionLog transactionLog;

    /**
     * 库存流水（#25-6）。它记的是"库存这本余额账的每一次增减"，
     * 于是 {@code reserved} 不再是一个"只能相信"的数 —— 它可以被
     * "流水净额之和"证明。写入点必须与库存写入<b>同生共死</b>：
     * <pre>
     *   atomic() == true （真 PG） → append 就在 {@link #executeInOneTransaction} 的同一个事务里
     *   atomic() == false（内存）  → 写完余额紧接着 append；后续失败时补偿归还也要 append 一条 RELEASE
     * </pre>
     * 第二种装配下"余额写了、流水还没写"的窗口是真实存在的，而它<b>正是对账要抓的东西</b> ——
     * 不为了消灭这个窗口而引入更重的东西，而是让它在账上可见。
     */
    private final StockJournal stockJournal;

    /** 关单消息的落表入口（#25-5）。它与订单共享同一条本地事务，见类注释。 */
    private final OrderTimeoutSchedule timeoutSchedule;

    /**
     * 事务边界（#25-5c）。
     *
     * <p>它在内存装配下也<b>必须</b>被注入，哪怕 {@link #executeWithCompensation} 一行都不用 ——
     * 因为"当前装配有没有真事务"这件事决定了 {@link #execute} 走哪条分支，
     * 而那条分支决定"写失败之后要不要补偿"。把依赖写成可空、然后默认按"有事务"处理，
     * 会在内存装配下把补偿逻辑整段跳过，而症状是"库存对不上账"却没有一行报错。
     */
    private final UnitOfWork unitOfWork;

    private final Clock clock;

    /**
     * 库存准入闸门（{@code Redis Lua 原子预扣}）。
     *
     * <h2>它为什么必须在这里，而不能在下单用例（{@code OrderPlacementService}）里</h2>
     * 三个原因，每一个都足以定死位置：
     * <ol>
     *   <li><b>回查要能复原同一套判断</b>。{@code check(orderId)} 只凭订单号复原裁决，
     *       而裁决是在这个类里写的。把闸门放到用例层，"闸门拒绝了但裁决没记"
     *       就会变成一个只有回查时才会暴露的漏洞。</li>
     *   <li><b>幂等必须与本地事务日志同源</b>。本类靠 {@code transactionLog.lookup}
     *       挡住重放；闸门靠订单号标记键挡住重放。两者都读同一个 {@code orderId}，
     *       放在同一个类里才不会出现"日志说没执行过、闸门说已经扣过"的分叉。</li>
     *   <li><b>拒绝要走同一条回滚出口</b>。闸门拒绝在业务上等价于"库存不足"，
     *       而"库存不足"已经有一条完整的处置（记 {@code ROLLBACK} + 原因码 + 人类可读细节）。
     *       在用例层另造一条拒绝路径，就等于让同一件事有两种对外表现。</li>
     * </ol>
     *
     * <h2>它<b>不</b>参与正确性</h2>
     * 即使这个字段永远返回 BYPASSED（默认装配就是这样），下单也不会超卖 ——
     * 见 {@link com.tradehub.domain.stock.StockGate} 的类注释。所以它是可空安全的：
     * 装配层保证非 null，测试里传 {@code StockGate.noop()} 即可。
     */
    private final StockGate stockGate;

    private final AtomicLong committed = new AtomicLong();
    private final AtomicLong rolledBack = new AtomicLong();
    private final AtomicLong compensated = new AtomicLong();
    private final AtomicLong checks = new AtomicLong();

    /** 被闸门挡在数据库之前的次数（= 没有占用任何数据库连接的请求量）。 */
    private final AtomicLong gateRejected = new AtomicLong();

    public OrderTransactionExecutor(OrderRepository orderRepository,
                                    StockRepository stockRepository,
                                    LocalTransactionLog transactionLog,
                                    StockJournal stockJournal,
                                    UnitOfWork unitOfWork,
                                    Clock clock,
                                    OrderTimeoutSchedule timeoutSchedule) {
        this(orderRepository, stockRepository, transactionLog, stockJournal, unitOfWork, clock,
                timeoutSchedule, StockGate.noop());
    }

    public OrderTransactionExecutor(OrderRepository orderRepository,
                                    StockRepository stockRepository,
                                    LocalTransactionLog transactionLog,
                                    StockJournal stockJournal,
                                    UnitOfWork unitOfWork,
                                    Clock clock,
                                    OrderTimeoutSchedule timeoutSchedule,
                                    StockGate stockGate) {
        this.orderRepository = orderRepository;
        this.stockRepository = stockRepository;
        this.transactionLog = transactionLog;
        if (stockJournal == null) {
            // 缺了它，库存就没有流水可对，"reserved 是不是真的"这个问题从此无人回答。
            // 把它做成必填而不是"可空就跳过"：跳过之后症状是"对账里库存永远对得上"
            // （因为流水为空、余额也被当成 0？不是 —— 余额非 0、流水为 0，反而会天天报警），
            // 无论哪种，都不是把依赖写成可选能解决的。
            throw new IllegalArgumentException("stockJournal must not be null");
        }
        this.stockJournal = stockJournal;
        this.clock = clock == null ? Clock.systemUTC() : clock;
        if (unitOfWork == null) {
            throw new IllegalArgumentException("unitOfWork must not be null："
                    + "它决定写失败之后走「补偿」还是走「整体回滚」，缺了它就没有正确答案");
        }
        this.unitOfWork = unitOfWork;
        if (timeoutSchedule == null) {
            // 这个依赖不是可选的：没有它，下单成功就没有关单消息，缺口（#25-4）会静默回来。
            // 写成"允许为 null 然后跳过入表"是这类设计里最危险的一种"灵活性"。
            throw new IllegalArgumentException("timeoutSchedule must not be null");
        }
        this.timeoutSchedule = timeoutSchedule;
        // 闸门是优化层，缺了它业务仍然正确（数据库行锁兜底），所以这里不抛异常，
        // 而是退化成旁路。这与上面三个依赖的处置刻意不同：那三个缺了会静默丢东西，
        // 这个缺了只是少挡一层请求 —— 两件事不该用同一种严厉程度。
        this.stockGate = stockGate == null ? StockGate.noop() : stockGate;
    }

    // ------------------------------------------------------------------
    // 第一段：执行本地事务
    // ------------------------------------------------------------------

    /**
     * 执行本地事务：创建订单 + 预扣库存 + 记录裁决。
     *
     * <p>本方法<b>不抛异常</b>。业务上的失败（库存不足、SKU 不存在）用
     * {@link LocalTransactionState#ROLLBACK} 表达，它对应"半消息被丢弃"这个明确结局；
     * 抛异常则会被 broker 解释成"本地事务执行失败"，行为上接近 UNKNOWN，
     * 反而让一条本该被干净丢弃的消息悬在 broker 上等回查。
     */
    @Override
    public LocalTransactionState execute(Object arg) {
        if (!(arg instanceof PlaceOrderCommand cmd)) {
            // 连订单号都拿不到，无 key 可记。这是编程错误，不是业务失败。
            log.error("本地事务入参不是下单命令，无订单号可记录，只能回滚：{}", arg);
            rolledBack.incrementAndGet();
            return LocalTransactionState.ROLLBACK;
        }

        // 幂等：producer 重试、broker 回查后的重放、补偿重投都会再进来一次。
        // 已经有裁决就直接沿用，绝不重复扣库存 —— 这行是本类最容易漏、漏了最贵的代码。
        LocalTransactionState decided = transactionLog.lookup(cmd.orderId());
        if (decided != LocalTransactionState.UNKNOWN) {
            log.info("本地事务已有裁决，沿用而不重复执行 orderId={} state={}", cmd.orderId(), decided);
            return decided;
        }

        // ★ 闸门：简历里那层「Redis Lua 原子预扣」的落点。
        //
        // 位置是刻意的 —— 在<b>读库存之前</b>，也在<b>分派之前</b>：
        //   · 在分派之前：两条写入路径（真事务 / 显式补偿）都要先过同一道准入，
        //     否则"闸门挡下多少"这个数会随存储装配而变，压测结论就无法归因；
        //   · 在读库存之前：闸门放行的请求才会去碰数据库。被拒的请求连一条连接都不占，
        //     这才是"把超卖请求挡在数据库之前"的实际含义。
        StockGate.Outcome gate = stockGate.reserve(cmd.orderId(), cmd.skuId(), cmd.quantity());
        if (gate.decision() == StockGate.Decision.REJECTED) {
            gateRejected.incrementAndGet();
            // 业务拒绝，但与"数据库说库存不足"记同一个原因码：对调用方而言它们是同一件事。
            // 区分只发生在日志与统计里（gateRejected 计数），因为排障时"是闸门拒的还是库拒的"
            // 决定了下一步该看 Redis 还是看数据库。
            log.warn("下单被库存闸门拒绝（未触碰数据库） orderId={} sku={} qty={} — {}",
                    cmd.orderId(), cmd.skuId(), cmd.quantity(), gate.detail());
            return rollback(cmd.orderId(), RollbackCause.STOCK_NOT_ENOUGH, gate.detail());
        }

        // 「怎么保证同生共死」这件事没有别的依据可用 —— 底层能不能回滚，只有 unitOfWork 知道答案。
        //
        // ⚠️ 分派必须在<b>读库存之前</b>，不能在领域判定之后：
        // 真事务下"读库存"必须是一条加锁读（见 JdbcStockRepository.find），
        // 而加锁读只有落在一个已经开启的事务里才有意义。先在事务外读一份快照、
        // 再回到事务里写回去，就是一次标准的"丢失更新" ——
        // 两个并发下单都读到 reserved=0，各自写回 1，最终少扣一件（超卖）。
        // 所以两条路径各自负责自己的"读 → 判 → 写"。
        LocalTransactionState state = unitOfWork.atomic()
                ? executeInOneTransaction(cmd)
                : executeWithCompensation(cmd);

        // ★ 闸门的撤销：闸门放行了，但数据库没认（并发抢到最后一件、SKU 被删、存储故障）。
        //
        // 为什么撤销放在<b>这里</b>而不是两条路径各自的失败分支里：那样要写五处，
        // 而"五处里漏一处"的症状是影子永久偏高 —— 该 SKU 从此一直多放行，
        // 每次都要靠数据库挡回来，闸门等于白开，且没有任何一条日志会说这件事。
        // 收在一处之后，"数据库没认"与"闸门归还"在代码里成了一句话，漏不掉。
        //
        // undoReserve 本身是幂等的（靠订单号标记键），所以这里不需要再判断"是不是真扣过"。
        if (state == LocalTransactionState.ROLLBACK && gate.admitted()) {
            stockGate.undoReserve(cmd.orderId(), cmd.skuId(), cmd.quantity());
        }
        return state;
    }

    /**
     * {@code atomic() == true} 的写法：读、判、写全在一个事务里，任一步失败即整体消失。
     *
     * <p><b>读在事务里、且是加锁读</b>这件事是本方法存在的核心理由。只说 SQL：
     * <pre>
     *   BEGIN
     *     SELECT ... FROM sku_stock WHERE sku_id = ? FOR UPDATE   ← 锁住这一行
     *     领域判定（库存够不够）
     *     UPDATE sku_stock SET reserved = ?
     *     INSERT INTO local_message ...(state = INIT)
     *     INSERT INTO trade_order ...
     *   COMMIT
     * </pre>
     * 行锁一直持有到 COMMIT，于是"另一个并发下单在判定与写回之间插进来"这条路径不存在。
     * 内存装配里没有这个能力（它只有单进程的 {@code computeIfPresent}），
     * 所以那条路径在那里靠的是"四个 Map 的写入不可分割"这个较弱的前提。
     *
     * <p>这个方法里<b>没有</b>补偿，也<b>没有</b>"孤儿关单消息"的告警 ——
     * 那两样东西都是"底层撤不回写入"的产物（见类注释）。在真事务下它们不存在，
     * 所以这里不写。少写这两段不是简化，而是<b>如实反映存储能力</b>：
     * 在一个能整体回滚的地方手工重造回滚，撤不干净还会撤重复。
     *
     * <p>业务拒绝（SKU 不存在 / 库存不足）也走"抛异常让事务回滚"这条路，而不是
     * "提前 return 一个裁决"。代价是白开一次事务，换来的是<b>只有一条失败出口</b>：
     * 少一条出口，就少一处"这条路径上忘了回滚"的可能。
     * 于是 {@link JdbcUnitOfWork.Stats#rollbackAttempts()} 会把业务拒绝也算进去 ——
     * 这是对的：它就是"事务为什么回滚"的计数，而业务拒绝正是其中的一种原因。
     */
    private LocalTransactionState executeInOneTransaction(PlaceOrderCommand cmd) {
        try {
            unitOfWork.runInTransaction(() -> {
                // 事务内的加锁读：拿不到行锁的并发下单会在这里排队，
                // 而不是拿着两份相同的快照各写回一次（丢失更新 = 超卖）。
                Optional<SkuStock> found = stockRepository.findForUpdate(cmd.skuId());
                if (found.isEmpty()) {
                    throw new Rejected(RollbackCause.SKU_NOT_FOUND, "SKU 不存在：" + cmd.skuId());
                }
                DeductOutcome outcome = StockDomainService.reserve(found.get(), cmd.quantity());
                if (outcome instanceof DeductOutcome.Rejected rejected) {
                    throw new Rejected(RollbackCause.STOCK_NOT_ENOUGH, rejected.toException().getMessage());
                }
                writeStock(((DeductOutcome.Allowed) outcome).after(), cmd);
                writeTimeoutMessage(cmd);
                writeOrder(cmd);
            });
        } catch (Rejected rejected) {
            // 业务拒绝：事务已回滚（尽管此刻可能还没写入任何数据）。
            // 裁决仍要落库 —— 它是回查的唯一数据源，与被回滚的业务数据是两件事。
            log.warn("下单被业务规则拒绝 orderId={} cause={} reason={}",
                    cmd.orderId(), rejected.cause, rejected.getMessage());
            return rollback(cmd.orderId(), rejected.cause, rejected.getMessage());
        } catch (RuntimeException e) {
            // 事务已整体回滚。这里能说的仅仅是"最早失败的是哪一处写入" ——
            // 它对排障有用（看订单表还是看消息表），但已经不是"要不要补偿"的依据了。
            RollbackCause cause = e instanceof WriteFailure failure
                    ? failure.cause
                    : RollbackCause.INTERNAL_ERROR;
            log.error("下单本地事务整体回滚 orderId={} 首处失败={} 原因={}",
                    cmd.orderId(), cause, e.getMessage(), e);
            return rollback(cmd.orderId(), cause,
                    "同事务写入失败，库存/关单消息/订单已整体回滚："
                            + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        return commit(cmd.orderId(), "订单已创建，库存已预扣 " + cmd.quantity()
                + " 件（sku=" + cmd.skuId() + "；关单消息与订单在同一本地事务内落表）");
    }

    /**
     * 业务拒绝的内部标记：用它把"这条事务该回滚、并且原因是这个"带出
     * {@link UnitOfWork#runInTransaction} 的 lambda（那里没有办法中途 return）。
     *
     * <p>它不是故障（不带堆栈、不打 ERROR），所以与 {@link WriteFailure} 分开：
     * 两者在日志与告警口径上是完全不同的东西 —— 一个是"规则说不行"，一个是"存储出问题"。
     */
    private static final class Rejected extends RuntimeException {

        private final RollbackCause cause;

        Rejected(RollbackCause cause, String message) {
            super(message);
            this.cause = cause;
        }
    }

    /**
     * {@code atomic() == false} 的写法：先读快照、在内存里判定，再按顺序写，失败时用
     * <b>领域规则</b>补偿。
     *
     * <p>顺序是「库存 → 关单消息 → 订单」，理由见类注释（失败方向不对称：宁可多一条
     * 自会失效的孤儿消息，也不能少一条凭据）。补偿用的是 {@link StockDomainService#release}
     * 而不是直接改字段，这样"释放不能超过已预扣"在补偿路径上同样生效。
     *
     * <p>为什么"读"在这里而不在 {@link #execute} 里：见 {@code execute} 里那段注释 ——
     * 两条路径各自负责自己的"读 → 判 → 写"，因为只有真事务那条路的读需要加锁。
     */
    private LocalTransactionState executeWithCompensation(PlaceOrderCommand cmd) {
        Optional<SkuStock> found = stockRepository.find(cmd.skuId());
        if (found.isEmpty()) {
            return rollback(cmd.orderId(), RollbackCause.SKU_NOT_FOUND,
                    "SKU 不存在：" + cmd.skuId());
        }
        DeductOutcome outcome = StockDomainService.reserve(found.get(), cmd.quantity());
        if (outcome instanceof DeductOutcome.Rejected rejected) {
            return rollback(cmd.orderId(), RollbackCause.STOCK_NOT_ENOUGH,
                    rejected.toException().getMessage());
        }
        SkuStock after = ((DeductOutcome.Allowed) outcome).after();

        // 先写库存：它比"写订单"更容易被后续动作影响（下游会立刻读它），
        // 而且它的失败模式单一（版本冲突），可以先落定。
        stockRepository.save(after);
        try {
            // 紧接着记一条预扣流水（#25-6）：余额 + 流水合起来才是"这一单预扣了库存"的证据。
            stockJournal.append(StockJournal.Entry.reserve(cmd.orderId(), cmd.skuId(),
                    cmd.quantity(), Instant.now(clock)));
        } catch (RuntimeException e) {
            // 余额写了、流水没写上 —— 这两本账从此不平（对账会以 STOCK_BALANCE_VS_JOURNAL 抓到）。
            // 但业务上不能继续：补偿把余额还回去并回滚。
            // ⚠️ 这里传 journalRecorded=false：那条 RESERVE 并<b>没有</b>落进流水，
            // 补一条 RELEASE 会凭空造出一条净额为负的孤儿流水（比不平更难查）。
            compensateReservation(cmd, e, false);
            return rollback(cmd.orderId(), RollbackCause.INTERNAL_ERROR,
                    "库存流水写入失败：" + e.getClass().getSimpleName() + ": " + e.getMessage());
        }

        // 第二写：关单消息（#25-5）。它与库存、订单共享同一条本地事务 ——
        // 于是"这一单该在 30 分钟后被自动关掉"从下单成功的瞬时起就是持久事实，
        // 而不是"提交之后再去排、排在半路崩了就永远没有"（#25-4 的缺口）。
        // 它排在订单<b>之前</b>是刻意的，理由见类注释（失败方向不对称）。
        try {
            timeoutSchedule.enqueueFor(cmd.orderId(), Instant.now(clock));
        } catch (RuntimeException e) {
            // 关单消息落不了地 → 这一单没有任何被自动关掉的可能。按"同一条事务"的语义
            // 必须整体回滚：把刚预扣的库存还回去（并补一条归还流水），并如实记下这条裁决。
            // （atomic()==true 的装配下不需要这一步：三处写入要么都成、要么都不成。）
            compensateReservation(cmd, e, true);
            return rollback(cmd.orderId(), RollbackCause.TIMEOUT_MESSAGE_ENQUEUE_FAILED,
                    "关单消息入表失败：" + e.getClass().getSimpleName() + ": " + e.getMessage());
        }

        try {
            orderRepository.insert(OrderRecord.created(cmd.orderId(), cmd.userId(), cmd.skuId(),
                    cmd.quantity(), cmd.amountCents(), Instant.now(clock)));
        } catch (RuntimeException e) {
            // 订单没写成功 → 这一单根本不存在 → 必须把刚预扣的库存还回去，
            // 否则库存被一个不存在的订单永久占住（内存/DB 都不会自愈）。
            // 流水侧同理：那条 RESERVE 已落，必须补一条 RELEASE 让它归零，
            // 否则对账会按 ORPHAN_STOCK_JOURNAL 报出"凭空占住"。
            // ⚠️ 此刻表里已经有那条关单消息了（内存实现没有回滚），留下的是一条孤儿。
            // 它是安全的：30 分钟后消费方读不到订单，记为「订单不存在」并跳过。
            // 但"孤儿"这件事必须能被人发现，所以这里留一条 WARN 而不是静默通过。
            compensateReservation(cmd, e, true);
            log.warn("订单写入失败但关单消息已在表里 orderId={} —— 内存实现下留下一条孤儿关单消息"
                            + "（消费方将读到「订单不存在」并跳过）；atomic()==true 的装配里它会随事务一起回滚",
                    cmd.orderId());
            return rollback(cmd.orderId(), RollbackCause.ORDER_INSERT_FAILED,
                    "写订单失败：" + e.getClass().getSimpleName() + ": " + e.getMessage());
        }

        return commit(cmd.orderId(),
                "订单已创建，库存已预扣 " + cmd.quantity() + " 件（sku=" + cmd.skuId() + "）");
    }

    // ------------------------------------------------------------------
    // 事务内的三处写入（atomic() == true 的路径专用）
    //
    // 每一处都把自己的失败包成 WriteFailure，并带上"这是哪一处"的分类。
    // 分类的用处只有一个：让对外错误码与排障方向仍然准确
    // （订单表主键冲突 → DB_CONFLICT；消息表写不进去 → 提示查消息表）。
    // ⚠️ 它<b>不是</b>"要不要补偿"的依据 —— 在同一个事务里，谁先失败都整体消失。
    // ------------------------------------------------------------------

    /**
     * 写库存余额 + 记一条预扣流水（#25-6）。
     *
     * <p>两者包在同一个 {@code try} 里，是因为它们在语义上是<b>一件事</b>：
     * "库存被这一单预扣了"这件事的证据就是"余额 +1 且流水 +1"。
     * 在 {@code atomic() == true} 的装配下，它们本就在同一个 JDBC 事务里，失败一起消失；
     * 在 {@code atomic() == false} 下，这里不隐藏那个窗口（见字段注释），
     * 而是把它如实暴露给对账。
     */
    private void writeStock(SkuStock after, PlaceOrderCommand cmd) {
        try {
            stockRepository.save(after);
            // 时间戳取注入的时钟（不是 Instant.now()）：与订单/消息的写入时刻同源，
            // 让"同一单的四条记录时间线一致"这件事在测试里可被断言。
            stockJournal.append(StockJournal.Entry.reserve(cmd.orderId(), cmd.skuId(),
                    cmd.quantity(), Instant.now(clock)));
        } catch (RuntimeException e) {
            throw new WriteFailure(RollbackCause.INTERNAL_ERROR, e);
        }
    }

    private void writeTimeoutMessage(PlaceOrderCommand cmd) {
        try {
            timeoutSchedule.enqueueFor(cmd.orderId(), Instant.now(clock));
        } catch (RuntimeException e) {
            throw new WriteFailure(RollbackCause.TIMEOUT_MESSAGE_ENQUEUE_FAILED, e);
        }
    }

    private void writeOrder(PlaceOrderCommand cmd) {
        try {
            orderRepository.insert(OrderRecord.created(cmd.orderId(), cmd.userId(), cmd.skuId(),
                    cmd.quantity(), cmd.amountCents(), Instant.now(clock)));
        } catch (RuntimeException e) {
            throw new WriteFailure(RollbackCause.ORDER_INSERT_FAILED, e);
        }
    }

    /**
     * "事务内三处写入中的某一处失败了"的内部标记。
     *
     * <p>用异常把自己带出 lambda（{@link UnitOfWork#runInTransaction} 只接受
     * {@link Runnable}，没有返回值可用），并<b>保留原始异常为 cause</b>：
     * 排障时真正要看的是那条 SQL 异常，标记只负责补上"是哪一处"。
     */
    private static final class WriteFailure extends RuntimeException {

        private final RollbackCause cause;

        WriteFailure(RollbackCause cause, RuntimeException origin) {
            super(origin.getMessage(), origin);
            this.cause = cause;
        }
    }

    /**
     * 补偿：把预扣的库存释放回去，并在需要时补一条归还流水。
     *
     * <p>刻意重新读取当前快照再走 {@link StockDomainService#release}，而不是
     * 直接写回 {@code before}：写回快照会把"我读库存之后、下单之前"发生的
     * 其他并发变更一起抹掉（丢失更新）。用当前快照 + 领域规则，至少保证
     * "释放量不超过已预扣量"这条不变量在补偿路径上也成立。
     *
     * @param journalRecorded 那条 RESERVE 流水是否已经落进流水账。
     *                        <b>为真</b>：库存已归还，必须补一条对称的 RELEASE，
     *                        让这一单的流水净额回到 0（否则对账会按 ORPHAN_STOCK_JOURNAL
     *                        报出"凭空占住"）。<b>为假</b>：RESERVE 根本没写进流水，
     *                        补 RELEASE 会造出一条净额为负的孤儿 —— 所以不能补。
     *                        这个布尔存在的唯一理由，就是让"流水这一侧也必须对称"这件事
     *                        在调用点显式可见，而不是靠调用方记得。
     */
    private void compensateReservation(PlaceOrderCommand cmd, RuntimeException cause, boolean journalRecorded) {
        try {
            Optional<SkuStock> current = stockRepository.find(cmd.skuId());
            if (current.isEmpty()) {
                log.error("补偿失败：sku={} 已不存在，{} 件预扣无法归还，需要人工对账 orderId={}",
                        cmd.skuId(), cmd.quantity(), cmd.orderId(), cause);
                return;
            }
            stockRepository.save(StockDomainService.release(current.get(), cmd.quantity()));
            if (journalRecorded) {
                stockJournal.append(StockJournal.Entry.release(cmd.orderId(), cmd.skuId(),
                        cmd.quantity(), Instant.now(clock)));
            }
            compensated.incrementAndGet();
            log.warn("已补偿：把 {} 件预扣库存归还给 sku={}（原因：本地事务后续步骤失败；流水{}）",
                    cmd.quantity(), cmd.skuId(), journalRecorded ? "已补一条归还" : "未写过预扣，故不补归还");
        } catch (RuntimeException compensationFailure) {
            // 补偿本身失败是最坏的一类：库存被永久占住，且没人会再来重试。
            // 必须打到 ERROR 并带着足够定位的信息，好让对账任务能捞出来（#25-6）。
            log.error("补偿失败：订单未创建但库存已预扣，出现库存泄漏，需要人工对账 "
                            + "orderId={} sku={} quantity={}",
                    cmd.orderId(), cmd.skuId(), cmd.quantity(), compensationFailure);
        }
    }

    // ------------------------------------------------------------------
    // 第二段：回查
    // ------------------------------------------------------------------

    /**
     * 回查本地事务状态。
     *
     * <p>这里能做且只能做的，就是读那份持久化日志。"查不到"必须原样返回
     * {@link LocalTransactionState#UNKNOWN}（由 {@link LocalTransactionLog#lookup} 保证），
     * 让 broker 稍后再问 —— 绝不能兜底成 COMMIT 或 ROLLBACK。
     */
    @Override
    public LocalTransactionState check(String bizKey) {
        checks.incrementAndGet();
        LocalTransactionState state = transactionLog.lookup(bizKey);
        if (state == LocalTransactionState.UNKNOWN) {
            log.warn("回查 orderId={} 查不到本地事务裁决，返回 UNKNOWN 等待下一次回查。"
                    + "注意：内存实现下进程重启即丢日志，这种情况最终会被丢弃（JDBC 实现见 #25-5）", bizKey);
        } else {
            log.info("回查 orderId={} -> {}", bizKey, state);
        }
        return state;
    }

    // ------------------------------------------------------------------
    // 裁决落库
    // ------------------------------------------------------------------

    private LocalTransactionState commit(String orderId, String reason) {
        committed.incrementAndGet();
        try {
            transactionLog.record(orderId, LocalTransactionState.COMMIT, RollbackCause.NONE, reason);
        } catch (RuntimeException e) {
            // 与回滚路径相反：此刻业务数据<b>已经落库</b>，事实就是"提交成功"。
            // 所以即使日志写不进去也必须返回 COMMIT —— 返回 UNKNOWN 会让回查查不到记录、
            // 最终把半消息丢弃，于是"订单存在但下游从未收到通知"。
            // 宁可投递，也不要丢：重复投递由消费方幂等兜住，漏投只能靠人工对账发现。
            log.error("提交裁决写本地事务日志失败 orderId={} —— 本次仍按 COMMIT 返回（业务数据已落库），"
                    + "但该事务无法通过回查恢复，下游需要靠对账任务补救", orderId, e);
        }
        return LocalTransactionState.COMMIT;
    }

    private LocalTransactionState rollback(String orderId, RollbackCause cause, String reason) {
        rolledBack.incrementAndGet();
        log.warn("本地事务回滚 orderId={} cause={} reason={}", orderId, cause, reason);
        try {
            transactionLog.record(orderId, LocalTransactionState.ROLLBACK, cause, reason);
        } catch (RuntimeException e) {
            // 日志写不进去，但业务数据确实一个字节都没落库。此时丢弃半消息是安全的
            // （不会造成错误投递），代价只是"日志缺失"这件可排查的事。
            // 所以这里吞掉异常并仍返回 ROLLBACK，而不是把 ROLLBACK 升级成 UNKNOWN 悬在 broker 上。
            log.error("回滚裁决写本地事务日志失败 orderId={} cause={} —— 半消息将被丢弃且无法回查恢复，"
                    + "但不会造成错误投递", orderId, cause, e);
        }
        return LocalTransactionState.ROLLBACK;
    }

    // ------------------------------------------------------------------
    // 观测
    // ------------------------------------------------------------------

    /** 执行器统计，供 {@code /api/mq/info} 与测试断言使用。 */
    public Stats stats() {
        return new Stats(committed.get(), rolledBack.get(), compensated.get(), checks.get());
    }

    /**
     * 被库存闸门挡下的请求数。
     *
     * <p>刻意<b>不</b>并进 {@link Stats}：那个 record 的四个字段同属"本地事务本身的结局"，
     * 而这个数描述的是"根本没进本地事务的请求"。混在一起会让
     * {@code committed + rolledBack} 不再等于"进过本地事务的次数"——
     * 而那个等式是压测里判断"闸门是在前面挡、还是在后面挡"的依据。
     */
    public long gateRejected() {
        return gateRejected.get();
    }

    /**
     * @param committed   提交次数
     * @param rolledBack  回滚次数
     * @param compensated 补偿（归还预扣库存）次数。<b>{@code atomic()==true} 的装配下它恒为 0</b>——
     *                    那里没有补偿可做（写入随事务整体消失）。所以这个数不为 0 就说明
     *                    跑的是内存装配，这是一个比读配置更可靠的判据。
     * @param checks      被回查次数
     */
    public record Stats(long committed, long rolledBack, long compensated, long checks) {
    }
}
