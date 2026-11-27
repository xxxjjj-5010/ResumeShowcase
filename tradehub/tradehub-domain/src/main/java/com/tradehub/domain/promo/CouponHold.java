package com.tradehub.domain.promo;

import java.util.Optional;

/**
 * 优惠占用快照（不可变）。
 *
 * <h2>为什么"占券"必须是一个被持久化的对象</h2>
 * 券和库存一样是<b>先占后用</b>的资源：下单成功占住、支付成功后核销、超时关单要还回来。
 * 如果只是在下游消费者里打一行"已登记优惠占用"的日志，这条占用就<b>只存在于日志里</b> ——
 * 超时关单那一刻没有任何地方能查到"这一单到底占了多少"，于是要么还不掉，
 * 要么靠解析日志来还原（而日志不是账本）。
 *
 * <p>这正是本轮把它从"一行日志"升级成"一个端口 + 一份状态"的原因：
 * 关单要还的东西必须是<b>可查询的</b>。这与 {@code LocalTransactionLog}
 * 必须落库才能支撑回查，是同一条道理。
 *
 * <h2>为什么状态只有 HELD / RELEASED，没有 CONSUMED</h2>
 * "已核销"属于支付链路的券生命周期（#25-4 之后的事），而本轮只解决
 * "占用了要能还回去"。先把 RELEASED 这一个终态钉住，
 * 让"重复释放"这件事有明确答案（见 {@link #tryRelease()}）；
 * 提前把 CONSUMED 加进来只会让状态图多一条没有调用点的边。
 *
 * @param orderId     订单号（同时也是占用记录的幂等键：一单一占用）
 * @param amountCents 占用金额（分）。与全工程一致：金额只用 {@code long}，单位分
 * @param state       占用状态
 */
public record CouponHold(String orderId, long amountCents, State state) {

    public CouponHold {
        if (orderId == null || orderId.isBlank()) {
            throw new IllegalArgumentException("orderId must not be blank");
        }
        if (amountCents < 0) {
            throw new IllegalArgumentException("amountCents 不能为负，实际 " + amountCents);
        }
        if (state == null) {
            throw new IllegalArgumentException("state must not be null");
        }
    }

    /** 新建一条占用（状态固定为 {@link State#HELD}）。 */
    public static CouponHold held(String orderId, long amountCents) {
        return new CouponHold(orderId, amountCents, State.HELD);
    }

    /**
     * 尝试释放占用。
     *
     * <p>已经释放过时返回 {@link Optional#empty()}，而<b>不是</b>抛异常、也不是静默成功。
     * 这个返回值形状是有意的：调用方（超时关单）需要区分三件事 ——
     * "我这次真的释放了"（要计数）、"早就释放了"（重复投递，幂等跳过）、
     * "本来就没占用"（{@link #state()} 之外的另一条路径，调用方自己判空）。
     * 用异常表达第一种和第二种的差别，会逼调用方靠 catch 去猜业务语义。
     */
    public Optional<CouponHold> tryRelease() {
        if (state.isTerminal()) {
            return Optional.empty();
        }
        return Optional.of(new CouponHold(orderId, amountCents, State.RELEASED));
    }

    /** 占用状态。 */
    public enum State {

        /** 已占用：下单成功、占用尚未结算。 */
        HELD("已占用"),

        /** 已释放：超时关单/取消已把占用还回。终态。 */
        RELEASED("已释放");

        private final String label;

        State(String label) {
            this.label = label;
        }

        public String getLabel() {
            return label;
        }

        /** 终态：不再接受任何流转。 */
        public boolean isTerminal() {
            return this == RELEASED;
        }
    }
}
