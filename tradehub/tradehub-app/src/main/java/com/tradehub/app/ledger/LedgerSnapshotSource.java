package com.tradehub.app.ledger;

import com.tradehub.domain.ledger.TradeLedgerSnapshot;

/**
 * 账本快照的取数口：把六本账在同一时刻抄成一份 {@link TradeLedgerSnapshot}。
 *
 * <h2>为什么它是一个独立的端口，而不是让对账服务自己去查</h2>
 * 对账服务（{@link com.tradehub.domain.ledger.ReconciliationService}）刻意<b>一点存储都不碰</b>：
 * 入参是快照、出参是报告，于是它的每一条判据都能被纯单测构造出来（这是"差异能非 0"与
 * "差异能为 0"双向断言的地基）。取数这件"必须碰存储"的事被隔离到这里，
 * 于是"换内存 / 换 PG"改的是这一个类，而不是对账规则本身。
 *
 * <h2>为什么两种装配各有一份实现，而不是一份带 {@code instanceof} 的实现</h2>
 * 内存装配与 PG 装配下的仓储是两套<b>互斥</b>的 Bean（见两个 Configuration 的类注释）。
 * 一份实现要靠 {@code instanceof} 在六个类型之间做九次判断，其中任何一次判断写错
 * （比如漏了 PG 的那个分支）都会表现为"对账任务里某一本账永远是空的" ——
 * 而"空账"与"没问题"长得一样，是最难被发现的一类错。拆成两份互斥实现之后，
 * 漏一种装配是<b>启动期</b>的 {@code NoSuchBeanDefinitionException}，
 * 不可能悄悄退化成一份空账。
 */
public interface LedgerSnapshotSource {

    /**
     * 抄下六本账的当前快照。
     *
     * <p>实现必须<b>尽力</b>做到"一次读齐"（同刻冻结）。真 PG 上这六条 {@code SELECT}
     * 本轮没有放进同一个事务（对账是小时级任务，容忍一个只读窗口），
     * 所以结论是"疑似不平"而不是"已确认不平" —— 这条边界写在
     * {@link TradeLedgerSnapshot} 的类注释里，此处不重复。
     */
    TradeLedgerSnapshot snapshot();
}
