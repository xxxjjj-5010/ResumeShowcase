package com.tradehub.app.order;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * 「订单超时关单」延迟消息的<b>线上契约</b>。
 *
 * <h2>为什么只带订单号</h2>
 * 消费方拿到消息后无论如何都要读一次订单（它必须知道"这一单此刻还停在待支付吗"），
 * 所以把 skuId / quantity 冗余进消息体<b>不会省掉任何一次读</b>，
 * 只会多一处可能与订单不一致的副本 —— 而超时关单恰恰是对"不一致"最敏感的地方：
 * 若消息体里的数量与订单里的数量不同，按哪一个归还库存？
 *
 * <p>所以这里刻意做成最小契约：消息体承担"通知"，订单表承担"事实"。
 * 数量、金额、SKU 全部只从订单读，单一来源。
 *
 * <h2>为什么加 {@code @JsonIgnoreProperties(ignoreUnknown = true)}</h2>
 * 消息体是<b>跨版本</b>的：发送方先升级、加了字段，消费方还是旧版本。
 * Jackson 默认遇到未知字段会直接抛 {@code UnrecognizedPropertyException}，
 * 于是"发送方加了个纯观测字段"就会让消费方<b>整条链路失败并进死信</b>。
 * 在消息契约上，向后兼容应当是默认行为而不是可选优化。
 *
 * @param orderId 订单号（同时是消费端幂等键与关单裁决的入参）
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record OrderTimeoutMessage(String orderId) {

    public OrderTimeoutMessage {
        if (orderId == null || orderId.isBlank()) {
            throw new IllegalArgumentException("orderId must not be blank");
        }
    }
}
