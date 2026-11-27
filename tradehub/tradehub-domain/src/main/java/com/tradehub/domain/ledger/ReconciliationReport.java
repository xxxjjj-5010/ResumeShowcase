package com.tradehub.domain.ledger;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 对账结论。
 *
 * <h2>差异率是一个"比值"，所以它必须带着分母一起发布</h2>
 * 简历上那句"对账差异率保持 0"有一个陷阱：<b>空账套的差异率恒为 0</b>。
 * 一本账都没抄到（或者对账任务压根没跑起来）时，差异数是 0、分母也是 0，
 * 于是"差异率 0%"这句话在<b>什么都没对</b>的情况下同样成立。
 *
 * <p>所以这个报告<b>必须</b>同时给出 {@link #checkedItems()}（分母），
 * 并且 {@link #emptyScope()} 单独标示"分母为 0"这个状态。
 * 判读口径（与 §1.10 的 {@code localMessage.note} 同一条纪律）：
 * <pre>
 *   checkedItems == 0            → 对账没有可比对的账，结论无意义（不是"通过"）
 *   checkedItems > 0 且差异为 0   → 真的平
 *   discrepancyCount > 0         → 按 byKind 定位是哪本账
 * </pre>
 *
 * <h2>为什么差异率用 {@link BigDecimal} 而不是 {@code double}</h2>
 * 与全工程"金额只用 long（分）"是同一条理由的两面：比率同样不该由二进制浮点表示。
 * 差异率会进简历、进告警阈值、被人拿计算器复核 —— 它必须是<b>可以被人复算出同一个数</b>的。
 * 六位小数足够表达"万分之一"级别的差异，不会再往下取（再陡的精度对处置没有增量信息）。
 *
 * @param checkedAt      本次对账的取数时刻
 * @param checkedItems   对账条目总数（差异率的<b>分母</b>）
 * @param discrepancies   差异明细（空 = 平）
 */
public record ReconciliationReport(Instant checkedAt,
                                   long checkedItems,
                                   List<Discrepancy> discrepancies) {

    /** 差异率的保留位数。 */
    private static final int SCALE = 6;

    public ReconciliationReport {
        if (checkedAt == null) {
            throw new IllegalArgumentException("checkedAt must not be null：没有取数时刻的对账结论无法判断新旧");
        }
        if (checkedItems < 0) {
            throw new IllegalArgumentException("checkedItems 不能为负，实际 " + checkedItems);
        }
        discrepancies = List.copyOf(discrepancies);
        if (discrepancies.size() > checkedItems) {
            // 差异条目数超过被检查的条目数，说明分母算错了 —— 而分母算错会让差异率
            // 看起来比真实值小，是一个"往好看的方向骗人"的错误。这里直接拒绝构造。
            //
            // 注意这条判断<b>包含</b> checkedItems == 0 的情形：分母为 0 意味着六本账一本都没读到，
            // 那时不可能有任何差异（没有可比对的对象）。若允许"分母 0 且有差异"的报告存在，
            // 差异率会算成 0，而它其实是一份"发现了一处问题但报 0%"的伪造结论。
            throw new IllegalArgumentException("差异数(" + discrepancies.size()
                    + ") 不应超过被检查条目数(" + checkedItems + ")：分母算错了会让差异率偏小");
        }
    }

    /** 差异条目数（差异率的<b>分子</b>）。 */
    public int discrepancyCount() {
        return discrepancies.size();
    }

    /** 是否平（没有任何差异）。 */
    public boolean clean() {
        return discrepancies.isEmpty();
    }

    /**
     * 分母为 0 —— 没有任何账可对。
     *
     * <p>它与 {@link #clean()} 必须分开：{@code clean()} 为 {@code true} 且
     * {@code emptyScope()} 为 {@code true} 时，结论是<b>"没对上任何账"</b>，
     * 而不是"账是平的"。把这两件事合成一个 {@code clean()} 是这类报表最常见的自欺。
     */
    public boolean emptyScope() {
        return checkedItems == 0;
    }

    /**
     * 差异率 = 差异条目数 / 被检查条目数。
     *
     * <p>分母为 0 时返回 {@code 0}（而不是抛异常或 {@code NaN}）——
     * 因为"0 差异率 + 分母为 0"这句话本身是自洽的，需要额外判断的是
     * {@link #emptyScope()}，不是这个数。让这个方法抛异常会逼调用方
     * 在每次取值前先判空，然后某一条路径上就会忘。
     */
    public BigDecimal discrepancyRate() {
        if (checkedItems == 0) {
            return BigDecimal.ZERO;
        }
        return BigDecimal.valueOf(discrepancies.size())
                .divide(BigDecimal.valueOf(checkedItems), SCALE, RoundingMode.HALF_UP);
    }

    /** 按种类聚合的差异计数（种类顺序稳定，便于人在自检端点里对比两次快照）。 */
    public Map<Discrepancy.Kind, Long> byKind() {
        Map<Discrepancy.Kind, Long> counted = new LinkedHashMap<>();
        for (Discrepancy.Kind kind : Discrepancy.Kind.values()) {
            long n = discrepancies.stream().filter(d -> d.kind() == kind).count();
            if (n > 0) {
                counted.put(kind, n);
            }
        }
        return counted;
    }
}
