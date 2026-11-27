package com.tradehub.domain.order;

import com.tradehub.common.exception.BizException;
import com.tradehub.common.exception.TradeErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("OrderStateMachine 订单状态机")
class OrderStateMachineTest {

    @Nested
    @DisplayName("合法流转")
    class LegalTransitions {

        @Test
        @DisplayName("待支付 -支付成功-> 已支付")
        void paySuccess() {
            assertThat(OrderStateMachine.transit(OrderStatus.CREATED, OrderEvent.PAY_SUCCESS))
                    .isEqualTo(OrderStatus.PAID);
        }

        @Test
        @DisplayName("待支付 -超时关单-> 已取消，且释放库存占用")
        void timeoutClose() {
            OrderStateMachine.CasUpdate cas = OrderStateMachine.casPrepare(OrderStatus.CREATED, OrderEvent.TIMEOUT_CLOSE);
            assertThat(cas.targetStatus()).isEqualTo(OrderStatus.CANCELLED);
            assertThat(cas.changesStockOccupation()).isTrue();
        }

        @Test
        @DisplayName("待支付 -用户取消-> 已取消")
        void userCancel() {
            assertThat(OrderStateMachine.transit(OrderStatus.CREATED, OrderEvent.USER_CANCEL))
                    .isEqualTo(OrderStatus.CANCELLED);
        }

        @Test
        @DisplayName("已支付 -发货-> 已发货 -确认收货-> 已完成")
        void shipThenConfirm() {
            OrderStatus shipped = OrderStateMachine.transit(OrderStatus.PAID, OrderEvent.SHIP);
            assertThat(shipped).isEqualTo(OrderStatus.SHIPPED);
            assertThat(OrderStateMachine.transit(shipped, OrderEvent.CONFIRM_RECEIPT))
                    .isEqualTo(OrderStatus.COMPLETED);
        }

        @Test
        @DisplayName("已完成不是终态：仍可发起售后进入退款中")
        void completedCanStillRefund() {
            assertThat(OrderStatus.COMPLETED.isTerminal()).isFalse();
            assertThat(OrderStateMachine.transit(OrderStatus.COMPLETED, OrderEvent.APPLY_REFUND))
                    .isEqualTo(OrderStatus.REFUNDING);
        }

        @Test
        @DisplayName("退款中 -退款成功-> 已退款（终态）")
        void refundSuccess() {
            OrderStatus refunded = OrderStateMachine.transit(OrderStatus.REFUNDING, OrderEvent.REFUND_SUCCESS);
            assertThat(refunded).isEqualTo(OrderStatus.REFUNDED);
            assertThat(refunded.isTerminal()).isTrue();
        }

        @Test
        @DisplayName("退款驳回回到已支付，而不是留在退款中")
        void refundRejectBackToPaid() {
            assertThat(OrderStateMachine.transit(OrderStatus.REFUNDING, OrderEvent.REFUND_REJECT))
                    .isEqualTo(OrderStatus.PAID);
        }
    }

    @Nested
    @DisplayName("非法流转必须被拒绝")
    class IllegalTransitions {

        @Test
        @DisplayName("已取消 + 支付成功 -> 拒绝（晚到的支付回调不能复活订单）")
        void payAfterCancel() {
            assertThatThrownBy(() -> OrderStateMachine.transit(OrderStatus.CANCELLED, OrderEvent.PAY_SUCCESS))
                    .isInstanceOf(BizException.class)
                    .satisfies(e -> assertThat(((BizException) e).getCode()).isEqualTo("A0102"))
                    .hasMessageContaining("终态");
        }

        @Test
        @DisplayName("待支付 -确认收货-> 拒绝（还没付钱不能收货）")
        void confirmBeforePay() {
            assertThatThrownBy(() -> OrderStateMachine.transit(OrderStatus.CREATED, OrderEvent.CONFIRM_RECEIPT))
                    .isInstanceOf(BizException.class);
        }

        @ParameterizedTest
        @EnumSource(OrderEvent.class)
        @DisplayName("已退款是终态，任何事件都被拒绝")
        void refundedIsTerminal(OrderEvent event) {
            assertThatThrownBy(() -> OrderStateMachine.transit(OrderStatus.REFUNDED, event))
                    .isInstanceOf(BizException.class)
                    .hasMessageContaining("终态");
        }

        @Test
        @DisplayName("状态为 null -> 报订单不存在，而不是 NPE")
        void nullStatus() {
            assertThatThrownBy(() -> OrderStateMachine.transit(null, OrderEvent.PAY_SUCCESS))
                    .isInstanceOf(BizException.class)
                    .satisfies(e -> assertThat(((BizException) e).getCode()).isEqualTo("A0101"));
        }
    }

    @Nested
    @DisplayName("并发竞态：CAS 裁决")
    class CasArbitration {

