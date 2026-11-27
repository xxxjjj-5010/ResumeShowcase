package com.tradehub.domain.ledger;

import com.tradehub.domain.mq.LocalMessage;
import com.tradehub.domain.mq.LocalTransactionLog;
import com.tradehub.domain.order.OrderRecord;
import com.tradehub.domain.promo.CouponHold;
import com.tradehub.domain.stock.StockDomainService.SkuStock;

import java.util.List;

/**
 * 对账用的<b>账本快照</b>：把六本账在同一时刻抄下来，交给
 * {@link ReconciliationService} 去比对。
 *
 * <h2>为什么是"快照"而不是"让对账服务去查"</h2>
 * 两个理由，一个是可测性，一个是正确性：
 * <ol>
 *   <li><b>可测性</b>：对账规则里最贵的那类错误是"某本账根本没参与比对"或
 *       "两本账的差异被互相抵消"。要验这类错误，必须能<b>构造</b>出各种不平的账 ——
 *       而构造一个 {@code record} 比构造六个带副作用的仓储容易一个数量级。
 *       于是对账逻辑可以完全离线跑，用纯单测把每一条判据单独钉住。</li>
 *   <li><b>正确性</b>：六本账如果各查各的，就先查后查之间会有时间差，
 *       于是对账会报出"其实只是慢了一拍"的假差异 —— 这类假差异最消耗人的信任
 *       （第一次报差异你会去查，查到第十次都查不出问题时，所有人就开始忽略这个告警）。
 *       一次读齐、冻结成快照，是这个任务唯一可接受的口径。</li>
 * </ol>
 * 注意"一次读齐"仍然是<b>尽力而为</b>的：真 PG 上六条 {@code SELECT} 不在同一个事务里
 * （本轮没有为此开事务，因为对账是小时级任务，容忍一个只读窗口）。这条边界写在这里，
 * 是因为它决定了对账结论的用法：<b>差异率非 0 是"疑似不平"，不是"已确认不平"</b>，
 * 它负责把人的注意力引过去，不负责定罪。
 *
 * <h2>所有的列表都不可为 null，但可以为空</h2>
 * 空列表的含义是"这本账是空的"，而不是"不知道"。这个区别很关键：
 * 前者是一个<b>结论</b>（比如还没下单，所以库存流水为空），后者会让对账无从下手。
 * 让字段可空以表达"没查"，就等于允许对账悄悄少比一本账还宣称"差异率为 0"。
 *
 * @param orders       订单表（当前快照，一本订单 = 一行当前状态）
 * @param stocks       库存表（每个 SKU 一行余额）
 * @param couponHolds  优惠占用表
 * @param transactions 本地事务日志（消息回查的依据）
 * @param messages     本地消息表
 * @param stockJournal 库存流水
 */
public record TradeLedgerSnapshot(List<OrderRecord> orders,
                                  List<SkuStock> stocks,
                                  List<CouponHold> couponHolds,
                                  List<LocalTransactionLog.Entry> transactions,
                                  List<LocalMessage> messages,
                                  List<StockJournal.Entry> stockJournal) {

    public TradeLedgerSnapshot {
        // 用 List.copyOf：它同时拒收 null 元素与 null 列表。
        // 于是"忘了传某本账"会在构造点炸掉，而不是在比对时表现为"这本账是空的、
        // 所以没有差异" —— 后者是一种会自己骗自己的默认值。
        orders = List.copyOf(orders);
        stocks = List.copyOf(stocks);
        couponHolds = List.copyOf(couponHolds);
        transactions = List.copyOf(transactions);
        messages = List.copyOf(messages);
        stockJournal = List.copyOf(stockJournal);
    }

    /** 一本账都没抄到（对账的分母会是 0，结论无意义）。 */
    public boolean empty() {
        return orders.isEmpty() && stocks.isEmpty() && couponHolds.isEmpty()
                && transactions.isEmpty() && messages.isEmpty() && stockJournal.isEmpty();
    }
}
