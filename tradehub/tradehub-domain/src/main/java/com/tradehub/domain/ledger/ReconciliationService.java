package com.tradehub.domain.ledger;

import com.tradehub.domain.ledger.Discrepancy.Kind;
import com.tradehub.domain.mq.LocalMessage;
import com.tradehub.domain.mq.LocalMessageState;
import com.tradehub.domain.mq.LocalTransactionLog;
import com.tradehub.domain.mq.LocalTransactionState;
import com.tradehub.domain.order.OrderRecord;
import com.tradehub.domain.order.OrderStatus;
import com.tradehub.domain.promo.CouponHold;
import com.tradehub.domain.stock.StockDomainService.SkuStock;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 对账服务：把六本账放在一起交叉验证，输出差异率。
 *
 * <h2>为什么是"六本账交叉"而不是"两本账比对"</h2>
 * 两本账互对只能回答"平不平"，回答不了"谁的错"。而把六本账两两交叉之后，
 * 每一类故障都会落在<b>一组特定角度</b>上，于是差异的分布本身就指向了病灶：
 * <pre>
 *   只有「余额 vs 流水」不平           → 流水漏写（append 失败），余额是可信的
 *   只有「余额 vs 订单」不平           → 订单状态变了但库存没跟着动
 *   两者都不平且方向一致               → 库存侧的某次增减整个丢了
 *   只有「订单逐笔」不平                → 抵消型错误（两单在同 SKU 上互相掩盖），聚合账看不见
 *   只有「提交裁决」不平                → 消息侧问题：回查会答错，业务数据未必错
 *   只有「关单消息」不平                → 库存被永久占用，且不会自愈，必须人工介入
 * </pre>
 * 这套判据的设计目标是<b>可归因</b>：每次告警都应当能直接落到"去查哪一本账"。
 *
 * <h2>为什么它一点都不碰存储</h2>
 * 入参是一份 {@link TradeLedgerSnapshot}（六本账的只读快照），出参是一份
 * {@link ReconciliationReport}。没有端口、没有时钟、没有 IO。
 * 这样做的直接收益是：<b>每一条判据都能被单独构造出来</b> ——
 * 要验"差异率真的能非 0"，只需要把快照里的某个字段改一下；
 * 而如果对账自己去查库，"构造一个不平的账"就变成了"往库里塞脏数据"，
 * 那些用例会变得又慢又脆，最后没人愿意写，于是对账就成了一个"永远报 0"的摆设。
 *
 * <h2>差异率的分母怎么算（必须写清楚，否则这个数没有意义）</h2>
 * <pre>
 *   每个订单：4 项（逐笔库存净额 / 提交裁决 / 关单消息 / 优惠占用状态）
 *   每个 SKU：2 项（余额 vs 流水 / 余额 vs 订单）
 *   每条优惠占用：1 项（其订单是否存在）
 *   每条消息：1 项（其订单是否存在）
 *   每个出现在流水里的订单：1 项（它是否存在于订单表 —— 孤儿流水判定）
 *   checkedItems = 4 * 订单数 + 2 * SKU 数 + 占用数 + 消息数 + 流水订单数
 * </pre>
 * SKU 数是<b>并集</b>（库存表 ∪ 订单 ∪ 流水），因为"订单里出现的 SKU 在库存表里没有行"
 * 本身就是一条要报出来的差异 —— 只遍历库存表会把它整个漏掉。
 *
 * <p>⚠️ 最后那一项（流水订单数）不是凑数：孤儿流水判定遍历的是<b>流水里出现过的订单号</b>，
 * 而不是订单表里的订单号 —— 后者根本不含那些孤儿。若分母少算这一项，
 * 一本"订单表为空、流水里全是孤儿"的账会出现<b>差异数 &gt; 分母</b>，
 * 而 {@link ReconciliationReport} 会因此拒绝构造（它把"分母算错"当成必须炸出来的错误）。
 * 分母必须<b>上界住</b>差异数，否则差异率这个数就没有意义。
 */
public final class ReconciliationService {

    /** 每个订单参与的对账项数（见类注释的分母表）。 */
    private static final int CHECKS_PER_ORDER = 4;

    /** 每个 SKU 参与的对账项数（见类注释的分母表）。 */
    private static final int CHECKS_PER_SKU = 2;

    /** 每个"出现在流水里的订单"参与的孤儿判定项数（见类注释的分母表）。 */
    private static final int CHECKS_PER_JOURNAL_ORDER = 1;

    /** 不存在时的展示占位。用固定文案而不是 null，是为了让报告能被直接打印出来看。 */
    private static final String ABSENT = "无";

