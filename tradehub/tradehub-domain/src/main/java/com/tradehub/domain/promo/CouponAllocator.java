package com.tradehub.domain.promo;

import com.tradehub.common.exception.BizException;
import com.tradehub.common.exception.TradeErrorCode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 优惠分摊。
 *
 * <h2>为什么不能用百分比</h2>
 * 订单总优惠 100 元要摊到 3 件商品（33.33 / 33.33 / 33.34 元）时，任何"按比例浮点乘一下"
 * 的写法都会留下分币级尾差。这些尾差平时看不见，但退款时会被放大成资损：
 * 用户退掉 33.34 元那件，系统按"商品价 - 分摊优惠"退钱，如果分摊之和比总优惠少了 1 分，
 * 平台就多退了 1 分；退 10 万单就是 1000 元。金额运算全程用 {@code long}（单位：分），
 * 禁止出现 {@code double} / {@code float}。
 *
 * <h2>算法</h2>
 * <ol>
 *   <li>按金额比例向下取整分摊，保证"不会多摊"；</li>
 *   <li>把向下取整丢掉的尾差，按<b>金额从大到小</b>（金额相同按原下标升序，保证结果稳定可复现）
 *       依次补给每一项，每项最多补 1 分；</li>
 *   <li>每项分摊额不得超过该商品自身金额 —— 否则会出现负数商品行。</li>
 * </ol>
 *
 * <p>不变量（已被单测钉死）：<b>分摊结果之和 == min(总优惠, 商品金额之和)</b>。
 * 这条等式是整个退款链路能算平的前提。
 */
public final class CouponAllocator {

    private CouponAllocator() {
    }

    /**
     * 分摊优惠。
     *
     * @param totalDiscount 总优惠（分），必须 >= 0
     * @param itemAmounts   各商品金额（分），顺序即商品行顺序
     * @return 与 {@code itemAmounts} 等长的分摊结果
     */
    public static List<Allocation> allocate(long totalDiscount, List<Long> itemAmounts) {
        if (totalDiscount < 0) {
            throw BizException.of(TradeErrorCode.PARAM_INVALID, "总优惠不能为负: " + totalDiscount);
        }
        if (itemAmounts == null || itemAmounts.isEmpty()) {
            if (totalDiscount > 0) {
                throw BizException.of(TradeErrorCode.CART_EMPTY);
            }
            return List.of();
        }
        int n = itemAmounts.size();
        long amountSum = 0L;
        for (int i = 0; i < n; i++) {
            Long a = itemAmounts.get(i);
            if (a == null || a < 0) {
                throw BizException.of(TradeErrorCode.PARAM_INVALID, "第 " + i + " 行金额非法: " + a);
            }
            amountSum += a;
        }

        // 优惠大于等于总额：每件全额免掉，不产生负数行，也不"倒找钱"
        if (totalDiscount >= amountSum) {
            List<Allocation> capped = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                long amount = itemAmounts.get(i);
                capped.add(new Allocation(i, amount, amount));
            }
            return List.copyOf(capped);
        }

        long[] allocated = new long[n];
        for (int i = 0; i < n; i++) {
            // 先乘后除，且乘数在 long 范围内：itemAmount(i) 与 totalDiscount 均远小于 2^31
            allocated[i] = Math.min(itemAmounts.get(i) * totalDiscount / amountSum, itemAmounts.get(i));
        }

        long allocatedSum = 0L;
        for (long v : allocated) {
            allocatedSum += v;
        }
        long remainder = totalDiscount - allocatedSum;

        if (remainder > 0) {
            // 按金额降序补尾差；金额相同按下标升序 —— 保证同样的入参永远得到同样的结果（可复现、可对账）
            Integer[] order = new Integer[n];
            for (int i = 0; i < n; i++) {
                order[i] = i;
            }
            Comparator<Integer> byAmountDescThenIndexAsc =
                    Comparator.<Integer, Long>comparing(i -> itemAmounts.get(i)).reversed()
                            .thenComparing(Comparator.naturalOrder());
            java.util.Arrays.sort(order, byAmountDescThenIndexAsc);

            int cursor = 0;
            // 数学上 remainder <= n-1 且空余额度之和 >= remainder，所以一定能在有限轮内补完；
            // 这里仍保留轮询 + 上限保护，避免将来有人改了公式导致死循环。
            int guard = 0;
            int guardLimit = n * 2 + 16;
            while (remainder > 0 && guard++ < guardLimit) {
                Integer idx = order[cursor % n];
                long slack = itemAmounts.get(idx) - allocated[idx];
                if (slack > 0) {
                    allocated[idx]++;
                    remainder--;
                }
                cursor++;
                if (cursor % n == 0) {
                    // 完整一轮没有任何一项可补，说明公式被改坏了，直接暴露而不是静默吞掉
                    boolean anySlack = false;
                    for (int i = 0; i < n; i++) {
                        if (itemAmounts.get(i) - allocated[i] > 0) {
                            anySlack = true;
                            break;
                        }
                    }
                    if (!anySlack) {
                        throw new IllegalStateException("尾差无法分摊：remainder=" + remainder);
                    }
                }
            }
            if (remainder != 0) {
                throw new IllegalStateException("尾差分摊未收敛：remainder=" + remainder);
            }
        }

        List<Allocation> result = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            long discount = allocated[i];
            result.add(new Allocation(i, itemAmounts.get(i), discount));
        }
        return List.copyOf(result);
    }

    /**
     * 单行分摊结果。
     *
     * @param itemIndex      商品行下标
     * @param itemAmount     该行原价（分）
     * @param discountAmount 该行承担的优惠（分）
     */
    public record Allocation(int itemIndex, long itemAmount, long discountAmount) {

        public Allocation {
            if (discountAmount < 0 || discountAmount > itemAmount) {
                throw new IllegalArgumentException(
                        "分摊额必须在 [0, 商品金额] 内: discount=" + discountAmount + ", amount=" + itemAmount);
            }
        }

        /** 该行实付金额，退款时按这个数退 —— 这是分摊算法唯一的下游用途。 */
        public long payableAmount() {
            return itemAmount - discountAmount;
        }
    }
}
