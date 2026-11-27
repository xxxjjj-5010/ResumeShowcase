package com.tradehub.domain.mq;

/**
 * 事务消息的本地事务执行器（半消息模型的"回查"另一半）。
 *
 * <h2>为什么回查方法只收 bizKey，而没有 {@code arg}</h2>
 * 这是半消息最容易踩错的地方。发送半消息时可以把一个业务对象（{@code arg}）带进去，
 * 在 {@link #execute} 里直接用它；但 broker 发起<b>回查</b>时是在<b>另一个线程、
 * 可能是几秒到几十秒之后、甚至可能是进程重启之后</b>。
 * 那时 {@code arg} 早就没了 —— 回查方法能拿到的只有那条半消息本身。
 *
 * <p>所以回查必须能<b>只凭业务主键去持久层问出结果</b>：
 * <pre>
 *   execute(arg)           → 在一个本地事务里写业务数据 + 写一条"本地事务日志"
 *   check(bizKey)          → 读那条日志：COMMITTED → COMMIT；ROLLED_BACK → ROLLBACK；
 *                            查不到（事务还没提交完）→ UNKNOWN
 * </pre>
 * 这就是"本地消息表/本地事务日志"必须存在的根本原因 —— 不是为了让代码好看，
 * 而是回查路径在物理上就拿不到内存里的上下文。
 *
 * <p>反例（真实事故形态）：把回查实现成 {@code return arg == null ? ROLLBACK : COMMIT; }
 * 或者查内存里的 {@code ConcurrentHashMap}。单机单进程演示时看起来完全正常，
 * 一旦进程重启或换成多副本，回查就永远返回 ROLLBACK/UNKNOWN，
 * 表现为"下单接口返回成功，但下游永远收不到消息"，且不报任何错。
 */
public interface LocalTransactionExecutor {

    /**
     * 执行本地事务。
     *
     * @param arg 发送半消息时带入的业务参数（只在本次调用内有效，不要指望回查时还能拿到）
     * @return 本地事务结果
     */
    LocalTransactionState execute(Object arg);

    /**
     * 回查本地事务状态。
     *
     * @param bizKey 业务主键（半消息的 key），回查时唯一可靠的信息来源
     * @return 事务结果；不确定时返回 {@link LocalTransactionState#UNKNOWN}，不要猜
     */
    LocalTransactionState check(String bizKey);
}
