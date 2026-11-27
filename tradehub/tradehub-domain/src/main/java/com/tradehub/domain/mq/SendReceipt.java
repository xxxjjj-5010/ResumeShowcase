package com.tradehub.domain.mq;

/**
 * 一次消息投递的回执。
 *
 * <p>存在的意义是让"投递失败"变成一个<b>可以被上层处理的返回值</b>，而不是一个被吞掉的异常。
 * 本地消息表（{@code LocalMessageTable}）需要据此决定这条记录是置为 {@code SENT}
 * 还是留在 {@code INIT} 等下一轮补偿 —— 若投递失败表现为抛异常，
 * 调用方要么漏掉 try/catch（记录永远停在 INIT 且没人重投），
 * 要么把业务事务一起回滚（这恰恰是消息表想避免的事）。
 *
 * @param messageId 投递成功时的消息 ID；失败为 {@code null}
 * @param accepted  是否已成功受理。<b>普通/延迟消息</b>指 broker 已确认收到；
 *                  <b>事务消息</b>额外要求本地事务裁决为 COMMIT ——
 *                  因为本地事务回滚时半消息一样会返回 {@code SEND_OK}，
 *                  只按传输状态判定会让上层对用户谎报"下单成功"（见
 *                  {@code RocketMqMessagePublisher#receiptOf}）。
 * @param detail    失败原因，或成功时的补充信息（便于排障）
 */
public record SendReceipt(String messageId, boolean accepted, String detail) {

    public static SendReceipt accepted(String messageId) {
        return new SendReceipt(messageId, true, "OK");
    }

    public static SendReceipt accepted(String messageId, String detail) {
        return new SendReceipt(messageId, true, detail);
    }

    public static SendReceipt rejected(String detail) {
        return new SendReceipt(null, false, detail);
    }
}
