package com.tradehub.domain.ledger;

import com.tradehub.domain.ledger.Discrepancy.Kind;
import com.tradehub.domain.mq.DelayLevel;
import com.tradehub.domain.mq.LocalMessage;
import com.tradehub.domain.mq.LocalTransactionLog;
import com.tradehub.domain.mq.LocalTransactionLog.RollbackCause;
import com.tradehub.domain.mq.LocalTransactionState;
import com.tradehub.domain.order.OrderRecord;
import com.tradehub.domain.order.OrderStatus;
import com.tradehub.domain.promo.CouponHold;
import com.tradehub.domain.stock.StockDomainService.SkuStock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 对账服务的纯函数测试。
 *
 * <h2>这个类要证的两件事（双向断言）</h2>
 * <ol>
 *   <li><b>差异能为 0</b>：一本完全自洽的六本账，对出来必须是 0 差异 ——
 *       否则"差异率保持 0"就是一句无法成立的口号。</li>
 *   <li><b>每一类差异都能被构造出来触发</b>：{@link Kind} 的 10 个取值，
 *       每一个都要有一个用例把它单独造出来并断言被抓住 ——
 *       否则"对账覆盖了 10 类故障"只是注释里的宣称。</li>
 * </ol>
 *
 * <h2>为什么必须让对账"不碰存储"（这是这些用例能存在的前提）</h2>
 * 因为只有这样，"构造一个不平的账"才等于"构造一个 {@code record}"。
 * 如果对账自己去查库，这些用例就得往库里塞脏数据 —— 又慢又脆，
 * 最后没人愿意写，于是对账退化成一个"永远报 0"的摆设。
 *
 * <h2>判据写法：一律用 {@code byKind()} 断言"这一类被抓到了"</h2>
 * 对账的六本账<b>刻意</b>是交叉的，所以一次扰动常常会同时点亮多类差异
 * （例如"余额被改错"会同时让「余额 vs 流水」与「余额 vs 订单」不平）。
 * 这不是缺陷，恰恰是可归因性的来源：差异的<b>分布</b>指向病灶。
 * 所以这里断言的是"目标类别出现在 {@code byKind} 里"，而不是"只有这一类"。
 * 唯一断言"零差异"的地方是 {@link Clean}（那才是真正的双向断言的另一半）。
 */
class ReconciliationServiceTest {

    private static final String TIMEOUT_TOPIC = "TRADE_ORDER_TIMEOUT";
    private static final Instant AT = Instant.parse("2026-09-27T10:00:00Z");
    private static final String ORDER = "ORD-1";
    private static final String SKU = "SKU-1";
    private static final int QTY = 2;
    private static final int TOTAL = 10;
    private static final long AMOUNT = 19900L;

    private ReconciliationService service;

    @BeforeEach
    void setUp() {
        service = new ReconciliationService(TIMEOUT_TOPIC);
    }

    // ------------------------------------------------------------------
    // 造账的小工具
    // ------------------------------------------------------------------

    private static OrderRecord order(String orderId, String skuId, int qty) {
        return OrderRecord.created(orderId, "U-1", skuId, qty, AMOUNT, AT);
    }

    private static OrderRecord order(String orderId, String skuId, int qty, OrderStatus status) {
        return OrderRecord.created(orderId, "U-1", skuId, qty, AMOUNT, AT).withStatus(status);
    }

    private static LocalTransactionLog.Entry commit(String orderId) {
        return new LocalTransactionLog.Entry(orderId, LocalTransactionState.COMMIT,
                RollbackCause.NONE, "订单已创建", AT);
    }

    private static LocalMessage timeoutMessage(String orderId) {
        return LocalMessage.initial(TIMEOUT_TOPIC + ':' + orderId, TIMEOUT_TOPIC, orderId,
                "{\"orderId\":\"" + orderId + "\"}", DelayLevel.MINUTES_30, 5, AT);
    }

    /** 一条"还活着"的库存流水：预扣。 */
    private static StockJournal.Entry reserved(String orderId, String skuId, int qty) {
        return StockJournal.Entry.reserve(orderId, skuId, qty, AT);
    }

    private static StockJournal.Entry released(String orderId, String skuId, int qty) {
        return StockJournal.Entry.release(orderId, skuId, qty, AT);
    }