    /** 关单消息的主题 —— 由装配层注入，不在这里写死字符串。 */
    private final String timeoutTopic;

    /**
     * @param timeoutTopic 关单消息的主题名（装配层从 topic 常量处取，见 {@code TradeTopics}）。
     *                     刻意做成参数而不是常量：主题名是<b>跨系统契约</b>，
     *                     它变化时应该只有一处改，而对账服务不该是那一处。
     */
    public ReconciliationService(String timeoutTopic) {
        if (timeoutTopic == null || timeoutTopic.isBlank()) {
            throw new IllegalArgumentException("timeoutTopic must not be blank："
                    + "缺了它，对账就不知道哪种消息代表「关单意图」，这门账会静默变成空账");
        }
        this.timeoutTopic = timeoutTopic;
    }

    /**
     * 执行一次对账。
     *
     * @param snapshot 六本账的只读快照
     * @param checkedAt 本次取数时刻（由调用方给，便于测试与回放）
     */
    public ReconciliationReport reconcile(TradeLedgerSnapshot snapshot, Instant checkedAt) {
        if (snapshot == null) {
            throw new IllegalArgumentException("snapshot must not be null");
        }
        Objects.requireNonNull(checkedAt, "checkedAt");

        List<Discrepancy> found = new ArrayList<>();

        Map<String, OrderRecord> ordersById = indexOrders(snapshot.orders());
        Map<String, SkuStock> stockBySku = indexStocks(snapshot.stocks());
        Map<String, CouponHold> holdsByOrder = indexHolds(snapshot.couponHolds());
        Map<String, LocalTransactionLog.Entry> verdicts = indexVerdicts(snapshot.transactions());
        Map<String, List<LocalMessage>> messagesByBizKey = indexMessages(snapshot.messages());
        Map<String, Integer> journalNetByOrder = new HashMap<>();
        Map<String, Set<String>> journalSkusByOrder = new HashMap<>();
        Map<String, Integer> journalNetBySku = new HashMap<>();

        indexJournal(snapshot.stockJournal(), journalNetByOrder, journalSkusByOrder, journalNetBySku);

        // ---- 按订单（逐笔账）---------------------------------------------------
        for (OrderRecord order : snapshot.orders()) {
            checkOrderAgainstJournal(order, journalNetByOrder, journalSkusByOrder, found);
            checkCouponAgainstOrder(order, holdsByOrder.get(order.orderId()), found);
            checkVerdictExists(order, verdicts.get(order.orderId()), found);
            checkTimeoutMessage(order, messagesByBizKey.get(order.orderId()), found);
        }

        // ---- 按 SKU（余额账）-------------------------------------------------
        Set<String> skuUniverse = new LinkedHashSet<>(snapshot.stocks().stream().map(SkuStock::skuId).toList());
        snapshot.orders().forEach(o -> skuUniverse.add(o.skuId()));
        snapshot.stockJournal().forEach(e -> skuUniverse.add(e.skuId()));
        for (String skuId : skuUniverse) {
            checkBalanceAgainstJournal(skuId, stockBySku.get(skuId), journalNetBySku, found);
            checkBalanceAgainstOrders(skuId, stockBySku.get(skuId), snapshot.orders(), found);
        }

        // ---- 孤儿：有记录但业务主体不存在 ---------------------------------------
        checkOrphanJournal(journalNetByOrder, ordersById, found);
        checkOrphanHolds(snapshot.couponHolds(), ordersById, found);
        checkOrphanMessages(snapshot.messages(), ordersById, found);

        long checkedItems = (long) CHECKS_PER_ORDER * snapshot.orders().size()
                + (long) CHECKS_PER_SKU * skuUniverse.size()
                + snapshot.couponHolds().size()
                + snapshot.messages().size()
                + (long) CHECKS_PER_JOURNAL_ORDER * journalNetByOrder.size();

        return new ReconciliationReport(checkedAt, checkedItems, found);
    }

    // ------------------------------------------------------------------
    // 按订单的四项
    // ------------------------------------------------------------------

