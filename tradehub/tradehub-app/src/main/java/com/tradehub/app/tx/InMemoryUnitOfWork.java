package com.tradehub.app.tx;

import com.tradehub.domain.tx.UnitOfWork;

import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * 事务边界的<b>透传实现</b>（默认装配，无中间件时使用）。
 *
 * <h2>它不假装自己会回滚 —— 这是它最重要的设计</h2>
 * 一个内存实现很容易写成"把 work 包在 try/catch 里，catch 到了就把刚才写的几个 Map
 * 撤销掉"，看起来像个玩具事务。但那是<b>危险的</b>：它会让业务代码误以为
 * "抛异常 = 一切复原"，于是写下依赖回滚的逻辑；等切到真 PG 时，
 * 这些逻辑要么本来就对（那内存版的撤销纯属白写），要么在真库上以完全不同的方式失败
 * （例如库存已扣、消息已发给 broker，这些根本撤不回来）。
 *
 * <p>所以这里只做两件事：<b>按顺序执行</b>，以及<b>如实记录"发生了多少次回滚尝试"</b>。
 * {@link #atomic()} 返回 {@code false}，把"此装配下回滚无效"变成一个可以读到的公开事实，
 * 让依赖回滚的判断在装配期就被看见，而不是等到线上。
 *
 * <h2>为什么还要计回滚次数</h2>
 * 因为"抛异常了"这件事本身仍然有意义：真 PG 装配下它会触发真正的回滚，
 * 而内存装配下它什么也没做。两者都要留下痕迹，否则
 * "本地跑绿、线上数据不一致"这类问题会连一个可对比的数字都没有。
 * 计数器在排障端点上是观测项，也是测试断言点。
 */
public class InMemoryUnitOfWork implements UnitOfWork {

    private final AtomicLong begun = new AtomicLong();
    private final AtomicLong committed = new AtomicLong();
    private final AtomicLong rollbackAttempts = new AtomicLong();

    @Override
    public <T> T inTransaction(Supplier<T> work) {
        if (work == null) {
            throw new IllegalArgumentException("work must not be null");
        }
        begun.incrementAndGet();
        try {
            T result = work.get();
            committed.incrementAndGet();
            return result;
        } catch (RuntimeException | Error e) {
            // 计数后原样抛出：换异常类型会让调用方的 catch 分支失效，
            // 而这里本来就无事可做（没有真事务可回滚）。
            rollbackAttempts.incrementAndGet();
            throw e;
        }
    }

    /** 恒定 {@code false}：内存实现提供不了原子性与隔离性。 */
    @Override
    public boolean atomic() {
        return false;
    }

    /**
     * 执行统计（供排障端点）。
     *
     * @param begun            进入事务边界的次数
     * @param committed        正常返回的次数
     * @param rollbackAttempts 抛出异常的次数。<b>注意它只表示"本应回滚"，
     *                         在本实现里没有任何写入被撤销</b> —— 这个措辞上的区别
     *                         正是本类存在的意义。
     */
    public record Stats(long begun, long committed, long rollbackAttempts) {
    }

    public Stats stats() {
        return new Stats(begun.get(), committed.get(), rollbackAttempts.get());
    }
}
