package com.tradehub.app.storage;

import com.tradehub.domain.promo.CouponHold;
import com.tradehub.domain.promo.CouponHoldRepository;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 优惠占用仓储的内存实现（默认装配）。
 *
 * <h2>为什么"一单一存"用 {@code put} 而不是 {@code putIfAbsent}</h2>
 * 与订单的"一次性插入"不同，占用记录是<b>会被更新两次</b>的：
 * 下单时 {@code HELD}、超时关单时 {@code RELEASED}。所以 {@code save} 必须是覆盖写。
 *
 * <p>⚠️ 但覆盖写会掩盖一件事：幂等。若某处不小心对同一单调了两次
 * "释放 → 写回"，两次 {@code save} 长得完全一样，从存储里<b>看不出重复</b>。
 * 所以"重复释放"的判据刻意不放在这一层，而放在
 * {@link CouponHold#tryRelease()} 的返回值上 —— 由领域对象区分
 * "我这次真的释放了"与"早就释放了"。存储层保持哑管道，
 * 才能让这条区别在测试里被断言到（见 {@code OrderTimeoutCloseServiceTest}）。
 */
public class InMemoryCouponHoldRepository implements CouponHoldRepository {

    private final Map<String, CouponHold> byOrderId = new ConcurrentHashMap<>();

    @Override
    public void save(CouponHold hold) {
        byOrderId.put(hold.orderId(), hold);
    }

    @Override
    public Optional<CouponHold> find(String orderId) {
        return Optional.ofNullable(byOrderId.get(orderId));
    }

    /** 全量快照（按订单号排序），仅供观测接口与测试断言使用。 */
    public List<CouponHold> snapshot() {
        return byOrderId.values().stream()
                .sorted(Comparator.comparing(CouponHold::orderId))
                .toList();
    }

    /** 处于 {@link CouponHold.State#HELD} 的占用条数。 */
    public long heldCount() {
        return byOrderId.values().stream()
                .filter(h -> h.state() == CouponHold.State.HELD)
                .count();
    }
}