    /**
     * 逐笔库存账：这一单在流水里的净额，必须等于它"此刻"应有的净额。
     *
     * <pre>
     *   订单占用库存（CREATED/PAID/SHIPPED/COMPLETED） → 净额必须是 +quantity
     *   订单已终态（CANCELLED/REFUNDED）              → 净额必须是 0
     * </pre>
     * 这条判据的两个方向对应两种事故，而且方向能区分它们：
     * <ul>
     *   <li>净额 <b>偏小</b>（终态订单仍是 +qty，或占用订单净额为 0）→ <b>漏归还</b>，
     *       库存被永久占用；</li>
     *   <li>净额<b>为负</b> → <b>重复归还</b>。这是最凶的一种：它会让 {@code reserved}
     *       被减到比真实占用更小，可售量凭空变大 ——
     *       {@code StockDomainService.release} 的校验能挡住"单次超放"，
     *       但挡不住"分两次各放一半"，而那正是这条逐笔账能抓到的。</li>
     * </ul>
     */
    private void checkOrderAgainstJournal(OrderRecord order,
                                          Map<String, Integer> netByOrder,
                                          Map<String, Set<String>> skusByOrder,
                                          List<Discrepancy> found) {
        int net = netByOrder.getOrDefault(order.orderId(), 0);
        int expected = order.status().occupiesStock() ? order.quantity() : 0;
        Set<String> skus = skusByOrder.getOrDefault(order.orderId(), Set.of());
        boolean skuMismatch = skus.stream().anyMatch(s -> !s.equals(order.skuId()));

        if (net != expected || skuMismatch) {
            String why = skuMismatch
                    ? "流水涉及 " + skus + "，而订单的 SKU 是 " + order.skuId()
                    : (net < 0 ? "净额为负 = 重复归还，可售量会凭空变大"
                               : "终态订单仍占着流水净额 = 漏归还，库存被永久占用");
            found.add(new Discrepancy(Kind.ORDER_STOCK_JOURNAL_MISMATCH, order.orderId(),
                    "净额 " + expected, "净额 " + net,
                    "订单状态=" + order.status() + "（" + order.status().getLabel() + "），数量="
                            + order.quantity() + "；" + why));
        }
    }

    /**
     * 优惠占用与订单状态一致：订单还占着库存时占用应当是 {@code HELD}，
     * 订单已终态时应当是 {@code RELEASED}。
     *
     * <p>没有占用记录<b>不算差异</b> —— 那是"本单没用券"，一条正常路径。
     * 把它算成差异会让对账在没接入券的业务上永远报警，然后这个告警就会被关掉。
     */
    private void checkCouponAgainstOrder(OrderRecord order, CouponHold hold, List<Discrepancy> found) {
        if (hold == null) {
            return;
        }
        CouponHold.State expected = order.status().occupiesStock()
                ? CouponHold.State.HELD : CouponHold.State.RELEASED;
        if (hold.state() != expected) {
            found.add(new Discrepancy(Kind.COUPON_STATE_MISMATCH, order.orderId(),
                    expected.getLabel(), hold.state().getLabel(),
                    "订单状态=" + order.status() + "；订单已终态却还占着券 = 券被永久占用（资损），"
                            + "订单还在进行却被释放 = 关单时可能重复释放"));
        }
    }

    /** 订单存在，则本地事务日志里必须有它的 COMMIT 裁决 —— 否则半消息回查会答错。 */
    private void checkVerdictExists(OrderRecord order, LocalTransactionLog.Entry entry,
                                    List<Discrepancy> found) {
        if (entry == null) {
            found.add(new Discrepancy(Kind.MISSING_COMMIT_VERDICT, order.orderId(),
                    LocalTransactionState.COMMIT.name(), ABSENT,
                    "订单在库里但本地事务日志查不到裁决，回查会返回 UNKNOWN 并最终丢弃半消息 —— "
                            + "下游永远收不到这一单的通知（漏投只能靠人工补）"));
            return;
        }
        if (entry.state() != LocalTransactionState.COMMIT) {
            found.add(new Discrepancy(Kind.MISSING_COMMIT_VERDICT, order.orderId(),
                    LocalTransactionState.COMMIT.name(), entry.state().name(),
                    "订单在库里、裁决却是" + entry.state() + "（原因 " + entry.cause() + "）—— "
                            + "两个事实互斥，必有一处写入发生了自己不该发生的事"));
        }
    }

