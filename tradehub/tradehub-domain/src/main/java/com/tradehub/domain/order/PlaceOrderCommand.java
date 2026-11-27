package com.tradehub.domain.order;

/**
 * 一次下单请求（本地事务的入参）。
 *
 * <h2>为什么它是领域对象，而不是 Web 层的 DTO</h2>
 * 它是<b>本地事务执行器的入参</b>，会经由 {@code MessagePublisher#sendInTransaction}
 * 的 {@code arg} 传进去。而 {@code arg} 有一个致命特性：
 * <b>回查时拿不到它</b>（见 {@code LocalTransactionExecutor}）。
 *
 * <p>把入参定义在领域层，是为了让"哪些信息只在发送那一刻可用"这件事成为类型系统的一部分：
 * 执行器里凡是需要跨回查保留的判断依据，都必须由这个对象<b>落成持久化记录</b>
 * （这里就是 {@link #orderId}），而不能指望它自己还在内存里。
 * 如果入参定义在 Web 层，迟早会有人往里加一个 {@code HttpServletRequest}
 * 或者在执行器里读 {@code RequestContextHolder} —— 那条路径在回查线程上必然为空。
 *
 * @param orderId     订单号。同时是半消息的 key、本地事务日志的主键、下游消费的幂等键
 *                    —— 四个身份必须是同一个值，否则回查时找不到自己的事务记录
 * @param userId      下单用户
 * @param skuId       商品 SKU
 * @param quantity    数量
 * @param amountCents 应付金额（分）
 */
public record PlaceOrderCommand(String orderId,
                                String userId,
                                String skuId,
                                int quantity,
                                long amountCents) {

    public PlaceOrderCommand {
        if (orderId == null || orderId.isBlank()) {
            throw new IllegalArgumentException("orderId must not be blank（它是回查唯一的线索）");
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
    }
}
