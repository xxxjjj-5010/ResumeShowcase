package com.tradehub.app.ledger;

import com.tradehub.app.storage.InMemoryCouponHoldRepository;
import com.tradehub.app.storage.InMemoryLocalMessageStore;
import com.tradehub.app.storage.InMemoryLocalTransactionLog;
import com.tradehub.app.storage.InMemoryOrderRepository;
import com.tradehub.app.storage.InMemoryStockJournal;
import com.tradehub.app.storage.InMemoryStockRepository;
import com.tradehub.domain.ledger.TradeLedgerSnapshot;

/**
 * 内存装配下的账本取数（默认装配）。
 *
 * <p>它注入的是<b>具体</b>的内存仓储类型，而不是端口 —— 因为"把一张内存表倒成列表"
 * 这个能力只存在于内存实现上（{@code snapshot()} 是便利方法，不在端口里，
 * 与 {@code TradeDiagnosticsController} 的口径一致）。而本类与那些内存 Bean
 * 由<b>同一个条件</b>（{@code tradehub.storage.enabled=false}）装配，
 * 所以它们的类型在编译期就是确定的，不需要能力探测。
 *
 * <h2>顺序不重要，但集合的"完备性"重要</h2>
 * 六本账被逐个抄下，抄的过程中系统仍在写。对账容忍这一点（见 {@link TradeLedgerSnapshot}），
 * 但<b>不允许少抄一本</b> —— 少一本不会报错，只会让差异率凭空变好看。
 * 所以这里没有任何"某一本账为空就跳过"的分支。
 */
public class InMemoryLedgerSnapshotSource implements LedgerSnapshotSource {

    private final InMemoryOrderRepository orders;
    private final InMemoryStockRepository stocks;
    private final InMemoryCouponHoldRepository couponHolds;
    private final InMemoryLocalTransactionLog transactions;
    private final InMemoryLocalMessageStore messages;
    private final InMemoryStockJournal stockJournal;

    public InMemoryLedgerSnapshotSource(InMemoryOrderRepository orders,
                                        InMemoryStockRepository stocks,
                                        InMemoryCouponHoldRepository couponHolds,
                                        InMemoryLocalTransactionLog transactions,
                                        InMemoryLocalMessageStore messages,
                                        InMemoryStockJournal stockJournal) {
        this.orders = orders;
        this.stocks = stocks;
        this.couponHolds = couponHolds;
        this.transactions = transactions;
        this.messages = messages;
        this.stockJournal = stockJournal;
    }

    @Override
    public TradeLedgerSnapshot snapshot() {
        return new TradeLedgerSnapshot(orders.snapshot(), stocks.snapshot(), couponHolds.snapshot(),
                transactions.snapshot(), messages.snapshot(), stockJournal.snapshot());
    }
}