    /**
     * 占用库存的订单必须有"未被判死"的关单消息。
     *
     * <p>这是本工程里最贵的一条缺口（#25-4 / #25-5 两轮才补上），所以对账必须能独立发现它：
     * 少了这条消息，这一单<b>永远不会被自动关单</b>，库存被永久占用，而且<b>不会自愈</b>。
     * 消息存在但已 {@code FAILED} 与"消息不存在"分开报，因为处置不同 ——
     * 前者有完整的失败原因可查（{@code lastError}），后者要查的是入表那一刻的事务。
     */
    private void checkTimeoutMessage(OrderRecord order, List<LocalMessage> timeoutMessages,
                                     List<Discrepancy> found) {
        if (!order.status().occupiesStock()) {
            // 已终态的订单不需要关单消息。它若还留着一条 CONFIRMED 消息，那是历史事实，不是差异。
            return;
        }
        List<LocalMessage> alive = timeoutMessages == null ? List.of()
                : timeoutMessages.stream().filter(m -> m.state() != LocalMessageState.FAILED).toList();
        if (alive.isEmpty()) {
            boolean existed = timeoutMessages != null && !timeoutMessages.isEmpty();
            found.add(new Discrepancy(
                    existed ? Kind.DEAD_TIMEOUT_MESSAGE : Kind.MISSING_TIMEOUT_MESSAGE,
                    order.orderId(), "1 条可用的关单消息", existed ? "仅剩已判死的消息" : ABSENT,
                    existed
                            ? "关单消息已判死（投递预算耗尽），这一单永远不会被自动关单、库存被永久占用；"
                            + "查 lastError 定位投递失败原因，并按 §自检端点的口径把它改回 INIT 重投"
                            : "订单占着库存却没有任何关单消息，这一单永远不会被自动关单、库存被永久占用；"
                            + "查下单那一刻的本地事务是否只落了订单而漏了消息"));
        }
    }

    // ------------------------------------------------------------------
    // 按 SKU 的两项
    // ------------------------------------------------------------------

    /** 余额账：{@code reserved} 必须等于流水里该 SKU 所有条目的带符号之和。 */
    private void checkBalanceAgainstJournal(String skuId, SkuStock stock,
                                            Map<String, Integer> netBySku,
                                            List<Discrepancy> found) {
        int expected = netBySku.getOrDefault(skuId, 0);
        int actual = stock == null ? -1 : stock.reserved();
        if (stock == null || actual != expected) {
            found.add(new Discrepancy(Kind.STOCK_BALANCE_VS_JOURNAL, skuId,
                    String.valueOf(expected), stock == null ? "无库存行" : String.valueOf(actual),
                    stock == null
                            ? "流水里有这个 SKU 的条目，但库存表没有它的行 —— 流水与余额连主体都对不上"
                            : "已预扣(" + actual + ") != 流水净额(" + expected + ")"
                            + (actual > expected ? "；余额偏高，典型原因是某次发放/归还只写了余额没写流水"
                                                 : "；余额偏低，典型原因是流水写了但余额没落库")));
        }
    }

    /** 订单账：{@code reserved} 必须等于"所有仍在占用库存的订单"在该 SKU 上的数量之和。 */
    private void checkBalanceAgainstOrders(String skuId, SkuStock stock,
                                           List<OrderRecord> orders,
                                           List<Discrepancy> found) {
        int expected = orders.stream()
                .filter(o -> o.skuId().equals(skuId) && o.status().occupiesStock())
                .mapToInt(OrderRecord::quantity)
                .sum();
        int actual = stock == null ? -1 : stock.reserved();
        // 注意：这一门账只报"订单要求占用"与"余额"的差异。若一个 SKU 在这两侧都是 0（只有流水提到它），
        // 不报差异 —— 那一类问题已经由「余额 vs 流水」那一门账负责，这里重复报会让人以为是两个故障。
        if (stock == null && expected == 0) {
            return;
        }
        if (stock == null || actual != expected) {
            found.add(new Discrepancy(Kind.STOCK_BALANCE_VS_ORDERS, skuId,
                    String.valueOf(expected), stock == null ? "无库存行" : String.valueOf(actual),
                    stock == null
                            ? "有订单在占这个 SKU 的库存，但库存表没有它的行 —— 超卖风险最高的一种：订单侧认为占住了，"
                            + "库存侧根本不知道这件事"
                            : "已预扣(" + actual + ") != 未终态订单要求的量(" + expected + ")，"
                            + (actual > expected
                               ? "余额偏高 = 库存泄漏（订单已取消但没归还）"
                               : "余额偏低 = 超卖风险（订单占住了但余额没记）")));
        }
    }

    // ------------------------------------------------------------------
    // 孤儿：有记录、但没有对应的业务主体
    // ------------------------------------------------------------------

