package com.tradehub.app.cache;

import com.tradehub.domain.cache.DistributedLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 单飞锁的<b>进程内替身</b>：一个 key 一把 {@link ReentrantLock}。
 *
 * <h2>它在单实例下与 Redisson 等价，在多实例下完全不等价</h2>
 * 单实例部署时"单飞"这个语义完全成立（并发请求都在同一个 JVM 里）。
 * 多实例部署时，每个实例各有一把锁 ⇒ 每个实例仍然会各穿透一次数据库 ——
 * 也就是单飞的收益从"1 次回源"退化成"N 次回源"（N = 实例数）。
 * 这不是可以忽略的差别，所以启用替身时启动日志要留 WARN（见装配层）。
 *
 * <h2>⚠️ 锁表只增不减</h2>
 * 每见过一个 SKU 就留一把锁。商品总数有界（本工程几百条），所以这里不做淘汰；
 * 换成一个无界的 key 空间（例如按用户 ID 加锁）时，必须改成有界/带过期的实现 ——
 * 否则它是一个缓慢的内存泄漏，而症状是"跑几周之后 OOM"，跟缓存八竿子打不着。
 * 这是刻意的已知边界，不是疏漏。
 */
public class InProcessLockRegistry implements DistributedLock {

    private static final Logger log = LoggerFactory.getLogger(InProcessLockRegistry.class);

    private final ConcurrentHashMap<String, ReentrantLock> locks = new ConcurrentHashMap<>();

    @Override
    public boolean tryLock(String key, Duration waitFor) {
        ReentrantLock lock = locks.computeIfAbsent(key, ignored -> new ReentrantLock());
        try {
            return lock.tryLock(Math.max(waitFor.toMillis(), 0), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            // 中断不是"没拿到锁"，而是"调用方不要这个结果了"。必须把中断标志还回去，
            // 否则上层（Tomcat 的请求线程池）会丢掉这个信号。
            Thread.currentThread().interrupt();
            return false;
        }
    }

    @Override
    public void unlock(String key) {
        ReentrantLock lock = locks.get(key);
        if (lock == null) {
            return;
        }
        if (!lock.isHeldByCurrentThread()) {
            // 与 ReentrantLock.unlock() 直接抛 IllegalMonitorStateException 相比，
            // 这里选择记一条 WARN 而不是抛：解锁失败不该把一次成功的读取变成失败请求。
            // 但它必须留痕 —— 出现它就说明调用点的 try/finally 写错了。
            log.warn("尝试释放一把并非本线程持有的单飞锁（调用点的 try/finally 可能写错了）：key={}", key);
            return;
        }
        lock.unlock();
    }
}
