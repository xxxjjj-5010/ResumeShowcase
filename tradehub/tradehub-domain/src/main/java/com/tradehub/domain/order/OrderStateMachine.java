package com.tradehub.domain.order;

import com.tradehub.common.exception.BizException;
import com.tradehub.common.exception.TradeErrorCode;

import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * 订单状态机。
 *
 * <p>全站<b>唯一</b>的订单状态裁决点。所有状态变更必须经过这里，任何 Service 都不允许
 * 直接 {@code UPDATE order SET status = ?}。
 *
 * <h2>为什么不用 Spring StateMachine</h2>
 * Spring StateMachine 会引入一个容器、一套持久化、一堆监听器和一段比业务还长的配置，
 * 而我们真正需要的只是"一张转移表 + 一次校验"。订单状态机是<b>无状态的纯函数</b>，
 * 自己写 100 行比引框架更好维护 —— 尤其是当你要在压测里跑几万 TPS 的时候。
 *
 * <h2>并发下怎么保证不错乱（这是本类最关键的设计）</h2>
 * 「支付成功」和「超时关单」会同时到达：两者都读到订单是 {@code CREATED}，都认为自己该推进。
 * 内存里加锁解决不了（两个进程/两个实例），靠"先查再改"也解决不了（查和改之间有窗口）。
 *
 * <p>真正的裁决点是数据库那条带条件的更新语句：
 * <pre>
 *   UPDATE trade_order SET status = #{target}, version = version + 1
 *    WHERE id = #{id} AND status = #{expected} AND version = #{version}
 * </pre>
 * {@code affectedRows == 1} 的那个请求获胜；{@code affectedRows == 0} 的那个说明状态在它读写之间
 * 被别人改掉了，<b>必须放弃本次变更并回滚自己已经产生的副作用</b>（例如释放刚预扣的库存）。
 *
 * <p>{@link #casPrepare} 负责算出这条语句的参数，{@link #stillValid} 把 affectedRows 的语义
 * 搬到内存里，让这条并发规则可以被单元测试覆盖 —— 否则它只存在于某条 SQL 的注释里，
 * 下次重构就丢了。
 */
public final class OrderStateMachine {

    /** 状态 + 事件 -> 目标状态。用 EnumMap 而非 HashMap：无哈希冲突、遍历有序、可读性好。 */
    private static final Map<OrderStatus, Map<OrderEvent, OrderStatus>> TRANSITIONS;

    static {
        Map<OrderStatus, Map<OrderEvent, OrderStatus>> t = new EnumMap<>(OrderStatus.class);

        Map<OrderEvent, OrderStatus> created = new EnumMap<>(OrderEvent.class);
        created.put(OrderEvent.PAY_SUCCESS, OrderStatus.PAID);
        created.put(OrderEvent.TIMEOUT_CLOSE, OrderStatus.CANCELLED);
        created.put(OrderEvent.USER_CANCEL, OrderStatus.CANCELLED);
        t.put(OrderStatus.CREATED, created);

        Map<OrderEvent, OrderStatus> paid = new EnumMap<>(OrderEvent.class);
        paid.put(OrderEvent.SHIP, OrderStatus.SHIPPED);
        paid.put(OrderEvent.APPLY_REFUND, OrderStatus.REFUNDING);
        t.put(OrderStatus.PAID, paid);

        Map<OrderEvent, OrderStatus> shipped = new EnumMap<>(OrderEvent.class);
        shipped.put(OrderEvent.CONFIRM_RECEIPT, OrderStatus.COMPLETED);
        shipped.put(OrderEvent.APPLY_REFUND, OrderStatus.REFUNDING);
        t.put(OrderStatus.SHIPPED, shipped);

        Map<OrderEvent, OrderStatus> completed = new EnumMap<>(OrderEvent.class);
        // 已完成不是终态：售后入口必须合法存在
        completed.put(OrderEvent.APPLY_REFUND, OrderStatus.REFUNDING);
        t.put(OrderStatus.COMPLETED, completed);

        Map<OrderEvent, OrderStatus> refunding = new EnumMap<>(OrderEvent.class);
        refunding.put(OrderEvent.REFUND_SUCCESS, OrderStatus.REFUNDED);
        // 驳回后统一回到「已支付」。如果订单此前已发货，由履约服务依据发货流水把它重新推回「已发货」——
        // 状态机不猜物流事实，物流是派生信息。这样做的代价是驳回瞬间物流状态短暂"不一致"，
        // 收益是状态机保持无状态、可测试、不会因为记不住"我是从哪来的"而写出 bug。
        refunding.put(OrderEvent.REFUND_REJECT, OrderStatus.PAID);
        t.put(OrderStatus.REFUNDING, refunding);

        TRANSITIONS = Collections.unmodifiableMap(t);
    }

    private OrderStateMachine() {
    }

    // ------------------------------------------------------------------
    // 纯查询
    // ------------------------------------------------------------------

    /** 该状态下是否允许触发该事件。 */
    public static boolean canTransit(OrderStatus from, OrderEvent event) {
        if (from == null || event == null) {
            return false;
        }
        Map<OrderEvent, OrderStatus> byEvent = TRANSITIONS.get(from);
        return byEvent != null && byEvent.containsKey(event);
    }

    /** 该状态下允许的全部事件，供前端决定展示哪些按钮。 */
    public static Set<OrderEvent> allowedEvents(OrderStatus from) {
        if (from == null) {
            return EnumSet.noneOf(OrderEvent.class);
        }
        Map<OrderEvent, OrderStatus> byEvent = TRANSITIONS.get(from);
        return byEvent == null ? EnumSet.noneOf(OrderEvent.class) : EnumSet.copyOf(byEvent.keySet());
    }

    // ------------------------------------------------------------------
    // 变更
    // ------------------------------------------------------------------

    /**
     * 在内存中推演一次状态变更。
     *
     * <p>本方法<b>纯函数</b>，不修改任何入参。非法流转抛 {@link TradeErrorCode#ORDER_STATUS_ILLEGAL}。
     *
     * @param from  从数据库读到的当前状态
     * @param event 业务事件
     * @return 目标状态
     */
    public static OrderStatus transit(OrderStatus from, OrderEvent event) {
        if (from == null) {
            throw BizException.of(TradeErrorCode.ORDER_NOT_FOUND, "订单状态缺失");
        }
        if (from.isTerminal()) {
            throw BizException.of(TradeErrorCode.ORDER_STATUS_ILLEGAL,
                    from.getLabel() + "是终态，不接受事件[" + event.getLabel() + "]");
        }
        Map<OrderEvent, OrderStatus> byEvent = TRANSITIONS.get(from);
        OrderStatus to = byEvent == null ? null : byEvent.get(event);
        if (to == null) {
            throw BizException.of(TradeErrorCode.ORDER_STATUS_ILLEGAL,
                    from.getLabel() + "不接受事件[" + event.getLabel() + "]");
        }
        return to;
    }

    /**
     * 计算 CAS 更新语句的参数。
     *
     * <p>返回的 {@link CasUpdate#expectedStatus()} 必须原样出现在 SQL 的 WHERE 里：
     * <pre>
     *   UPDATE trade_order SET status = #{targetStatus}, version = version + 1
     *    WHERE id = #{orderId} AND status = #{expectedStatus}
     * </pre>
     * 少了 {@code AND status = #{expectedStatus}}，状态机就退化成"最后写入者获胜"，
     * 超时关单会把已支付订单改成已取消 —— 这就是最常见的资金事故。
     *
     * @param observed 本次事务开始时读到的状态
     * @param event    事件（同时完成合法性校验）
     */
    public static CasUpdate casPrepare(OrderStatus observed, OrderEvent event) {
        OrderStatus target = transit(observed, event);
        return new CasUpdate(observed, target);
    }

    /**
     * CAS 裁决：判断本次变更是否仍然有效。
     *
     * <p>{@code actualStatus} 是数据库此刻的真实状态。内存实现里这样判断；真实系统里
     * 这一步由 {@code affectedRows} 完成，两者语义必须 <b>完全一致</b>——
     * 这个方法存在的意义就是让这条规则能被单测钉住。
     *
     * @param observedStatus 发起变更时读到的状态
     * @param actualStatus   数据库当前状态
     */
    public static boolean stillValid(OrderStatus observedStatus, OrderStatus actualStatus) {
        return observedStatus == actualStatus;
    }

    /**
     * 一次 CAS 更新的参数对。
     *
     * @param expectedStatus WHERE 条件里的状态
     * @param targetStatus   SET 的目标状态
     */
    public record CasUpdate(OrderStatus expectedStatus, OrderStatus targetStatus) {

        /** 本次变更是否会改变库存占用（取消/退款要回滚库存，支付要转实扣）。 */
        public boolean changesStockOccupation() {
            return expectedStatus.occupiesStock() != targetStatus.occupiesStock();
        }
    }
}
