package com.tradehub.domain.stock;

import com.tradehub.common.exception.BizException;
import com.tradehub.domain.stock.StockDomainService.DeductOutcome;
import com.tradehub.domain.stock.StockDomainService.SkuStock;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("StockDomainService 库存三段式：预扣 / 实扣 / 释放")
class StockDomainServiceTest {

    private static SkuStock stock(int total, int reserved) {
        return new SkuStock("SKU-1", total, reserved);
    }

    @Nested
    @DisplayName("预扣 reserve")
    class Reserve {

        @Test
        @DisplayName("预扣成功：可售量下降，总量不变")
        void reserveOk() {
            DeductOutcome outcome = StockDomainService.reserve(stock(100, 0), 3);

            assertThat(outcome).isInstanceOf(DeductOutcome.Allowed.class);
            SkuStock after = ((DeductOutcome.Allowed) outcome).after();
            assertThat(after.reserved()).isEqualTo(3);
            assertThat(after.total()).as("预扣不动总量，只占额度").isEqualTo(100);
            assertThat(after.available()).isEqualTo(97);
        }

        @Test
        @DisplayName("可售量正好等于请求量时允许，不差一分钱")
        void exactAvailableAllowed() {
            assertThat(StockDomainService.reserve(stock(10, 7), 3))
                    .isInstanceOf(DeductOutcome.Allowed.class);
        }

        @Test
        @DisplayName("超出可售量被拒绝，拒绝原因里带够用的信息量")
        void reserveRejected() {
            DeductOutcome outcome = StockDomainService.reserve(stock(10, 7), 4);

            assertThat(outcome).isInstanceOf(DeductOutcome.Rejected.class);
            DeductOutcome.Rejected rejected = (DeductOutcome.Rejected) outcome;
            assertThat(rejected.skuId()).isEqualTo("SKU-1");
            assertThat(rejected.requested()).isEqualTo(4);
            assertThat(rejected.available()).isEqualTo(3);
            assertThat(rejected.toException().getCode()).isEqualTo("A0201");
        }

        @Test
        @DisplayName("库存全被预扣后，任何再预扣都被拒绝（防超卖的第一道闸）")
        void fullyReservedRejectsEverything() {
            SkuStock s = stock(5, 5);
            assertThat(s.available()).isZero();
            assertThat(StockDomainService.reserve(s, 1)).isInstanceOf(DeductOutcome.Rejected.class);
        }

        @Test
        @DisplayName("原对象不可变，预扣返回新快照")
        void immutability() {
            SkuStock original = stock(100, 0);
            StockDomainService.reserve(original, 10);
            assertThat(original.reserved()).as("原快照必须没被改").isZero();
            assertThat(original.available()).isEqualTo(100);
        }
    }

    @Nested
    @DisplayName("释放 release")
    class Release {

        @Test
        @DisplayName("释放后额度归还，可售量恢复")
        void releaseBack() {
            SkuStock s = ((DeductOutcome.Allowed) StockDomainService.reserve(stock(100, 0), 30)).after();
            SkuStock released = StockDomainService.release(s, 30);

            assertThat(released.reserved()).isZero();
            assertThat(released.available()).isEqualTo(100);
            assertThat(released.total()).isEqualTo(100);
        }

        @Test
        @DisplayName("重复释放同一笔预扣必须报错，否则库存虚增、账实不符")
        void doubleReleaseRejected() {
            SkuStock afterReserve = new SkuStock("SKU-1", 100, 5);
            SkuStock afterFirstRelease = StockDomainService.release(afterReserve, 5);

            assertThatThrownBy(() -> StockDomainService.release(afterFirstRelease, 5))
                    .isInstanceOf(BizException.class)
                    .satisfies(e -> assertThat(((BizException) e).getCode()).isEqualTo("A0202"))
                    .hasMessageContaining("无法释放");
        }

        @Test
        @DisplayName("释放量大于已预扣量直接拒绝")
        void overReleaseRejected() {
            assertThatThrownBy(() -> StockDomainService.release(stock(100, 3), 4))
                    .isInstanceOf(BizException.class)
                    .hasMessageContaining("无法释放 4");
        }

        @Test
        @DisplayName("申请取消 → 释放的补偿链：预扣 3 再释放 3，回到原点")
        void reserveThenCompensate() {
            SkuStock s0 = stock(100, 0);
            SkuStock s1 = ((DeductOutcome.Allowed) StockDomainService.reserve(s0, 3)).after();
            SkuStock s2 = StockDomainService.release(s1, 3);
            assertThat(s2).isEqualTo(s0);
        }
    }

    @Nested
    @DisplayName("实扣 commit")
    class Commit {

        @Test
        @DisplayName("支付成功：总量与已预扣同时减少，可售量不变")
        void commitMovesReservedIntoSold() {
            SkuStock afterReserve = ((DeductOutcome.Allowed) StockDomainService.reserve(stock(100, 0), 10)).after();
            assertThat(afterReserve.available()).isEqualTo(90);

            SkuStock afterCommit = StockDomainService.commit(afterReserve, 10);
            assertThat(afterCommit.total()).isEqualTo(90);
            assertThat(afterCommit.reserved()).isZero();
            assertThat(afterCommit.available())
                    .as("实扣不改变可售量 —— 额度在下单时就已扣掉了")
                    .isEqualTo(90);
        }

        @Test
        @DisplayName("只减 reserved 不减 total 会让总量虚高，本实现必须同时减")
        void commitReducesTotalAsWell() {
            SkuStock s = new SkuStock("SKU-1", 100, 10);
            assertThat(s.available()).isEqualTo(90);
            SkuStock committed = StockDomainService.commit(s, 10);
            assertThat(committed.total()).isNotEqualTo(s.total());
            assertThat(committed.available()).isEqualTo(s.available());
        }

        @Test
        @DisplayName("没预扣就想实扣 -> 报错（顺序错乱不能靠猜）")
        void commitWithoutReserve() {
            assertThatThrownBy(() -> StockDomainService.commit(stock(100, 0), 1))
                    .isInstanceOf(BizException.class)
                    .hasMessageContaining("无法实扣");
        }
    }

    @Nested
    @DisplayName("入参校验与快照不变量")
    class Validation {

        @Test
        @DisplayName("数量必须为正数")
        void positiveQuantity() {
            assertThatThrownBy(() -> StockDomainService.reserve(stock(10, 0), 0)).isInstanceOf(BizException.class);
            assertThatThrownBy(() -> StockDomainService.reserve(stock(10, 0), -1)).isInstanceOf(BizException.class);
            assertThatThrownBy(() -> StockDomainService.release(stock(10, 0), 0)).isInstanceOf(BizException.class);
            assertThatThrownBy(() -> StockDomainService.commit(stock(10, 0), 0)).isInstanceOf(BizException.class);
        }

        @Test
        @DisplayName("快照自身不允许出现 已预扣 > 总量 或负数")
        void snapshotInvariants() {
            assertThatThrownBy(() -> new SkuStock("SKU-1", 5, 6))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("已预扣大于总量");
            assertThatThrownBy(() -> new SkuStock("SKU-1", -1, 0))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new SkuStock(" ", 1, 0))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
