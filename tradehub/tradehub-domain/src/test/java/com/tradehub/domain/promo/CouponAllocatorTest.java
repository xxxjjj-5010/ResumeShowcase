package com.tradehub.domain.promo;

import com.tradehub.common.exception.BizException;
import com.tradehub.domain.promo.CouponAllocator.Allocation;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("CouponAllocator 优惠分摊")
class CouponAllocatorTest {

    private static long sum(List<Allocation> allocations) {
        return allocations.stream().mapToLong(Allocation::discountAmount).sum();
    }

    private static long payableSum(List<Allocation> allocations) {
        return allocations.stream().mapToLong(Allocation::payableAmount).sum();
    }

    @Nested
    @DisplayName("守恒不变量")
    class Conservation {

        @Test
        @DisplayName("整除场景：300 分优惠按 1:1:1 摊到 300/300/300 分，各 100")
        void evenSplit() {
            List<Allocation> r = CouponAllocator.allocate(300L, List.of(300L, 300L, 300L));

            assertThat(r).hasSize(3);
            assertThat(r).extracting(Allocation::discountAmount).containsExactly(100L, 100L, 100L);
            assertThat(sum(r)).isEqualTo(300L);
        }

        @Test
        @DisplayName("除不尽场景：100 分摊到 3333/3333/3334 分，必须恰好摊完且不超行金额")
        void remainderIsDistributed() {
            List<Allocation> r = CouponAllocator.allocate(100L, List.of(3333L, 3333L, 3334L));

            assertThat(sum(r)).as("分摊之和必须严格等于总优惠").isEqualTo(100L);
            assertThat(r.get(2).discountAmount()).as("尾差补给金额最大的一行").isEqualTo(34L);
            assertThat(r).allSatisfy(a -> assertThat(a.discountAmount()).isBetween(0L, a.itemAmount()));
        }

        @Test
        @DisplayName("1 分钱优惠只落在一行上，且落给金额最大的那行")
        void oneCent() {
            List<Allocation> r = CouponAllocator.allocate(1L, List.of(100L, 200L, 300L));

            assertThat(sum(r)).isEqualTo(1L);
            assertThat(r.get(2).discountAmount()).isEqualTo(1L);
            assertThat(r.get(0).discountAmount()).isZero();
            assertThat(r.get(1).discountAmount()).isZero();
        }

        @Test
        @DisplayName("金额相同时按下标升序补尾差 —— 同样入参必须得到同样结果，否则对账没法复现")
        void tieBreakIsStable() {
            List<Allocation> r1 = CouponAllocator.allocate(1L, List.of(100L, 100L));
            List<Allocation> r2 = CouponAllocator.allocate(1L, List.of(100L, 100L));

            assertThat(r1).isEqualTo(r2);
            assertThat(r1.get(0).discountAmount()).isEqualTo(1L);
            assertThat(r1.get(1).discountAmount()).isZero();
        }
    }

    @Nested
    @DisplayName("边界与封顶")
    class Boundaries {

        @Test
        @DisplayName("零优惠：全部为 0，实付等于原价")
        void zeroDiscount() {
            List<Allocation> r = CouponAllocator.allocate(0L, List.of(500L, 500L));

            assertThat(sum(r)).isZero();
            assertThat(payableSum(r)).isEqualTo(1000L);
        }

        @Test
        @DisplayName("优惠等于总额：每件全额免，实付 0，不出现负数行")
        void discountEqualsTotal() {
            List<Allocation> r = CouponAllocator.allocate(1000L, List.of(500L, 500L));

            assertThat(r).extracting(Allocation::discountAmount).containsExactly(500L, 500L);
            assertThat(payableSum(r)).isZero();
        }

        @Test
        @DisplayName("优惠大于总额：封顶到总额，绝不倒找钱给用户")
        void discountExceedsTotal() {
            List<Allocation> r = CouponAllocator.allocate(99999L, List.of(500L, 500L));

            assertThat(sum(r)).as("分摊之和 = min(总优惠, 商品总额)").isEqualTo(1000L);
            assertThat(payableSum(r)).isZero();
            assertThat(r).allSatisfy(a -> assertThat(a.payableAmount()).isGreaterThanOrEqualTo(0L));
        }

        @Test
        @DisplayName("单件商品独自承担全部优惠")
        void singleItem() {
            List<Allocation> r = CouponAllocator.allocate(500L, List.of(1234L));

            assertThat(r).hasSize(1);
            assertThat(r.get(0).discountAmount()).isEqualTo(500L);
            assertThat(r.get(0).payableAmount()).isEqualTo(734L);
        }

        @Test
        @DisplayName("空购物车：0 优惠返回空，正优惠直接报错（A0301）")
        void emptyCart() {
            assertThat(CouponAllocator.allocate(0L, List.of())).isEmpty();
            assertThatThrownBy(() -> CouponAllocator.allocate(100L, List.of()))
                    .isInstanceOf(BizException.class)
                    .satisfies(e -> assertThat(((BizException) e).getCode()).isEqualTo("A0301"));
        }

        @Test
        @DisplayName("负数优惠 / 负数行金额一律拒绝")
        void illegalInput() {
            assertThatThrownBy(() -> CouponAllocator.allocate(-1L, List.of(100L)))
                    .isInstanceOf(BizException.class)
                    .hasMessageContaining("不能为负");
            assertThatThrownBy(() -> CouponAllocator.allocate(10L, List.of(100L, -5L)))
                    .isInstanceOf(BizException.class);
        }
    }

    @Nested
    @DisplayName("随机化压力：守恒不变量在任意输入下都必须成立")
    class PropertyBased {

        @Test
        @DisplayName("1000 组随机输入，逐组验证 Σ分摊 == min(总优惠, 商品总额) 且每行不超行金额")
        void invariantsHoldForRandomInputs() {
            Random random = new Random(20260324L); // 固定种子，失败可复现
            for (int round = 0; round < 1000; round++) {
                int itemCount = 1 + random.nextInt(12);
                List<Long> amounts = java.util.stream.LongStream
                        .range(0, itemCount)
                        .map(i -> (long) random.nextInt(500_000) + 1)
                        .boxed()
                        .toList();
                long totalAmount = amounts.stream().mapToLong(Long::longValue).sum();
                long discount = (long) random.nextInt((int) Math.min(totalAmount + 1000, 2_000_000));

                List<Allocation> r = CouponAllocator.allocate(discount, amounts);

                assertThat(r).as("round=%d 行数必须与输入一致", round).hasSize(itemCount);
                assertThat(sum(r))
                        .as("round=%d discount=%d amounts=%s", round, discount, amounts)
                        .isEqualTo(Math.min(discount, totalAmount));
                assertThat(payableSum(r))
                        .as("round=%d 实付之和 = 商品总额 - 实际分摊额", round)
                        .isEqualTo(totalAmount - Math.min(discount, totalAmount));
                for (int i = 0; i < itemCount; i++) {
                    Allocation a = r.get(i);
                    assertThat(a.itemIndex()).isEqualTo(i);
                    assertThat(a.itemAmount()).isEqualTo(amounts.get(i));
                    assertThat(a.discountAmount()).isBetween(0L, amounts.get(i));
                }
            }
        }
    }
}
