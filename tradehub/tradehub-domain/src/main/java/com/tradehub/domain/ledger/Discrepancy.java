package com.tradehub.domain.ledger;

/**
 * 一条对账差异。
 *
 * <h2>为什么差异要有"种类"，而不是一句人类可读的字符串</h2>
 * 差异率是一个<b>数</b>，它回答"平不平"；但这个数对排障毫无帮助 ——
 * 差异率 1.2% 不会告诉你该去查库存表还是消息表。所以每条差异都必须带上
 * {@link Kind}，让自检端点能按种类聚合出 {@code byKind} 计数：
 * <pre>
 *   byKind = { STOCK_BALANCE_VS_JOURNAL: 3 }   → 库存余额与流水对不上，先看流水有没有漏写
 *   byKind = { MISSING_TIMEOUT_MESSAGE: 2 }    → 两单永远不会被自动关单，库存在被永久占用
 * </pre>
 * 两个数（差异率 + byKind）必须一起看：只报差异率是"有一批账不平"，
 * 只报 byKind 是"某类账不平了几个"，两者的用途不同。
 *
 * <h2>为什么 {@code subject} 是一个稳定的键而不是描述</h2>
 * 差异要能<b>指向具体对象</b>（订单号 / SKU），否则人拿着"库存账不平"这句话无从下手。
 * 而 {@code subject} 刻意用原始主键（订单号、SKU 编码）而不是拼接好的中文描述，
 * 是为了让它在自检端点里可被程序处理（去重、排序、按前缀筛选分片）。
 * 人类可读的部分放在 {@link #detail()} 里。
 *
 * @param kind     差异种类（用于聚合与告警分类）
 * @param subject  差异指向的对象：订单号、SKU 编码，或"全局"这类汇总对象
 * @param expected 账面应有的值（人类可读）
 * @param actual   实际读到的值（人类可读）
 * @param detail   一句话说明"这意味着什么、该去看哪里"
 */
public record Discrepancy(Kind kind, String subject, String expected, String actual, String detail) {

    public Discrepancy {
        if (kind == null) {
            throw new IllegalArgumentException("kind must not be null：没有种类的差异无法被聚合，也就无法被处置");
        }
        if (subject == null || subject.isBlank()) {
            throw new IllegalArgumentException("subject must not be blank：差异必须指向一个具体对象，否则没人能下手排查");
        }
        if (expected == null || actual == null) {
            throw new IllegalArgumentException("expected/actual must not be null（用 \"无\" 表达不存在，不要用 null）");
        }
        if (detail == null || detail.isBlank()) {
            throw new IllegalArgumentException("detail must not be blank：只报\"不平\"而不说去哪看，等于把问题原样丢回给人");
        }
    }

    /**
     * 差异种类。取值的粒度按"处置动作不同"来切，而不是按"表不同"来切 ——
     * 同一个处置动作的差异合成一种，需要不同动作的必须分开。
     */
    public enum Kind {

        /**
         * 库存余额与库存流水对不上（按 SKU）。
         *
         * <p>处置方向：查流水有没有漏写（{@code append} 失败），或有没有绕过流水直接改余额的路径。
         */
        STOCK_BALANCE_VS_JOURNAL("库存余额与流水不符"),

        /**
         * 库存余额与订单应收的量对不上（按 SKU）。
         *
         * <p>处置方向：这是<b>最严重</b>的一类 —— 它意味着"账面上的占用"与"订单说该占用的"
         * 不是同一个数，直接对应超卖（余额偏低）或库存泄漏（余额偏高）。
         */
        STOCK_BALANCE_VS_ORDERS("库存余额与订单不符"),

        /**
         * 单个订单的流水净额不等于它应有的净额（逐笔）。
         *
         * <p>处置方向：重复归还（净额为负）或漏归还（终态订单净额为正）。
         * 这一类是聚合账<b>抓不到</b>的：两单在同一 SKU 上互相抵消时，余额与订单总额都平。
         */
        ORDER_STOCK_JOURNAL_MISMATCH("订单逐笔库存不符"),

        /**
         * 流水里有净额非 0 的条目，但其订单不存在。
         *
         * <p>处置方向：本地事务回滚了但流水已写、且没有对应的补偿归还。库存被凭空占住。
         */
        ORPHAN_STOCK_JOURNAL("库存流水无对应订单"),

        /** 优惠占用的状态与订单状态不一致（订单终态却仍占着券，或反之）。 */
        COUPON_STATE_MISMATCH("优惠占用与订单状态不符"),

        /** 有优惠占用记录，但订单不存在。 */
        ORPHAN_COUPON_HOLD("优惠占用无对应订单"),

        /** 订单存在，但本地事务日志查不到 COMMIT 裁决 —— 半消息回查会答错。 */
        MISSING_COMMIT_VERDICT("订单缺少提交裁决"),

        /** 占用库存的订单没有对应的关单消息 —— 这一单永远不会被自动关单，库存在被永久占用。 */
        MISSING_TIMEOUT_MESSAGE("缺少关单消息"),

        /** 关单消息已判死（FAILED）—— 与缺失等价，但已知其存在，需要人工介入。 */
        DEAD_TIMEOUT_MESSAGE("关单消息已判死"),

        /** 关单消息指向一个不存在的订单。 */
        ORPHAN_TIMEOUT_MESSAGE("关单消息无对应订单");

        private final String label;

        Kind(String label) {
            this.label = label;
        }

        public String getLabel() {
            return label;
        }
    }
}