    /** 一本完全自洽的账：一单预扣 2 件，六本账彼此印证。 */
    private TradeLedgerSnapshot cleanLedger() {
        return new TradeLedgerSnapshot(
                List.of(order(ORDER, SKU, QTY)),
                List.of(new SkuStock(SKU, TOTAL, QTY)),
                List.of(),
                List.of(commit(ORDER)),
                List.of(timeoutMessage(ORDER)),
                List.of(reserved(ORDER, SKU, QTY)));
    }

    /** 在自洽账的基础上做修改：只替换被改动的那本账，其余保持自洽。 */
    private static TradeLedgerSnapshot with(TradeLedgerSnapshot base,
                                            List<OrderRecord> orders,
                                            List<SkuStock> stocks,
                                            List<CouponHold> holds,
                                            List<LocalTransactionLog.Entry> verdicts,
                                            List<LocalMessage> messages,
                                            List<StockJournal.Entry> journal) {
        return new TradeLedgerSnapshot(
                orders == null ? base.orders() : orders,
                stocks == null ? base.stocks() : stocks,
                holds == null ? base.couponHolds() : holds,
                verdicts == null ? base.transactions() : verdicts,
                messages == null ? base.messages() : messages,
                journal == null ? base.stockJournal() : journal);
    }

    private static <T> List<T> plus(List<T> base, List<T> extra) {
        List<T> merged = new ArrayList<>(base);
        merged.addAll(extra);
        return merged;
    }

    private ReconciliationReport reconcile(TradeLedgerSnapshot snapshot) {
        return service.reconcile(snapshot, AT);
    }

    // ------------------------------------------------------------------
    // 双向断言之一：差异能为 0
    // ------------------------------------------------------------------

    @Nested
    @DisplayName("自洽的账：差异必须为 0")
    class Clean {

        @Test
        @DisplayName("六本账彼此印证时，差异数为 0、差异率为 0 且分母不为 0")
        void cleanLedgerHasZeroDiscrepancy() {
            ReconciliationReport report = reconcile(cleanLedger());

            assertThat(report.clean()).as("自洽的账不该报任何差异").isTrue();
            assertThat(report.discrepancyCount()).isZero();
            assertThat(report.discrepancyRate()).isEqualByComparingTo("0");
            assertThat(report.emptyScope())
                    .as("分母不为 0：这是真的对上了账，而不是「什么都没对」")
                    .isFalse();
            // 分母 = 4（订单项） + 2（SKU 项） + 1（消息项） + 1（流水订单项） = 8
            assertThat(report.checkedItems()).isEqualTo(8);
        }

        @Test
        @DisplayName("已终态订单 + 归还流水：净额回到 0，同样平")
        void terminalOrderWithReleaseIsAlsoClean() {
            TradeLedgerSnapshot snapshot = new TradeLedgerSnapshot(
                    List.of(order(ORDER, SKU, QTY, OrderStatus.CANCELLED)),
                    List.of(new SkuStock(SKU, TOTAL, 0)),
                    List.of(CouponHold.held(ORDER, AMOUNT).tryRelease().orElseThrow()),
                    List.of(commit(ORDER)),
                    List.of(timeoutMessage(ORDER)),
                    List.of(reserved(ORDER, SKU, QTY), released(ORDER, SKU, QTY)));

            ReconciliationReport report = reconcile(snapshot);

            assertThat(report.clean())
                    .as("关单后归还的账是平的：净额 0 = 终态订单应有净额")
                    .isTrue();
        }
    }

    @Nested
    @DisplayName("空账套：不是「平」，是「没对上」")
    class EmptyScope {

        @Test
        @DisplayName("六本全空：clean 为真但 emptyScope 也为真（差异率 0 不具意义）")
        void emptySnapshotIsEmptyScopeNotClean() {
            ReconciliationReport report = reconcile(new TradeLedgerSnapshot(
                    List.of(), List.of(), List.of(), List.of(), List.of(), List.of()));

            assertThat(report.discrepancyCount()).isZero();
            assertThat(report.discrepancyRate()).isEqualByComparingTo("0");
            assertThat(report.emptyScope())
                    .as("这正是简历上那句陷阱的防线：空账套差异率恒为 0，必须能分辨它")
                    .isTrue();
            assertThat(report.checkedItems()).isZero();
        }
    }

