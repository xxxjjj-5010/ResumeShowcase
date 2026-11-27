package com.tradehub.app.order;

import com.tradehub.common.exception.TradeErrorCode;
import com.tradehub.domain.mq.LocalTransactionLog.RollbackCause;

/**
 * 下单结果。
 *
 * <h2>为什么它不是一个 boolean</h2>
 * "下单成功"在事务消息里其实是三段独立的事实，任何一段失败的原因都不一样：
 * <pre>
 *   半消息没被 broker 受理   → 网络/集群问题，可以让用户重试（B 段错误码）
 *   本地事务回滚了          → 业务拒绝，改个数量就好（A 段错误码），重试无意义
 *   broker 拒了延迟/格式校验 → 配置问题，人为介入
 * </pre>
 * 压成 boolean 之后，这三种情况在 API 上长得一模一样，用户会对着"下单失败"
 * 反复点击重试，而其中一种重试一万次也不会成功。
 *
 * @param orderId   本次生成的订单号（即使失败也返回，用于对账与排障时定位）
 * @param accepted  这一单是否<b>真的成立</b>：半消息已被受理<b>且</b>本地事务裁决为提交。
 *                  对外的语义就是"下单成功"（{@link #errorCode()} 直接返回 null）。
 *                  ⚠️ 不要用"半消息有没有被 broker 收下"来填它 —— 本地事务回滚时半消息
 *                  同样会被收下然后丢弃，那样填会让用户看到"下单成功"而库里没有订单。
 *                  这个坑由压测真实踩到过，见 {@code RocketMqMessagePublisher#receiptOf}。
 * @param messageId broker 返回的消息 ID；未被受理时为 null
 * @param detail    人类可读的说明（成功时是补充信息，失败时是原因）
 * @param cause     本地事务回滚原因码；提交成功或压根没走到本地事务时为 null
 */
public record PlaceOrderResult(String orderId,
                               boolean accepted,
                               String messageId,
                               String detail,
                               RollbackCause cause) {

    /**
     * 把回滚原因映射成对外错误码。
     *
     * <p>用 {@code switch} 表达式而不是 {@code if/else}：新增回滚原因时，
     * 这里会因为不穷尽而<b>编译失败</b>，逼着加原因的人同时决定它该怎么对外报错。
     * 换成 {@code if/else} 就会静默落进兜底分支，用户看到的错误信息与真实原因无关。
     */
    public TradeErrorCode errorCode() {
        if (accepted) {
            return null;
        }
        if (cause == null) {
            // 没走到本地事务就失败了：半消息没被受理，属于可重试的系统问题
            return TradeErrorCode.MQ_SEND_FAILED;
        }
        return switch (cause) {
            case STOCK_NOT_ENOUGH -> TradeErrorCode.STOCK_NOT_ENOUGH;
            case SKU_NOT_FOUND -> TradeErrorCode.PARAM_INVALID;
            case ORDER_INSERT_FAILED -> TradeErrorCode.DB_CONFLICT;
            // 关单消息没能与订单落在同一个本地事务里 → 整体回滚。对用户而言这与"订单写不进去"
            // 是同一种体感（B 段可重试），差别只在排障方向（消息表 vs 订单表），
            // 而那个区别留在 cause 与日志里，不必泄漏到错误码上。
            case TIMEOUT_MESSAGE_ENQUEUE_FAILED -> TradeErrorCode.SYSTEM_BUSY;
            case BAD_ARGUMENT -> TradeErrorCode.PARAM_INVALID;
            case INTERNAL_ERROR -> TradeErrorCode.SYSTEM_BUSY;
            // 提交成功却带着回滚原因，是 Entry 的构造不变量不允许的组合；
            // 真出现说明有人绕过了校验，按系统错误处理并让日志暴露它。
            case NONE -> TradeErrorCode.SYSTEM_BUSY;
        };
    }
}
