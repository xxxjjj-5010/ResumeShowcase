package com.tradehub.domain.stock;

import com.tradehub.common.exception.BizException;
import com.tradehub.common.exception.TradeErrorCode;

/**
 * 库存领域服务。
 *
 * <h2>三段式库存：预扣 → 实扣 / 释放</h2>
 * 库存<b>不是一个数字，而是三个</b>：{@code total}（总量）、{@code reserved}（已预扣未付款）、
 * {@code available = total - reserved}（可售）。很多项目把库存写成一个字段加各种 if，
 * 结果是"超卖"和"库存虚高"交替出现 —— 因为"钱还没收、东西已经算卖掉了"和
 * "钱收了、东西还在账上"这两种中间态没有被显式建模。
 *
 * <pre>
 *   下单     reserve(qty):  reserved += qty                    可用量立即下降，但总量不变
 *   支付成功  commit(qty):   total -= qty; reserved -= qty       预扣转实扣
 *   超时/取消 release(qty):  reserved -= qty                    可用量归还
 * </pre>
 *
 * <h2>这一层为什么不碰 Redis 和 MQ</h2>
 * Redis Lua 预扣解决的是"高并发下别把数据库打穿"，MQ 解决的是"预扣与落库异步对齐"。
 * 但它们都只是<b>执行手段</b>；真正决定"这一单到底能不能扣"的规则只有一条：
 * {@code reserved + qty <= total}。把规则和手段分开，规则才能脱离中间件被反复验证 ——
 * 超卖这种事故，八成是规则本身在某条分支上写漏了，而不是 Redis 挂了。
 */
public final class StockDomainService {

    private StockDomainService() {
    }

    /**
     * 预扣库存。
     *
     * @return 预扣后的库存快照，或拒绝原因
     */
    public static DeductOutcome reserve(SkuStock stock, int quantity) {
        requirePositive(quantity);
        if (stock.available() < quantity) {
            return new DeductOutcome.Rejected(stock.skuId(), quantity, stock.available());
        }
        return new DeductOutcome.Allowed(stock.withReserved(stock.reserved() + quantity), quantity);
    }

    /**
     * 释放预扣（超时关单、用户取消）。
     *
     * <p><b>释放量绝不能超过已预扣量。</b>超放会让 {@code reserved} 变成负数，可售量凭空增加，
     * 于是卖出去的货比实际多 —— 这是比超卖更难排查的一种事故，因为它不报错、不告警，
     * 只在月底盘库时表现为"账面少了一批货"。这里直接拒绝，不给调用方"差不多得了"的机会。
     */
    public static SkuStock release(SkuStock stock, int quantity) {
        requirePositive(quantity);
        if (stock.reserved() < quantity) {
            throw BizException.of(TradeErrorCode.STOCK_RELEASE_EXCEED,
                    "sku=" + stock.skuId() + " 已预扣 " + stock.reserved() + "，无法释放 " + quantity);
        }
        return stock.withReserved(stock.reserved() - quantity);
    }

    /**
     * 预扣转实扣（支付成功）。
     *
     * <p>注意这里同时减 {@code total} 和 {@code reserved}：只减 reserved 会让总量虚高，
     * 只减 total 会让可用量虚低。两个动作必须原子发生 —— 在 DB 里就是一条 SQL：
     * {@code UPDATE stock SET total = total - ?, reserved = reserved - ? WHERE sku_id = ? AND reserved >= ?}
     */
    public static SkuStock commit(SkuStock stock, int quantity) {
        requirePositive(quantity);
        if (stock.reserved() < quantity) {
            throw BizException.of(TradeErrorCode.STOCK_RELEASE_EXCEED,
                    "sku=" + stock.skuId() + " 已预扣 " + stock.reserved() + "，无法实扣 " + quantity);
        }
        return new SkuStock(stock.skuId(), stock.total() - quantity, stock.reserved() - quantity);
    }

    private static void requirePositive(int quantity) {
        if (quantity <= 0) {
            throw BizException.of(TradeErrorCode.PARAM_INVALID, "库存操作数量必须为正数，实际 " + quantity);
        }
    }

    /**
     * 库存快照（不可变）。
     *
     * @param total    总量
     * @param reserved 已预扣未结算
     */
    public record SkuStock(String skuId, int total, int reserved) {

        public SkuStock {
            if (skuId == null || skuId.isBlank()) {
                throw new IllegalArgumentException("skuId must not be blank");
            }
            if (total < 0 || reserved < 0) {
                throw new IllegalArgumentException("total/reserved 不能为负: total=" + total + ", reserved=" + reserved);
            }
            if (reserved > total) {
                throw new IllegalArgumentException("已预扣大于总量: reserved=" + reserved + ", total=" + total);
            }
        }

        /** 可售量。 */
        public int available() {
            return total - reserved;
        }

        public SkuStock withReserved(int newReserved) {
            return new SkuStock(skuId, total, newReserved);
        }
    }

    /** 预扣结果。用 sealed interface 而不是"返回 null 表示失败"，让调用方必须处理两种分支。 */
    public sealed interface DeductOutcome {

        record Allowed(SkuStock after, int quantity) implements DeductOutcome {
        }

        record Rejected(String skuId, int requested, int available) implements DeductOutcome {

            /** 转成面向用户的业务异常。 */
            public BizException toException() {
                return BizException.of(TradeErrorCode.STOCK_NOT_ENOUGH,
                        "sku=" + skuId + " 请求 " + requested + " 件，仅剩 " + available + " 件");
            }
        }
    }
}
