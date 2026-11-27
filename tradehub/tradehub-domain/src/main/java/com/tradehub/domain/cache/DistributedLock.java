package com.tradehub.domain.cache;

import java.time.Duration;

/**
 * 跨实例互斥（窄端口）—— 真实现是 Redisson {@code RLock}，替身是进程内的可重入锁表。
 *
 * <h2>它在读路径上只服务一件事：单飞（single-flight）回源</h2>
 * 缓存未命中时，若不做互斥，N 个并发请求会<b>同时</b>去查同一个 key 的数据库行 ——
 * 这就是缓存击穿。1000 并发落在同一个热点 SKU 上，就是 1000 次本可以合并成 1 次的 DB 查询。
 * 拿锁者回源并回填，其余人从缓存里拿结果。
 *
 * <h2>语义刻意是"尝试"，不是"阻塞等待到底"</h2>
 * {@link #tryLock} 返回 {@code false} 表示"等到超时也没拿到"。这是一个<b>正常结果</b>，
 * 不是错误：调用方应当退化成"直接回源"（多一次 DB 查询），而不是无限等待或抛错。
 * 一个会一直等下去的锁，在有热点倾斜的负载下会把线程池耗光 ——
 * 那时候系统不是"慢"，是"不响应"，而两者的排障方向完全不同。
 *
 * <h2>⚠️ 解锁必须发生在<b>获取它的同一个线程</b>上</h2>
 * 这是 {@code ReentrantLock} 与 Redisson 的 {@code RLock} 共有的约束（后者由
 * {@code isHeldByCurrentThread} 守住，前者直接抛 {@code IllegalMonitorStateException}）。
 * 所以调用点的形状被钉死成"同方法内 {@code try / finally {@code unlock}}"，
 * 不允许把锁交给别的线程去放 —— 在虚拟线程下尤其容易写错。
 */
public interface DistributedLock {

    /**
     * 尝试获取锁，最多等 {@code waitFor}。
     *
     * @return {@code true} = 已持有（调用方必须在 finally 里 {@link #unlock}）；
     *         {@code false} = 超时未获得，这是一个正常结果（见类注释）
     */
    boolean tryLock(String key, Duration waitFor);

    /** 释放锁。仅当当前线程持有它时才有效。 */
    void unlock(String key);
}
