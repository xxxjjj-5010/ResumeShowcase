package com.tradehub.app.cache;

import com.tradehub.domain.cache.DistributedLock;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * 单飞锁的<b>真实现</b>：Redisson {@code RLock}（Redis 上的可重入锁）。
 *
 * <h2>为什么叫 {@code tryLock(waitTime, unit)} 而<b>不</b>带 leaseTime</h2>
 * 带一个显式的 leaseTime 看起来"更安全"，实际更危险：临界区是一次数据库查询，
 * 它的耗时在数据库变慢时会超过任何你猜的 leaseTime —— 于是锁在中途到期、
 * 第二个线程拿到锁并<b>同时</b>回源，单飞在最需要它的时候（数据库慢的时候）恰好失效。
 *
 * <p>不带 leaseTime 时 Redisson 启用看门狗（watchdog）：只要持锁线程还活着就自动续期，
 * 线程结束（正常 return 或被 kill 前 release）时释放。这才是与"临界区耗时不可预知"
 * 相匹配的语义。代价是"进程被 SIGKILL"时锁要等看门狗超时（默认 30s）才能自动释放 ——
 * 而在那 30 秒里，读路径会退化成"直接回源"（见 {@code CachingProductRepository}），
 * 而不是卡死，所以这个代价是可接受的。
 *
 * <h2>与 {@code InProcessLockRegistry} 的行为差异只有一个，但那一个就是全部</h2>
 * 跨实例。单实例下两者等价；多实例下 Redisson 把"并发回源"真正压成一次，
 * 进程内替身只能压到"N 次"（N = 实例数）。
 */
public class RedissonDistributedLock implements DistributedLock {

    private final RedissonClient client;

    public RedissonDistributedLock(RedissonClient client) {
        if (client == null) {
            throw new IllegalArgumentException("client must not be null");
        }
        this.client = client;
    }

    @Override
    public boolean tryLock(String key, Duration waitFor) {
        RLock lock = client.getLock(key);
        try {
            return lock.tryLock(Math.max(waitFor.toMillis(), 0), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    @Override
    public void unlock(String key) {
        RLock lock = client.getLock(key);
        // isHeldByCurrentThread() 这一句不是可选的：unlock() 在未持有时会抛
        // IllegalMonitorStateException，而"释放一把不是我持有的锁"在读路径上是
        // 一个不该把请求打成失败的情况。同时它也是"锁已经被看门狗释放"这一情形的兜底。
        if (lock.isHeldByCurrentThread()) {
            lock.unlock();
        }
    }
}
