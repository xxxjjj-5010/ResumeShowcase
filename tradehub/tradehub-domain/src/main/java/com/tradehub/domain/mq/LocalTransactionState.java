package com.tradehub.domain.mq;

/**
 * 本地事务的裁决结果，对应 RocketMQ 半消息回查的三分支。
 *
 * <p>刻意定义自己的枚举而不是直接用 {@code org.apache.rocketmq.client.producer.LocalTransactionState}：
 * 领域层不依赖任何 MQ 客户端。这不只是"洁癖"，而是本工程的一条硬约束 ——
 * 没有中间件时 {@code tradehub-domain} 必须能单独编译、单独跑单测。
 * 真实实现在适配层做一次 {@code switch} 映射即可，代价一行。
 *
 * <p>{@link #UNKNOWN} 是三者里最容易被忽略、也最重要的一个：
 * 它表示"本地事务的结果我此刻无法确定"，broker 会在一段时间后<b>回查</b>。
 * 很多实现把它当成 ROLLBACK 用（"不确定就先回滚，保守一点"），
 * 结果是在"本地事务其实已提交、只是响应丢包"的场景里把一份已生效的订单
 * 变成了一笔永远对不上账的悬空数据 —— 这正是对账任务要抓的东西。
 */
public enum LocalTransactionState {

    /** 本地事务成功，可以投递给消费者。 */
    COMMIT,

    /** 本地事务失败并已回滚，半消息应当被丢弃（消费者永远看不到它）。 */
    ROLLBACK,

    /** 无法判定：不投递、也不丢弃，等 broker 回查。 */
    UNKNOWN
}