    // ------------------------------------------------------------------
    // 双向断言之二：每一类差异都能被构造出来
    // ------------------------------------------------------------------

    @Nested
    @DisplayName("按订单的逐笔账")
    class PerOrder {

        @Test
        @DisplayName("ORDER_STOCK_JOURNAL_MISMATCH：订单占着库存，流水却没有对应的预扣")
        void orderWithoutReserveJournal() {
            TradeLedgerSnapshot snapshot = with(cleanLedger(), null, null, null, null, null,
                    List.of(released(ORDER, SKU, QTY))); // 净额 -2，而订单要求 +2

            ReconciliationReport report = reconcile(snapshot);

            assertThat(report.byKind()).containsKey(Kind.ORDER_STOCK_JOURNAL_MISMATCH);
        }

        @Test
        @DisplayName("MISSING_COMMIT_VERDICT：订单在库里，本地事务日志却查不到裁决")
        void missingCommitVerdict() {
            TradeLedgerSnapshot snapshot = with(cleanLedger(), null, null, null,
                    List.of(), null, null);

            ReconciliationReport report = reconcile(snapshot);

            assertThat(report.byKind()).containsKey(Kind.MISSING_COMMIT_VERDICT);
        }

        @Test
        @DisplayName("MISSING_TIMEOUT_MESSAGE：占库存的订单没有任何关单消息（永远不会被关单）")
        void missingTimeoutMessage() {
            TradeLedgerSnapshot snapshot = with(cleanLedger(), null, null, null, null,
                    List.of(), null);

            ReconciliationReport report = reconcile(snapshot);

            assertThat(report.byKind()).containsKey(Kind.MISSING_TIMEOUT_MESSAGE);
        }

        @Test
        @DisplayName("DEAD_TIMEOUT_MESSAGE：关单消息已判死（与「没有消息」分开报）")
        void deadTimeoutMessage() {
            LocalMessage dead = timeoutMessage(ORDER).deliveryFailed(AT, "投递预算耗尽");
            TradeLedgerSnapshot snapshot = with(cleanLedger(), null, null, null, null,
                    List.of(dead), null);

            ReconciliationReport report = reconcile(snapshot);

            assertThat(report.byKind())
                    .as("「已判死」与「不存在」必须分开：处置不同（一个有 lastError 可查）")
                    .containsKey(Kind.DEAD_TIMEOUT_MESSAGE);
        }

        @Test
        @DisplayName("COUPON_STATE_MISMATCH：订单还在进行，券占用却已被释放")
        void couponReleasedWhileOrderAlive() {
            CouponHold releasedHold = CouponHold.held(ORDER, AMOUNT).tryRelease().orElseThrow();
            TradeLedgerSnapshot snapshot = with(cleanLedger(), null, null,
                    List.of(releasedHold), null, null, null);

            ReconciliationReport report = reconcile(snapshot);

            assertThat(report.byKind()).containsKey(Kind.COUPON_STATE_MISMATCH);
        }
    }

    @Nested
    @DisplayName("按 SKU 的余额账")
    class PerSku {

        @Test
        @DisplayName("STOCK_BALANCE_VS_JOURNAL：余额与流水净额不等")
        void balanceDriftsFromJournal() {
            // 流水净额是 2，余额被改成 5 —— 典型「只改了余额、没改流水」
            TradeLedgerSnapshot snapshot = with(cleanLedger(), null,
                    List.of(new SkuStock(SKU, TOTAL, 5)), null, null, null, null);

            ReconciliationReport report = reconcile(snapshot);

            assertThat(report.byKind()).containsKey(Kind.STOCK_BALANCE_VS_JOURNAL);
        }

        @Test
        @DisplayName("STOCK_BALANCE_VS_ORDERS：余额与未终态订单要求的量不等")
        void balanceDriftsFromOrders() {
            // 余额 2，但订单要求占用 3（流水也改成 3 以保持「余额 vs 流水」在构造上简单）
            TradeLedgerSnapshot snapshot = with(cleanLedger(),
                    List.of(order(ORDER, SKU, 3)), null, null, null, null,
                    List.of(reserved(ORDER, SKU, 3)));

            ReconciliationReport report = reconcile(snapshot);

            assertThat(report.byKind()).containsKey(Kind.STOCK_BALANCE_VS_ORDERS);
        }
    }

