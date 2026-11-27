package com.tradehub.domain.mq;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * RocketMQ <b>4.9.x</b> 的内置延迟档位表。
 *
 * <h2>这不是"配置"，是 broker 协议的一部分</h2>
 * 4.x 的延迟消息实现方式很特别：发出去的不是"延迟 N 毫秒"，
 * 而是一个档位号（{@code delayLevel = 1..18}），broker 收到后把消息改写到一个内部主题
 * {@code SCHEDULE_TOPIC_XXXX} 的第 {@code delayLevel - 1} 号队列上，
 * 由定时任务按该队列的固定时间往后投递。
 *
 * <p>因此档位与时间的对应关系<b>由 broker 的 {@code messageDelayLevel} 配置决定</b>，
 * 客户端无法自定义。本机 {@code infra/rocketmq/broker.conf} 没有覆盖这一项，
 * 用的就是下面这张默认表。
 *
 * <h2>为什么这张表要写在领域层</h2>
 * 因为需要一个<b>不依赖 broker 也能验证</b>的口径来源：
 * 进程内实现要用它把档位换算成真实的调度延迟，这样"选了 30m 档"这件事在离线单测里
 * 就能被断言（而不是只在连上 broker 时才验证）。两边共用同一张表，
 * 于是"进程内替身与真实现的延迟语义是否一致"变成一个可测的事实。
 *
 * <p>⚠️ 如果哪天有人改了 broker 的 {@code messageDelayLevel}，这张表就<b>不再成立</b>，
 * 而且不会有任何编译或启动报错，只会表现为"关单早了几分钟或晚了几小时"。
 * 所以日志里打的应当是 {@link #describe(int)} 的结果（"30m"）而不是裸的档位号（16）。
 */
public final class DelayLevel {

    public static final int MIN_LEVEL = 1;
    public static final int MAX_LEVEL = 18;

    private static final long SECOND = 1000L;
    private static final long MINUTE = 60 * SECOND;
    private static final long HOUR = 60 * MINUTE;

    /** 档位 -> (毫秒, 文案)，保持插入顺序以便排障时能一眼看到整张表。 */
    private static final Map<Integer, Level> TABLE;

    static {
        Map<Integer, Level> t = new LinkedHashMap<>();
        t.put(1, new Level(1, 1 * SECOND, "1s"));
        t.put(2, new Level(2, 5 * SECOND, "5s"));
        t.put(3, new Level(3, 10 * SECOND, "10s"));
        t.put(4, new Level(4, 30 * SECOND, "30s"));
        t.put(5, new Level(5, 1 * MINUTE, "1m"));
        t.put(6, new Level(6, 2 * MINUTE, "2m"));
        t.put(7, new Level(7, 3 * MINUTE, "3m"));
        t.put(8, new Level(8, 4 * MINUTE, "4m"));
        t.put(9, new Level(9, 5 * MINUTE, "5m"));
        t.put(10, new Level(10, 6 * MINUTE, "6m"));
        t.put(11, new Level(11, 7 * MINUTE, "7m"));
        t.put(12, new Level(12, 8 * MINUTE, "8m"));
        t.put(13, new Level(13, 9 * MINUTE, "9m"));
        t.put(14, new Level(14, 10 * MINUTE, "10m"));
        t.put(15, new Level(15, 20 * MINUTE, "20m"));
        t.put(16, new Level(16, 30 * MINUTE, "30m"));
        t.put(17, new Level(17, 1 * HOUR, "1h"));
        t.put(18, new Level(18, 2 * HOUR, "2h"));
        TABLE = Map.copyOf(t);
    }

    /** 生产用：支付时限 30 分钟。 */
    public static final int MINUTES_30 = 16;

    /** 联调用：最短档位，让"延迟投递"能在一次测试里被观察到。 */
    public static final int SECONDS_1 = 1;

    /** 联调用：10 秒档，用于"延迟确实生效（没有立刻投递）"的反向断言。 */
    public static final int SECONDS_10 = 3;

    private DelayLevel() {
    }

    /** 档位是否落在合法区间。 */
    public static boolean isValid(int level) {
        return level >= MIN_LEVEL && level <= MAX_LEVEL;
    }

    /** 档位对应的延迟毫秒数；越界返回空 —— 由调用方决定是抛异常还是拒绝投递。 */
    public static Optional<Long> millisOf(int level) {
        Level level1 = TABLE.get(level);
        return level1 == null ? Optional.empty() : Optional.of(level1.millis());
    }

    /** 档位对应的时间文案；越界时返回 {@code unknown(N)} 而不是抛异常（供日志使用）。 */
    public static String describe(int level) {
        Level level1 = TABLE.get(level);
        return level1 == null ? "unknown(" + level + ")" : level1.label();
    }

    /** 越界时抛出的统一信息，避免多处实现各写一句。 */
    public static String rangeError(int level) {
        return "延迟档位必须在 " + MIN_LEVEL + ".." + MAX_LEVEL + " 之间（RocketMQ 4.9.x 内置档位），"
                + "实际传入 " + level + "。"
                + "注意：RocketMQ 4.x 不支持任意毫秒延迟，只有这 18 档；"
                + "越界值若被原样透传，broker 会静默按 1 秒处理。";
    }

    /** 档位定义。 */
    public record Level(int level, long millis, String label) {
    }
}
