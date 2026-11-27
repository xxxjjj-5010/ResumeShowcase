package com.tradehub.domain.order;

/**
 * 订单状态变更事件。
 *
 * <p>状态机用「当前状态 + 事件」两个维度决定去向，而不是让调用方直接 set 目标状态。
 * 理由：调用方只知道自己"想干什么"（支付成功、申请退款），不应知道"该变成什么"。
 * 一旦允许调用方指定目标状态，"哪些流转是合法的"就会被散落到各个 Service 里，
 * 三个月后没人能说清订单到底有几种状态。
 */
public enum OrderEvent {

    /** 支付渠道回调成功。 */
    PAY_SUCCESS("支付成功"),

    /** 支付超时，延迟消息触发关单。 */
    TIMEOUT_CLOSE("支付超时关单"),

    /** 用户主动取消。 */
    USER_CANCEL("用户取消"),

    /** 发货。 */
    SHIP("发货"),

    /** 用户确认收货。 */
    CONFIRM_RECEIPT("确认收货"),

    /** 发起退款 / 售后。 */
    APPLY_REFUND("发起退款"),

    /** 退款成功。 */
    REFUND_SUCCESS("退款成功"),

    /** 退款申请被驳回。 */
    REFUND_REJECT("退款驳回");

    private final String label;

    OrderEvent(String label) {
        this.label = label;
    }

    public String getLabel() {
        return label;
    }
}
