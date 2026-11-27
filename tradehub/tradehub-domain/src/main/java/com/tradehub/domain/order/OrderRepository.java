package com.tradehub.domain.order;

import java.util.Optional;

/**
 * 订单仓储（窄端口）。
 *
 * <h2>为什么只开三个方法</h2>
 * 领域层对存储的全部诉求就这三条：<b>写进去</b>、<b>按主键读出来</b>、
 * <b>带条件地改状态</b>。分页、条件查询、批量更新统统属于"查询侧"（CQRS 里的 Q），
 * 它们的形态由页面决定、变化比业务规则快得多，不该进领域端口。
 *
 * <p>这也是这个端口能被 {@code InMemoryOrderRepository} 和
 * {@code JdbcOrderRepository} 同时实现、且两边行为完全等价的原因 ——
 * 一旦端口里出现 {@code Page<OrderRecord> query(OrderQuery q)}，
 * 用内存实现就必须抄一遍动态 SQL 的语义，两边早晚会漂移。
 *
 * <h2>{@code find} 为什么返回 {@code Optional} 而不是抛异常</h2>
 * "订单不存在"在回查路径上是<b>正常情况</b>（本地事务还没提交完），
 * 不是错误。用异常表达它会让回查逻辑必须靠 catch 来区分
 * "还没提交"和"真的出错"，而这两者的处置方式完全相反
 * （前者应返回 UNKNOWN 继续等，后者应告警）。
 */
public interface OrderRepository {

    /** 写入新订单。主键冲突由实现抛异常（同时是"重复下单"的检测点）。 */
    void insert(OrderRecord order);

    /** 按订单号读取。 */
    Optional<OrderRecord> find(String orderId);

    /**
     * 带条件的状态变更（<b>全站唯一的状态推进方式</b>）。
     *
     * <p>语义必须等价于这条 SQL：
     * <pre>
     *   UPDATE trade_order SET status = #{target}
     *    WHERE order_id = #{orderId} AND status = #{expected}
     * </pre>
     *
     * @return {@code true} = 本次变更获胜；{@code false} = 订单当前状态不是
     *         {@code expected}，<b>本次没有产生任何写入</b>
     * @throws IllegalArgumentException 订单号不存在（"不存在"与"状态不匹配"必须区分开：
     *         前者是数据/时序异常要告警，后者是正常的并发裁决结果）
     *
     * <h2>为什么它必须进端口，而不能在 Service 里"先 find 再改"</h2>
     * "先查再改"在查和改之间有一个窗口：支付回调和超时关单会同时读到 {@code CREATED}
     * 并都认为自己该推进，最终"谁后写谁赢"—— 于是<b>已支付订单被改成已取消，钱收了货没了</b>。
     * 内存里加锁解决不了这个问题（两个进程各有一把锁）。真正的裁决点只有一处：
     * <b>数据库那条带 {@code AND status = expected} 的 UPDATE 的 {@code affectedRows}</b>。
     *
     * <p>所以这个方法的返回类型是 {@code boolean} 而不是"返回更新后的订单"：
     * 调用方唯一需要知道的就是<b>我赢了还是输了</b>，输了就放弃并回滚自己已产生的副作用。
     * 返回一个"更新后的对象"会诱使调用方以为自己拿到了真相，
     * 而真相在并发下已经属于赢家了。
     *
     * <p>可选参数 {@code expected} / {@code target} 由
     * {@link OrderStateMachine#casPrepare} 算出，不要手写枚举值 ——
     * 那样会绕过 {@link OrderStateMachine} 的合法性校验，让状态机形同虚设。
     */
    boolean compareAndSetStatus(String orderId, OrderStatus expected, OrderStatus target);
}