    /**
     * 流水里净额非 0、却没有对应订单的条目。
     *
     * <p>净额为 0 的孤儿<b>不报</b>：那是"预扣后失败、又补偿归还"留下的成对记录，
     * 资源已经归位，它是一条正常的历史（而且是有价值的排障线索）。
     * 把这类噪音也报出来，会让真正的孤儿被发现的时间被推迟几十次告警。
     */
    private void checkOrphanJournal(Map<String, Integer> netByOrder,
                                    Map<String, OrderRecord> ordersById,
                                    List<Discrepancy> found) {
        for (Map.Entry<String, Integer> e : netByOrder.entrySet()) {
            if (e.getValue() != 0 && !ordersById.containsKey(e.getKey())) {
                found.add(new Discrepancy(Kind.ORPHAN_STOCK_JOURNAL, e.getKey(),
                        "净额 0（或存在该订单）", "净额 " + e.getValue(),
                        "流水指向一个不存在的订单且净额非 0 —— 资源被凭空占住："
                                + "本地事务回滚了但预扣流水已经写下，且没有对应的补偿归还"));
            }
        }
    }

    private void checkOrphanHolds(List<CouponHold> holds, Map<String, OrderRecord> ordersById,
                                  List<Discrepancy> found) {
        for (CouponHold hold : holds) {
            if (!ordersById.containsKey(hold.orderId())) {
                found.add(new Discrepancy(Kind.ORPHAN_COUPON_HOLD, hold.orderId(),
                        "存在该订单", ABSENT,
                        "优惠占用指向一个不存在的订单（占用 " + hold.amountCents() + " 分，状态 "
                                + hold.state() + "）—— 它永远不会被关单流程释放"));
            }
        }
    }

    private void checkOrphanMessages(List<LocalMessage> messages, Map<String, OrderRecord> ordersById,
                                     List<Discrepancy> found) {
        for (LocalMessage message : messages) {
            if (timeoutTopic.equals(message.topic()) && !ordersById.containsKey(message.bizKey())) {
                found.add(new Discrepancy(Kind.ORPHAN_TIMEOUT_MESSAGE, message.bizKey(),
                        "存在该订单", ABSENT,
                        "关单消息（messageId=" + message.messageId() + "，状态 " + message.state()
                                + "）指向一个不存在的订单 —— 消费方会记为「订单不存在」并跳过，"
                                + "它本身是安全的，但说明本地事务与消息的原子性出了问题"));
            }
        }
    }

    // ------------------------------------------------------------------
    // 索引
    // ------------------------------------------------------------------

    private static Map<String, OrderRecord> indexOrders(List<OrderRecord> orders) {
        Map<String, OrderRecord> byId = new HashMap<>();
        // 订单号是主键，重复在物理上不可能；这里的 put 是"存在性查询"用的索引，
        // 逐笔检查仍然遍历 orders 列表本身（见 reconcile），所以分母与检查项数永远一致。
        for (OrderRecord o : orders) {
            byId.put(o.orderId(), o);
        }
        return byId;
    }

    private static Map<String, SkuStock> indexStocks(List<SkuStock> stocks) {
        Map<String, SkuStock> bySku = new HashMap<>();
        for (SkuStock s : stocks) {
            bySku.put(s.skuId(), s);
        }
        return bySku;
    }

    private static Map<String, CouponHold> indexHolds(List<CouponHold> holds) {
        Map<String, CouponHold> byOrder = new HashMap<>();
        for (CouponHold h : holds) {
            byOrder.put(h.orderId(), h);
        }
        return byOrder;
    }

    private static Map<String, LocalTransactionLog.Entry> indexVerdicts(List<LocalTransactionLog.Entry> entries) {
        Map<String, LocalTransactionLog.Entry> byKey = new HashMap<>();
        for (LocalTransactionLog.Entry e : entries) {
            byKey.put(e.bizKey(), e);
        }
        return byKey;
    }

    private static Map<String, List<LocalMessage>> indexMessages(List<LocalMessage> messages) {
        Map<String, List<LocalMessage>> byBizKey = new HashMap<>();
        for (LocalMessage m : messages) {
            byBizKey.computeIfAbsent(m.bizKey(), k -> new ArrayList<>()).add(m);
        }
        return byBizKey;
    }

    private static void indexJournal(List<StockJournal.Entry> journal,
                                     Map<String, Integer> netByOrder,
                                     Map<String, Set<String>> skusByOrder,
                                     Map<String, Integer> netBySku) {
        for (StockJournal.Entry entry : journal) {
            netByOrder.merge(entry.orderId(), entry.signedQuantity(), Integer::sum);
            skusByOrder.computeIfAbsent(entry.orderId(), k -> new HashSet<>()).add(entry.skuId());
            netBySku.merge(entry.skuId(), entry.signedQuantity(), Integer::sum);
        }
    }
}
