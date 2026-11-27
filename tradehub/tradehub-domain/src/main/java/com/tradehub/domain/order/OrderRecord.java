package com.tradehub.domain.order;

import java.time.Instant;

/**
 * 订单记录（不可变快照）。
 *
 * <h2>为什么这里没有 {@code version} 字段</h2>
 * 乐观锁版本号是<b>持久化细节</b>，不是订单的业务属性：业务侧只关心"它在什么状态"，
 * 不关心"它被改过几次"。{@link OrderStateMachine#casPrepare} 已经把 CAS 需要的
 * 三元组（id / expectedStatus / targetStatus）算好了，版本号由仓储实现自己维护即可。
 * 把 version 塞进领域对象会让所有构造点都被迫填一个与业务无关的数字，
 * 而它唯一的用处是在 SQL 的 WHERE 里 —— 那就让 SQL 那边去管。
 *
 * <h2>金额单位是分，类型是 long</h2>
 * 与 {@code CouponAllocator} 保持同一口径。{@code double} 表示金额在任何规模下都是错的，
 * 而 {@code int} 在"分"为单位时上限只有 2147 万元 —— 一个企业采购订单就能顶破。
 */
public record OrderRecord(String orderId,
                          String userId,
                          String skuId,
                          int quantity,
                          long amountCents,
                          OrderStatus status,
                          Instant createdAt) {

    public OrderRecord {
        if (orderId == null || orderId.isBlank()) {
            throw new IllegalArgumentException("orderId must not be blank");
        }
        if (userId == null || userId.isBlank()) {
            throw new IllegalArgumentException("userId must not be blank");
        }
        if (skuId == null || skuId.isBlank()) {
            throw new IllegalArgumentException("skuId must not be blank");
        }
        if (quantity <= 0) {
            throw new IllegalArgumentException("quantity 必须为正数，实际 " + quantity);
        }
        if (amountCents < 0) {
            throw new IllegalArgumentException("amountCents 不能为负，实际 " + amountCents);
        }
        if (status == null) {
            throw new IllegalArgumentException("status must not be null");
        }
        if (createdAt == null) {
            throw new IllegalArgumentException("createdAt must not be null");
        }
    }

    /** 仅用于新建订单：状态固定为 {@link OrderStatus#CREATED}。 */
    public static OrderRecord created(String orderId, String userId, String skuId,
                                      int quantity, long amountCents, Instant createdAt) {
        return new OrderRecord(orderId, userId, skuId, quantity, amountCents, OrderStatus.CREATED, createdAt);
    }

    /**
     * 状态迁移后的新快照。
     *
     * <p><b>刻意不提供 {@code setStatus}</b>：状态只能通过这个方法整体替换，
     * 而它的调用点必须先从 {@link OrderStateMachine} 拿到目标状态 ——
     * 于是"状态从哪来"这个问题永远只有一条答案。
     */
    public OrderRecord withStatus(OrderStatus next) {
        return new OrderRecord(orderId, userId, skuId, quantity, amountCents, next, createdAt);
    }
}
