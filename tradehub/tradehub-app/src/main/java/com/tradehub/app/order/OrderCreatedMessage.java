package com.tradehub.app.order;

/**
 * 「订单已创建」消息体（线上契约）。
 *
 * <h2>为什么消息体是一个独立的 record，而不是直接序列化领域对象</h2>
 * 领域对象（{@code OrderRecord}）会随业务演进不断变化，而消息体一旦发出去就
 * <b>撤不回来</b> —— 队列里躺着的老消息永远比代码旧。把两者绑定，
 * 意味着给领域对象加一个必填字段就等于让所有历史消息反序列化失败。
 *
 * <p>独立的消息体还让"哪些字段是给下游的"这个问题有一个显式答案：
 * 这里只有下游真正需要的六个字段，没有 {@code version}、没有状态机内部信息。
 *
 * <h2>字段全部用不可空的基本类型/字符串</h2>
 * 消费方拿到消息时的第一件事通常是去查自己的库，而不是解析复杂嵌套结构。
 * 扁平结构让消费方可以只看两个字段（{@code orderId} 做幂等、{@code skuId + quantity}
 * 做业务）就开始工作，也让人在 MQ 控制台上肉眼读消息体时不至于迷路。
 *
 * <p>{@code status} 是冗余字段，但刻意保留：它让"这条消息是在哪个状态下发出的"
 * 在消息体里可查，而不用去反推当时订单表的快照 —— 排障时这个信息很值钱。
 */
public record OrderCreatedMessage(String orderId,
                                  String userId,
                                  String skuId,
                                  int quantity,
                                  long amountCents,
                                  String status) {
}
