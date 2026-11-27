package com.agenthub.app.quota;

import java.time.Duration;

/**
 * 配额窗口的时间计算。
 *
 * <p>两个实现（内存 / Redis）必须算出<b>完全一样</b>的窗口边界，否则"开发环境好好的、
 * 上线后额度对不上"。把这段算术抽成一个地方，是为了让它只可能对一次或错一次，
 * 而不是各错各的。它也是纯函数 —— 因此可以用"边界值表"直接测，不需要任何中间件。
 */
final class QuotaWindow {

    private QuotaWindow() {
    }

    /**
     * 当前时刻所属窗口的起点（纪元对齐）。
     *
     * <p>用 {@link Math#floorDiv} 而不是 {@code /}：时间戳为负（1970 年之前）时
     * Java 的整除向零取整，会把 -1 算成 0 号窗口，导致窗口边界算错。
     * 虽然生产环境不会出现负时间戳，但"这里为什么不能用 /"是必须一次性想清楚的事，
     * 而不是等哪天时钟被设成 1969 年再回来找。
     */
    static long startOf(long nowMillis, Duration window) {
        long size = window.toMillis();
        return Math.floorDiv(nowMillis, size) * size;
    }

    /** 距离窗口重置还有多少秒（向上取整，最小 1 —— Retry-After 给 0 会让客户端立刻重试）。 */
    static long resetAfterSeconds(long nowMillis, Duration window) {
        long size = window.toMillis();
        long remaining = startOf(nowMillis, window) + size - nowMillis;
        return Math.max(1L, (remaining + 999L) / 1000L);
    }
}