        @Test
        @DisplayName("超时关单与支付成功并发，读到同一状态 CREATED 时两者都算出合法更新")
        void bothLookValidBeforeUpdate() {
            OrderStateMachine.CasUpdate closeCas =
                    OrderStateMachine.casPrepare(OrderStatus.CREATED, OrderEvent.TIMEOUT_CLOSE);
            OrderStateMachine.CasUpdate payCas =
                    OrderStateMachine.casPrepare(OrderStatus.CREATED, OrderEvent.PAY_SUCCESS);

            assertThat(closeCas).isEqualTo(new OrderStateMachine.CasUpdate(OrderStatus.CREATED, OrderStatus.CANCELLED));
            assertThat(payCas).isEqualTo(new OrderStateMachine.CasUpdate(OrderStatus.CREATED, OrderStatus.PAID));
        }

        @Test
        @DisplayName("支付先落地（DB 已 PAID），关单的 CAS 必须失效并放弃副作用")
        void closeLosesWhenPayWins() {
            // 关单方 expected=CREATED，但 DB 当前已是 PAID
            boolean stillValid = OrderStateMachine.stillValid(OrderStatus.CREATED, OrderStatus.PAID);
            assertThat(stillValid).isFalse();
        }

        @Test
        @DisplayName("关单先落地（DB 已 CANCELLED），支付的 CAS 必须失效")
        void payLosesWhenCloseWins() {
            boolean stillValid = OrderStateMachine.stillValid(OrderStatus.CREATED, OrderStatus.CANCELLED);
            assertThat(stillValid).isFalse();
        }

        @Test
        @DisplayName("没人抢先时 CAS 成功")
        void casSucceedsWhenUntouched() {
            assertThat(OrderStateMachine.stillValid(OrderStatus.CREATED, OrderStatus.CREATED)).isTrue();
        }

        @Test
        @DisplayName("CAS 的 expectedStatus 一定是读到的状态，绝不能被调用方改写")
        void expectedStatusIsAlwaysObserved() {
            for (OrderStatus from : OrderStatus.values()) {
                if (from.isTerminal()) {
                    continue;
                }
                for (OrderEvent event : OrderStateMachine.allowedEvents(from)) {
                    OrderStateMachine.CasUpdate cas = OrderStateMachine.casPrepare(from, event);
                    assertThat(cas.expectedStatus()).isEqualTo(from);
                }
            }
        }
    }

    @Nested
    @DisplayName("无状态纯函数特性")
    class PurityAndQueries {

        @Test
        @DisplayName("连续两次推演结果一致，不持有状态")
        void idempotent() {
            OrderStatus first = OrderStateMachine.transit(OrderStatus.CREATED, OrderEvent.PAY_SUCCESS);
            OrderStatus second = OrderStateMachine.transit(OrderStatus.CREATED, OrderEvent.PAY_SUCCESS);
            assertThat(first).isEqualTo(second).isEqualTo(OrderStatus.PAID);
        }

        @Test
        @DisplayName("待支付允许的事件集合精确等于三个")
        void allowedEventsOfCreated() {
            Set<OrderEvent> events = OrderStateMachine.allowedEvents(OrderStatus.CREATED);
            assertThat(events).containsExactlyInAnyOrder(
                    OrderEvent.PAY_SUCCESS, OrderEvent.TIMEOUT_CLOSE, OrderEvent.USER_CANCEL);
        }

        @Test
        @DisplayName("canTransit 与 transit 结论必须一致（否则前端会展示出点了就报错的按钮）")
        void canTransitAgreesWithTransit() {
            for (OrderStatus from : OrderStatus.values()) {
                for (OrderEvent event : OrderEvent.values()) {
                    boolean can = OrderStateMachine.canTransit(from, event);
                    boolean thrown = false;
                    try {
                        OrderStateMachine.transit(from, event);
                    } catch (BizException e) {
                        thrown = true;
                    }
                    assertThat(can)
                            .as("from=%s event=%s", from, event)
                            .isEqualTo(!thrown);
                }
            }
        }

        @Test
        @DisplayName("终态集合精确为 {已取消, 已退款}")
        void terminalStates() {
            assertThat(OrderStatus.CANCELLED.isTerminal()).isTrue();
            assertThat(OrderStatus.REFUNDED.isTerminal()).isTrue();
            assertThat(OrderStatus.COMPLETED.isTerminal()).isFalse();
            assertThat(OrderStatus.CREATED.isTerminal()).isFalse();
            assertThat(OrderStatus.PAID.isTerminal()).isFalse();
            assertThat(OrderStatus.SHIPPED.isTerminal()).isFalse();
            assertThat(OrderStatus.REFUNDING.isTerminal()).isFalse();
        }

        @Test
        @DisplayName("库存占用判断：取消/退款释放库存，支付与发货不影响占用")
        void stockOccupation() {
            assertThat(OrderStateMachine
                    .casPrepare(OrderStatus.CREATED, OrderEvent.TIMEOUT_CLOSE).changesStockOccupation())
                    .as("取消要释放库存").isTrue();
            assertThat(OrderStateMachine
                    .casPrepare(OrderStatus.PAID, OrderEvent.SHIP).changesStockOccupation())
                    .as("发货不改变库存占用").isFalse();
            assertThat(OrderStateMachine
                    .casPrepare(OrderStatus.CREATED, OrderEvent.PAY_SUCCESS).changesStockOccupation())
                    .as("支付不改变占用（预扣转实扣由库存域负责）").isFalse();
        }
    }
}
