package com.tradehub.app.storage;

import com.tradehub.domain.order.OrderRecord;
import com.tradehub.domain.order.OrderRepository;
import com.tradehub.domain.order.OrderStatus;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 订单仓储的内存实现（<b>默认装配</b>，零中间件）。
 *
 * <h2>它不是"测试用的假货"，而是一份契约的可执行定义</h2>
 * 本工程的硬约束是"没装 PostgreSQL 也能起进程、能跑绿"。这条约束有两种实现法：
 * 跳过订单相关用例（于是下单链路从没被执行过），或者给一份语义等价的实现让链路照常跑完。
 * 这里选后者。
 *
 * <p>为了让"语义等价"不是一句口号，这里刻意复刻了 JDBC 实现上<b>会真实发生</b>的三件事：
 * <ul>
 *   <li><b>主键唯一</b>：重复 {@code insert} 同一个订单号抛
 *       {@link IllegalStateException}，而不是悄悄覆盖。重复下单在真库上是
 *       {@code duplicate key} 错误，如果内存实现悄悄放过，
 *       "先查再插"这类竞态 bug 在本地永远测不出来。</li>
 *   <li><b>读到的对象不可变</b>：{@link OrderRecord} 本身就是 record，
 *       调用方改不了它，所以不存在"内存实现共享引用、JDBC 实现各读一份"的行为差异。</li>
 *   <li><b>CAS 是原子的</b>：{@link #compareAndSetStatus} 用
 *       {@link ConcurrentHashMap#computeIfPresent} 实现 —— 它在单个 key 上是原子的，
 *       语义等价于那条 {@code UPDATE ... WHERE status = expected} 的
 *       {@code affectedRows}。若这里写成"先 get 判状态、再 put"，
 *       并发用例就会偶发通过，于是本地测不出"支付成功 vs 超时关单"这个竞态，
 *       而这个竞态在真库上是<b>必然</b>会发生的（只是概率不同）。</li>
 * </ul>
 *
 * <h2>刻意不实现的</h2>
 * 事务隔离、跨表原子性、崩溃后数据仍在。这些正是要留给真 PG 去暴露的差异，
 * 也是第 #25-5 步（本地消息表 + 补偿）要处理的主题。
 */
public class InMemoryOrderRepository implements OrderRepository {

    private final Map<String, OrderRecord> byId = new ConcurrentHashMap<>();

    @Override
    public void insert(OrderRecord order) {
        OrderRecord previous = byId.putIfAbsent(order.orderId(), order);
        if (previous != null) {
            throw new IllegalStateException("订单号已存在，拒绝重复写入：" + order.orderId());
        }
    }

    @Override
    public Optional<OrderRecord> find(String orderId) {
        return Optional.ofNullable(byId.get(orderId));
    }

    /**
     * 条件状态更新，语义等价于 {@code UPDATE ... WHERE order_id = ? AND status = ?}。
     *
     * <p>{@code computeIfPresent} 在<b>单个 key 上原子</b>，所以"检查状态"与"写回新状态"
     * 之间不存在窗口 —— 这正是 CAS 要的东西。用 {@link AtomicBoolean} 把
     * "这次有没有真的改"带出 lambda（lambda 里不能改外部局部变量）。
     *
     * <p>订单号不存在时抛异常而不是返回 {@code false}：这两种情况必须区分开 ——
     * "状态不匹配"是正常的并发裁决（关单输给支付），"订单不存在"是数据异常要告警。
     * 返回同一个 {@code false} 会让关单逻辑把数据异常当成正常输赢，
     * 于是"延迟消息指向一个已被清理的订单"这件事永远不会有人发现。
     */
    @Override
    public boolean compareAndSetStatus(String orderId, OrderStatus expected, OrderStatus target) {
        AtomicBoolean won = new AtomicBoolean(false);
        OrderRecord after = byId.computeIfPresent(orderId, (key, current) -> {
            if (current.status() == expected) {
                won.set(true);
                return current.withStatus(target);
            }
            return current;
        });
        if (after == null) {
            throw new IllegalArgumentException("订单不存在，无法更新状态：orderId=" + orderId);
        }
        return won.get();
    }

    /** 全量快照（按创建时间排序），仅供观测接口与测试断言使用。 */
    public List<OrderRecord> snapshot() {
        return byId.values().stream()
                .sorted(Comparator.comparing(OrderRecord::createdAt).thenComparing(OrderRecord::orderId))
                .toList();
    }

    public int size() {
        return byId.size();
    }
}
