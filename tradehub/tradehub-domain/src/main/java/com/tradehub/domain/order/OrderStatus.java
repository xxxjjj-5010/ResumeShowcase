package com.tradehub.domain.order;

/**
 * 订单状态。
 *
 * <p><b>只有"已取消"和"已退款"是终态</b>。"已完成"不是终态 —— 已完成订单仍可发起售后，
 * 进入退款中。这个区别很关键：如果把"已完成"当终态，售后流程就没有合法入口，
 * 最终一定会有人在 Service 层绕过状态机直接改字段，状态机就废了。
 */
public enum OrderStatus {

    /** 待支付：下单成功、库存已预扣，等待支付回调。 */
    CREATED("待支付"),

    /** 已支付：支付渠道回调成功，库存预扣已转为实扣。 */
    PAID("已支付"),

    /** 已发货。 */
    SHIPPED("已发货"),

    /** 已完成：用户确认收货，交易结束但保留售后入口。 */
    COMPLETED("已完成"),

    /** 已取消：超时未支付自动关闭，或用户主动取消。库存已回滚。 */
    CANCELLED("已取消"),

    /** 退款中：已受理退款申请，等待渠道结果。 */
    REFUNDING("退款中"),

    /** 已退款：终态。 */
    REFUNDED("已退款");

    private final String label;

    OrderStatus(String label) {
        this.label = label;
    }

    public String getLabel() {
        return label;
    }

    /** 终态：状态机不再接受任何事件。 */
    public boolean isTerminal() {
        return this == CANCELLED || this == REFUNDED;
    }

    /** 是否占用库存（用于判断取消/退款时要不要回滚库存）。 */
    public boolean occupiesStock() {
        return this == CREATED || this == PAID || this == SHIPPED || this == COMPLETED;
    }
}
