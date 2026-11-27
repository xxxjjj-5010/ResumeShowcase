package com.tradehub.domain.mq;

import java.time.Duration;
import java.time.Instant;

/**
 * 重投退避策略（<b>纯函数</b>：给定入参，输出必然相同）。
 *
 * <h2>为什么刻意不做抖动（jitter）</h2>
 * 线上常见的退避实现会加随机抖动，把多个客户端的重试时刻打散，避免惊群。
 * 这里不加，是一个<b>有代价的选择</b>，理由有两条：
 * <ol>
 *   <li>抖动一加，"下一次重投在什么时刻"就不再是一个可以从入参算出来的值，
 *       于是所有关于退避的断言都只能写成"落在某个区间内"——
 *       而区间断言对差一错误（比如漏乘一次、从 0 开始算）几乎不敏感。
 *       第 #25-4 轮已经吃过一次这个亏：只有精确断言才抓到了
 *       "延迟档位被静默按 1 秒处理"。</li>
 *   <li>本项目当前只有<b>一个</b>中继进程，惊群不存在。</li>
 * </ol>
 *
 * <p>⚠️ 因此这条策略有一条<b>明确的适用边界</b>：当中继横向扩到多副本时，
 * 必须给 {@link #backoffAfter(int)} 加抖动。加的时候不要把 {@code Math.random()}
 * 塞进来，而应当把随机源作为构造参数注入 —— 否则测试会变得偶发，
 * 而偶发的测试通常会被改成"重试三次以增加稳定性"，那等于把 flaky 藏起来。
 *
 * <h2>{@code maxAttempts} 是"最多尝试几次"，不是"最多重试几次"</h2>
 * 这是最容易被差一错误搞混的一处：{@code maxAttempts = 5} 意味着
 * 第 1..5 次尝试都会真的发出去，第 5 次失败后落 {@code FAILED} ——
 * 总共在网络上发了 5 次，不是 1 + 5 = 6 次。
 * 所以 {@link #exhausted(int)} 的判据是 {@code attempts >= maxAttempts}（不是 {@code >}）。
 *
 * <p>退避表（默认 5s 起、2 倍增长、封顶 5m）：
 * <pre>
 *   第 1 次失败后等  5s
 *   第 2 次失败后等 10s
 *   第 3 次失败后等 20s
 *   第 4 次失败后等 40s
 *   第 5 次失败后  → 不再等待，直接 FAILED（预算耗尽）
 * </pre>
 *
 * @param maxAttempts     最多投递尝试次数，必须 &ge; 1
 * @param initialBackoff  第一次失败后的等待时长，必须为正
 * @param maxBackoff      单次等待的上限，必须 &ge; {@code initialBackoff}
 * @param multiplier      增长倍数，必须 &ge; 1.0（等于 1.0 表示固定间隔）
 */
public record RetryPolicy(int maxAttempts, Duration initialBackoff, Duration maxBackoff, double multiplier) {

    /** 与 {@code tradehub.local-message.*} 默认配置保持一致的出厂值。 */
    public static RetryPolicy defaults() {
        return new RetryPolicy(5, Duration.ofSeconds(5), Duration.ofMinutes(5), 2.0d);
    }

    public RetryPolicy {
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts 必须 >= 1，实际 " + maxAttempts
                    + "。注意这里的语义是最多尝试几次（不是最多重试几次）：写 0 会造出一条永远不会被投递的消息。");
        }
        if (initialBackoff == null || initialBackoff.isNegative() || initialBackoff.isZero()) {
            throw new IllegalArgumentException("initialBackoff 必须为正，实际 " + initialBackoff);
        }
        if (maxBackoff == null || maxBackoff.compareTo(initialBackoff) < 0) {
            throw new IllegalArgumentException("maxBackoff(" + maxBackoff + ") 不能小于 initialBackoff("
                    + initialBackoff + ")——否则封顶规则会把首次退避也压小，退避就退不动了");
        }
        if (multiplier < 1.0d || Double.isNaN(multiplier)) {
            throw new IllegalArgumentException("multiplier 必须 >= 1.0，实际 " + multiplier
                    + "。小于 1 会让等待时间越来越短，那是催促而不是退避（退避的本意是给下游恢复时间）。");
        }
    }

    /**
     * 第 {@code attempts} 次尝试失败之后，应当等待多久再发起下一次。
     *
     * @param attempts 刚刚失败的那次尝试的序号（从 1 开始，<b>不是</b>已累加的字段值）
     */
    public Duration backoffAfter(int attempts) {
        if (attempts < 1) {
            throw new IllegalArgumentException("attempts 从 1 开始计数，实际 " + attempts);
        }
        long capMillis = maxBackoff.toMillis();
        long millis = initialBackoff.toMillis();
        // 用循环而不是 Math.pow：Math.pow 在 attempts 较大时先算出天文数字再被 min 截断，
        // 中途可能溢出成 Infinity，于是 min 拿到的是一个坏值。这里每步都先封顶再乘。
        for (int i = 1; i < attempts; i++) {
            if (millis >= capMillis) {
                return maxBackoff;
            }
            long grown = (long) (millis * multiplier);
            millis = Math.min(grown, capMillis);
        }
        return Duration.ofMillis(millis);
    }

    /**
     * 第 {@code attempts} 次尝试失败后，下一次允许尝试的时刻。
     *
     * @param lastAttemptAt 刚失败那次尝试发生的时刻
     * @param attempts      刚失败那次尝试的序号（从 1 开始）
     */
    public Instant nextAttemptAt(Instant lastAttemptAt, int attempts) {
        if (lastAttemptAt == null) {
            throw new IllegalArgumentException("lastAttemptAt must not be null");
        }
        return lastAttemptAt.plus(backoffAfter(attempts));
    }

    /** 重试预算是否已经用尽（{@code attempts} 已经达到或超过上限）。 */
    public boolean exhausted(int attempts) {
        return attempts >= maxAttempts;
    }

    /** 供日志与自检端点使用的可读描述（避免运维只看到一个裸的 5）。 */
    public String describe() {
        return "maxAttempts=" + maxAttempts
                + ", initial=" + initialBackoff
                + ", max=" + maxBackoff
                + ", multiplier=" + multiplier
                + "（无抖动：确定性优先，多副本部署时需注入随机源后再加）";
    }
}
