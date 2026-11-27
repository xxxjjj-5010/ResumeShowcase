package com.tradehub.app.ledger;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tradehub.app.order.OrderTimeoutSchedule;
import com.tradehub.app.order.OrderTransactionExecutor;
import com.tradehub.app.storage.InMemoryCouponHoldRepository;
import com.tradehub.app.storage.InMemoryLocalMessageStore;
import com.tradehub.app.storage.InMemoryLocalTransactionLog;
import com.tradehub.app.storage.InMemoryOrderRepository;
import com.tradehub.app.storage.InMemoryStockJournal;
import com.tradehub.app.storage.InMemoryStockRepository;
import com.tradehub.app.tx.InMemoryUnitOfWork;
import com.tradehub.domain.ledger.Discrepancy;
import com.tradehub.domain.ledger.ReconciliationReport;
import com.tradehub.domain.ledger.ReconciliationService;
import com.tradehub.domain.ledger.StockJournal;
import com.tradehub.domain.ledger.TradeLedgerSnapshot;
import com.tradehub.domain.mq.DelayLevel;
import com.tradehub.domain.order.PlaceOrderCommand;
import com.tradehub.domain.stock.StockDomainService.SkuStock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 对账的<b>装配级</b>端到端测试：用真的执行器下单，再让对账任务去对这本账。
 *
 * <h2>它与 {@code ReconciliationServiceTest} 的分工</h2>
 * 那一层用的是"手搓的快照"，证明的是<b>对账规则本身</b>对；
 * 这一层用的是"真的下单链路"，证明的是<b>接线对</b>：
 * <pre>
 *   执行器写库存 → 顺带写流水（同一条调用链）→ 对账取数（InMemoryLedgerSnapshotSource）
 *   → 对账服务 → 报告。任何一环漏接，这本账都会不平。
 * </pre>
 * 单测能证明规则对，但证明不了"执行器真的去写了流水" —— 那是接线问题，
 * 只有把整条链跑起来才看得见。反之亦然。两层都需要。
 *
 * <h2>为什么第二条用例要"人为制造泄漏"</h2>
 * 因为"对账报 0"这句结论单独看是没有说服力的：一个忘了接线的对账，
 * 或者一个错到只读空表的对账，也会报 0。所以必须让它在<b>同一个装配上</b>
 * 也报得出非 0 —— 这一正一反合起来，才排除了"对账根本没在工作"这个解释。
 */
class LedgerReconciliationTest {

    private static final String SKU = "SKU-LEDGER";
    private static final String USER = "U-LEDGER";
    private static final int TOTAL = 10;
    private static final int QTY = 3;
    private static final long AMOUNT = 19900L;
    private static final String TIMEOUT_TOPIC = "TRADE_ORDER_TIMEOUT";
    private static final Clock FIXED = Clock.fixed(Instant.parse("2026-09-27T10:00:00Z"), ZoneOffset.UTC);

    private InMemoryOrderRepository orderRepository;
    private InMemoryStockRepository stockRepository;
    private InMemoryStockJournal stockJournal;
    private OrderTransactionExecutor executor;
    private ReconciliationTask task;

    @BeforeEach
    void setUp() {
        orderRepository = new InMemoryOrderRepository();
        stockRepository = new InMemoryStockRepository();
        // 刻意<b>不在这里</b>预置库存：预置会让"空库对账"这条用例名不副实
        // （一个已经存在的 SKU 本身就是 2 项可核项，emptyScope 就再也不会为真）。
        // 需要下单的用例各自调 seedStock()。
        InMemoryCouponHoldRepository couponHolds = new InMemoryCouponHoldRepository();
        InMemoryLocalTransactionLog transactionLog = new InMemoryLocalTransactionLog(FIXED);
        InMemoryLocalMessageStore messageStore = new InMemoryLocalMessageStore(FIXED);
        stockJournal = new InMemoryStockJournal();

        OrderTimeoutSchedule schedule = new OrderTimeoutSchedule(new ObjectMapper(),
                DelayLevel.MINUTES_30, 5, messageStore);
        executor = new OrderTransactionExecutor(orderRepository, stockRepository, transactionLog,
                stockJournal, new InMemoryUnitOfWork(), FIXED, schedule);

        LedgerSnapshotSource source = new InMemoryLedgerSnapshotSource(orderRepository, stockRepository,
                couponHolds, transactionLog, messageStore, stockJournal);
        task = new ReconciliationTask(source, new ReconciliationService(TIMEOUT_TOPIC), FIXED);
    }

    /** 只有真要下单的用例才需要它：下单要求 SKU 存在且有足够可售量。 */
    private void seedStock() {
        stockRepository.seed(SKU, TOTAL, 0);
    }

    private void placeOrder(String orderId) {
        executor.execute(new PlaceOrderCommand(orderId, USER, SKU, QTY, AMOUNT));
    }

    @Test
    @DisplayName("真下单后对账必须为平：差异率 0、分母不为 0")
    void realOrderYieldsCleanLedger() {
        seedStock();
        placeOrder("ORD-LEDGER-1");

        task.runOnce();
        ReconciliationReport report = task.lastReport();

        assertThat(report).isNotNull();
        assertThat(report.discrepancyCount()).isZero();
        assertThat(report.discrepancyRate()).isEqualByComparingTo("0");
        assertThat(report.emptyScope())
                .as("六大账都读到了，这是真的平，而不是「什么都没对上」")
                .isFalse();
        // 订单 1（4 项）+ SKU 1（2 项）+ 消息 1（1 项）+ 流水订单 1（1 项）= 8
        assertThat(report.checkedItems()).isEqualTo(8);
        assertThat(task.stats().runs()).isEqualTo(1);
        assertThat(task.stats().failures()).isZero();
        assertThat(task.stats().lastCheckedItems()).isEqualTo(8);
        assertThat(task.stats().lastEmptyScope()).isFalse();
    }

    @Test
    @DisplayName("同一个装配上，人为制造库存泄漏必须被对账抓到（反证「它确实在工作」）")
    void tamperedLedgerIsCaught() {
        seedStock();
        placeOrder("ORD-LEDGER-2");
        task.runOnce();
        assertThat(task.lastReport().discrepancyCount()).isZero();

        // 泄漏：只把流水补一条归还（净额变 0），却不真的归还余额 ——
        // 这正是"逐笔库存账"存在的理由：只看余额看不出问题（余额没变），
        // 但流水说了实话（这一单的净额本该是 +3，现在却是 0）。
        stockJournal.append(StockJournal.Entry.release("ORD-LEDGER-2", SKU, QTY, FIXED.instant()));

        task.runOnce();
        ReconciliationReport report = task.lastReport();

        assertThat(report.discrepancyCount())
                .as("人为制造的泄漏必须被抓到，否则「对账为平」这句话没有说服力")
                .isGreaterThan(0);
        assertThat(report.discrepancyRate()).isGreaterThan(java.math.BigDecimal.ZERO);
        assertThat(report.byKind()).containsKey(Discrepancy.Kind.ORDER_STOCK_JOURNAL_MISMATCH);
        assertThat(report.byKind()).containsKey(Discrepancy.Kind.STOCK_BALANCE_VS_JOURNAL);
    }

    @Test
    @DisplayName("空库对账：emptyScope 为真，端点必须能分辨「没对上」与「平」")
    void emptyLedgerIsEmptyScope() {
        task.runOnce();

        ReconciliationReport report = task.lastReport();
        assertThat(report.discrepancyCount()).isZero();
        assertThat(report.emptyScope()).isTrue();
        assertThat(task.stats().lastEmptyScope()).isTrue();
    }
}