    @Nested
    @DisplayName("孤儿：有记录、但没有对应的业务主体")
    class Orphans {

        @Test
        @DisplayName("ORPHAN_STOCK_JOURNAL：流水指向不存在的订单且净额非 0")
        void orphanJournal() {
            TradeLedgerSnapshot snapshot = with(cleanLedger(), null, null, null, null, null,
                    plus(cleanLedger().stockJournal(),
                            List.of(reserved("ORD-GHOST", "SKU-GHOST", 1))));

            ReconciliationReport report = reconcile(snapshot);

            assertThat(report.byKind()).containsKey(Kind.ORPHAN_STOCK_JOURNAL);
        }

        @Test
        @DisplayName("净额为 0 的孤儿流水不报（预扣后失败又补偿归还，是正常历史）")
        void zeroNetOrphanJournalIsNotReported() {
            TradeLedgerSnapshot snapshot = with(cleanLedger(), null, null, null, null, null,
                    plus(cleanLedger().stockJournal(),
                            List.of(reserved("ORD-GHOST", "SKU-1", 1), released("ORD-GHOST", "SKU-1", 1))));

            ReconciliationReport report = reconcile(snapshot);

            assertThat(report.byKind())
                    .as("资源已归位的成对记录是排障线索，不是差异；报出来只会淹没真差异")
                    .doesNotContainKey(Kind.ORPHAN_STOCK_JOURNAL);
        }

        @Test
        @DisplayName("ORPHAN_COUPON_HOLD：占用指向不存在的订单")
        void orphanCouponHold() {
            TradeLedgerSnapshot snapshot = with(cleanLedger(), null, null,
                    List.of(CouponHold.held("ORD-GHOST", AMOUNT)), null, null, null);

            ReconciliationReport report = reconcile(snapshot);

            assertThat(report.byKind()).containsKey(Kind.ORPHAN_COUPON_HOLD);
        }

        @Test
        @DisplayName("ORPHAN_TIMEOUT_MESSAGE：关单消息指向不存在的订单")
        void orphanTimeoutMessage() {
            TradeLedgerSnapshot snapshot = with(cleanLedger(), null, null, null, null,
                    plus(cleanLedger().messages(), List.of(timeoutMessage("ORD-GHOST"))), null);

            ReconciliationReport report = reconcile(snapshot);

            assertThat(report.byKind()).containsKey(Kind.ORPHAN_TIMEOUT_MESSAGE);
        }
    }

    // ------------------------------------------------------------------
    // 报告本身的不变量
    // ------------------------------------------------------------------

    @Nested
    @DisplayName("差异率与分母")
    class Rate {

        @Test
        @DisplayName("差异率 = 差异数 / 分母，保留 6 位（用 BigDecimal，可被人复算）")
        void rateUsesDenominator() {
            // 造一条孤立差异：删掉关单消息。此时分母 =
            //   4（订单项） + 2（SKU 项） + 0（占用） + 0（消息） + 1（流水订单项） = 7
            // 差异恰为 1 条（MISSING_TIMEOUT_MESSAGE），于是差异率 = 1/7 = 0.142857
            TradeLedgerSnapshot snapshot = with(cleanLedger(), null, null, null, null, List.of(), null);
            ReconciliationReport report = reconcile(snapshot);

            assertThat(report.checkedItems()).isEqualTo(7);
            assertThat(report.discrepancyCount()).isEqualTo(1);
            assertThat(report.discrepancyRate()).isEqualByComparingTo("0.142857");
        }

        @Test
        @DisplayName("差异条目数超过分母 → 拒绝构造（分母算错会让差异率偏小）")
        void reportRejectsDiscrepancyCountAboveDenominator() {
            Discrepancy d = new Discrepancy(Kind.STOCK_BALANCE_VS_JOURNAL, "SKU-1", "0", "1", "测试");
            assertThatThrownBy(() -> new ReconciliationReport(AT, 0, List.of(d)))
                    .as("分母为 0 时六本账都没读到，不可能有差异；这种报告本身就是错的")
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
