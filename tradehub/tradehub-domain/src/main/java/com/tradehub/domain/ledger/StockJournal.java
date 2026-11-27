package com.tradehub.domain.ledger;

import java.time.Instant;
import java.util.List;

/**
 * 库存流水（<b>库存这本账的"流水账"</b>）。
 *
 * <h2>为什么余额之外还必须有一本流水</h2>
 * {@code sku_stock} 那一行是一个<b>余额</b>（{@code total} / {@code reserved}），
 * 余额的问题是：<b>它只说结果，不说过程</b>。于是下面这两个完全不同的故障，
 * 在余额上长得一模一样：
 * <pre>
 *   甲：订单 A 预扣了 2 件，超时关单后<b>没有归还</b>  → reserved 多了 2
 *   乙：订单 B 预扣了 2 件、按时归还，但订单 C 的预扣<b>压根没发生</b>  → reserved 也刚好差 2
 * </pre>
 * 只看余额，两者都是"账不平 2 件"，查下去要翻日志、对时间线。
 * 有了流水，甲是"有 RESERVE 没有 RELEASE"，乙是"有订单没有 RESERVE" ——
 * <b>一眼分得开</b>，而且能直接定位到订单号。
 *
 * <p>所以流水不是"余额的备份"，而是<b>余额的证明</b>：
 * {@code reserved} 必须等于这本流水里所有条目的带符号数量之和。
 * 对账（{@link ReconciliationService}）做的第一件事就是验这条恒等式。
 *
 * <h2>为什么不复用 {@link com.tradehub.domain.mq.LocalTransactionLog}</h2>
 * 那份日志记的是<b>本地事务的裁决</b>（COMMIT / ROLLBACK + 回滚原因），它是消息回查的依据，
 * 粒度是"一次下单事务"。而流水记的是<b>资源的每一次增减</b>，粒度是"一件库存"，
 * 而且关单归还这件事实在是<b>发生在一个完全不同的流程里</b>（延迟消息驱动），
 * 那次归还根本没有"本地事务裁决"可言。把两件事塞进一张表，会让两边都开始需要
 * 对方才有的字段（回滚原因 / SKU），然后为了兼容而允许它们为空 —— 那就是放弃强类型。
 *
 * <h2>它与业务写入的关系（关键）</h2>
 * 流水的 {@code append} 必须与对应的库存写入<b>同生共死</b>：
 * <pre>
 *   atomic() == true （真 PG）   → append 在同一个 JDBC 事务里（见 OrderTransactionExecutor）
 *   atomic() == false（内存）    → 写完余额紧接着 append；若后续失败，补偿归还也要 append 一条 RELEASE
 * </pre>
 * 第二种情况下"先写余额、后 append"这个窗口是真实存在的，而它<b>正是对账要抓的东西</b> ——
 * 不为了让它消失而引入更复杂的东西，而是承认它存在、并让它在账上可见。
 */
public interface StockJournal {

    /**
     * 追加一条流水。
     *
     * <p><b>只增不改</b>：流水一旦写下就不再被修改或删除。这不是风格问题 ——
     * 一本可以被改的流水，在对账里等于没有流水（改了流水就能把任何不平的账做平）。
     * 所以端口上刻意<b>没有</b> {@code update} / {@code delete}，
     * 就像 {@code LocalMessageStore} 上没有 {@code delete} 一样。
     */
    void append(Entry entry);

    /** 读取某个订单的全部流水（按发生时刻升序）。用于逐笔对账与排障。 */
    List<Entry> findByOrder(String orderId);

    /**
     * 一条库存流水。
     *
     * @param orderId  关联订单号。<b>不可为空</b>：脱离订单的库存增减在对账里无法归因，
     *                 而"无法归因的账"和"没有账"是等价的（本工程所有库存变动都源于订单）
     * @param skuId    SKU
     * @param quantity 本次变动的数量（<b>恒为正数</b>，方向由 {@link Kind} 表达）
     * @param kind     变动类型（预扣 / 归还）
     * @param at       发生时刻
     */
    record Entry(String orderId, String skuId, int quantity, Kind kind, Instant at) {

        public Entry {
            if (orderId == null || orderId.isBlank()) {
                throw new IllegalArgumentException("orderId must not be blank：流水必须能归因到订单");
            }
            if (skuId == null || skuId.isBlank()) {
                throw new IllegalArgumentException("skuId must not be blank");
            }
            if (quantity <= 0) {
                // 数量恒为正、方向由 kind 表达。允许负数会出现"RESERVE -2"这种条目，
                // 它的语义（是归还吗？还是写错了？）没有任何地方能回答。
                throw new IllegalArgumentException("quantity 必须为正数，方向由 kind 表达，实际 " + quantity);
            }
            if (kind == null) {
                throw new IllegalArgumentException("kind must not be null");
            }
            if (at == null) {
                throw new IllegalArgumentException("at must not be null");
            }
        }

        /** 带符号的数量：预扣为正、归还为负。余额恒等式用的就是它。 */
        public int signedQuantity() {
            return kind.sign(quantity);
        }

        /**
         * 预扣一条：下单占用库存时写。
         *
         * <p>做成工厂而不是让调用点写 {@code new Entry(..., Kind.RESERVE, ...)}：
         * 方向写反（把归还写成预扣）在代码评审时几乎看不出来，但表现出来是
         * "一本逐步漂移的账"，要盘库才能发现。工厂名把方向写在了调用处。
         */
        public static Entry reserve(String orderId, String skuId, int quantity, Instant at) {
            return new Entry(orderId, skuId, quantity, Kind.RESERVE, at);
        }

        /** 归还一条：超时关单 / 取消 / 补偿失败回滚时写。 */
        public static Entry release(String orderId, String skuId, int quantity, Instant at) {
            return new Entry(orderId, skuId, quantity, Kind.RELEASE, at);
        }
    }

    /** 库存变动方向。 */
    enum Kind {

        /** 预扣：下单占用库存。 */
        RESERVE("预扣"),

        /** 归还：超时关单/取消释放预扣（也用于"下单后续步骤失败"的补偿归还）。 */
        RELEASE("归还");

        private final String label;

        Kind(String label) {
            this.label = label;
        }

        public String getLabel() {
            return label;
        }

        /** 把恒为正数的 {@code quantity} 变成带符号的数量。 */
        public int sign(int quantity) {
            return this == RESERVE ? quantity : -quantity;
        }
    }
}
