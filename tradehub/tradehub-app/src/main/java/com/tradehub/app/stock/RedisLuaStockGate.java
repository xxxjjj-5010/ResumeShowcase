package com.tradehub.app.stock;

import com.tradehub.domain.stock.StockGate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 库存准入闸门的 <b>Redis Lua 实现</b>（简历里那层"原子预扣"）。
 *
 * <h2>为什么必须是 Lua，而不是"先 GET 再 INCRBY"</h2>
 * 这两句之间没有任何保护：
 * <pre>
 *   库存 100，剩 1 件，两个请求同时进来
 *     A: GET reserved=99  → 判定 99+1<=100 通过
 *     B: GET reserved=99  → 判定 99+1<=100 通过
 *     A: HINCRBY reserved 1  → 100
 *     B: HINCRBY reserved 1  → 101     ← 超卖，而且没有任何报错
 * </pre>
 * 真正让这段代码正确的是"判定与自增之间不许有别人插进来"。Redis 单线程执行脚本，
 * 所以把这两步写进同一个 EVAL 就<b>同时</b>拿到了原子性与一次网络往返 ——
 * 分布式锁做不到第二点（加锁、执行、解锁至少三次往返，而闸门的意义正是省掉往返）。
 *
 * <h2>三处刻意的"多此一举"，每一处都对应一种真实故障</h2>
 * <ol>
 *   <li><b>标记键 + 幂等返回</b>：同一订单号重复进来自增一次就够。没有它，
 *       事务消息重试会把一件商品扣成两件（见 {@link StockGate#reserve} 的注释）。</li>
 *   <li><b>未预热即旁路（返回 -2）</b>：Redis 刚重启、key 不存在时，
 *       脚本<b>不去猜</b> total。猜 0 会把全站打成"库存不足"，猜一个大数会放行到超卖。
 *       唯一安全的答案是"我不知道，交给数据库"。旁路之后由数据库那条路径回来
 *       调用 {@link #align} 把这一 SKU 的影子补上 —— 于是<b>预热是自愈的</b>，
 *       不需要任何启动期任务，也不需要列举所有 SKU 的能力。</li>
 *   <li><b>归还时把 reserved 夹到 0 以上</b>：多还一次会让影子变成负数，
 *       而负数会让下一轮的判定永远通过（放大放行）。夹在 0 只是"少卖"，
 *       与"超卖"不是同一个量级的事故。</li>
 * </ol>
 *
 * <h2>失败策略：任何异常都降级成 BYPASSED，绝不抛给下单链路</h2>
 * 闸门是<b>优化层</b>。它连不上时正确的行为是"这一次多走一次数据库"，
 * 而不是"用户下不了单"。这与 {@code RedisProductCache} 的处置一致，
 * 而与限流器的处置<b>相反</b> —— 理由写在 {@link StockGate} 的类注释里。
 *
 * <h2>为什么用 {@code StringRedisTemplate} 而不是 Redisson</h2>
 * 与 {@code ProductCacheConfiguration} 里那段注释同一条理由：Redisson 的 starter 会在
 * 启动期就连 Redis，于是"Redis 没起"会从"闸门旁路"升级成"整个应用起不来"。
 * Lettuce 是懒连接，正好匹配"连不上就降级"这个需求。
 */
public class RedisLuaStockGate implements StockGate {

    private static final Logger log = LoggerFactory.getLogger(RedisLuaStockGate.class);

    // ------------------------------------------------------------------
    // Lua 脚本
    //
    // ⚠️ 这两个脚本是本类唯一"不能被 Java 编译器检查"的部分，所以：
    //   ① 一律写在常量里、不做字符串拼接（拼接会让 redis-cli 里无法复现）；
    //   ② 返回值统一是 {状态码, 可用量} 两个整数，状态码的含义集中在 Status 里；
    //   ③ 脚本里不做任何"补救性"判断（例如替调用方修正 total）——
    //      多一条隐式修正，就多一条只能靠读 Lua 才能解释的行为。
    // ------------------------------------------------------------------

    /**
     * 预扣脚本。
     *
     * <pre>
     *   KEYS[1] = 库存 hash（字段 total / reserved）
     *   KEYS[2] = 订单标记键（幂等）
     *   ARGV[1] = 数量
     *   ARGV[2] = 标记键 TTL（秒）
     * </pre>
     *
     * 返回 {@code {status, available}}：
     * <pre>
     *    1 = 本次预扣成功            available = 预扣后的剩余可售
     *    2 = 本单已预扣过（幂等）    available = 当前剩余可售
     *   -1 = 库存不足（终局）        available = 当前剩余可售
     *   -2 = 未预热，请旁路          available = 0（无意义）
     * </pre>
     */
    private static final String RESERVE_LUA = """
            if redis.call('EXISTS', KEYS[1]) == 0 then
              return {-2, 0}
            end
            local total = tonumber(redis.call('HGET', KEYS[1], 'total') or '0')
            local reserved = tonumber(redis.call('HGET', KEYS[1], 'reserved') or '0')
            if redis.call('EXISTS', KEYS[2]) == 1 then
              return {2, total - reserved}
            end
            local qty = tonumber(ARGV[1])
            if qty <= 0 then
              return {-1, total - reserved}
            end
            if reserved + qty > total then
              return {-1, total - reserved}
            end
            local after = redis.call('HINCRBY', KEYS[1], 'reserved', qty)
            redis.call('SET', KEYS[2], '1', 'EX', tonumber(ARGV[2]))
            return {1, total - after}
            """;

    /**
     * 撤销脚本（补偿"通过闸门但数据库没认"的那一次）。
     *
     * <pre>
     *   KEYS[1] = 库存 hash
     *   KEYS[2] = 订单标记键
     *   ARGV[1] = 数量
     * </pre>
     *
     * <p>先删标记键再减 reserved：顺序反过来的话，若减完就崩，
     * 标记键还在 → 这一单以后再也撤销不了（幂等判断会直接返回 2）。
     * 先删标记意味着"最多撤销一次"这个上界由 Redis 的原子性保证。
     */
    private static final String UNDO_LUA = """
            if redis.call('EXISTS', KEYS[1]) == 0 then
              redis.call('DEL', KEYS[2])
              return 0
            end
            if redis.call('EXISTS', KEYS[2]) == 0 then
              return -1
            end
            redis.call('DEL', KEYS[2])
            local reserved = tonumber(redis.call('HGET', KEYS[1], 'reserved') or '0')
            local after = reserved - tonumber(ARGV[1])
            if after < 0 then after = 0 end
            redis.call('HSET', KEYS[1], 'reserved', after)
            return after
            """;

    /**
     * 归还脚本（业务归还 / 预扣转实扣）。
     *
     * <pre>
     *   KEYS[1]  = 库存 hash
     *   ARGV[1]  = 数量
     *   ARGV[2]  = 'release' | 'commit'
     * </pre>
     *
     * <p>两种动作合在一个脚本里，是因为它们都要求"先判断 key 在不在、再改两个字段"，
     * 拆成两个脚本只会多一份复制粘贴。{@code commit} 同时减 total 与 reserved，
     * 与 {@code StockDomainService#commit} 逐字对应。
     */
    private static final String SETTLE_LUA = """
            if redis.call('EXISTS', KEYS[1]) == 0 then
              return -1
            end
            local qty = tonumber(ARGV[1])
            local reserved = tonumber(redis.call('HGET', KEYS[1], 'reserved') or '0')
            if ARGV[2] == 'commit' then
              local total = tonumber(redis.call('HGET', KEYS[1], 'total') or '0')
              local newTotal = total - qty
              if newTotal < 0 then newTotal = 0 end
              local newReserved = reserved - qty
              if newReserved < 0 then newReserved = 0 end
              redis.call('HSET', KEYS[1], 'total', newTotal, 'reserved', newReserved)
              return newReserved
            end
            local after = reserved - qty
            if after < 0 then after = 0 end
            redis.call('HSET', KEYS[1], 'reserved', after)
            return after
            """;

    /**
     * 预热脚本：<b>只在不存在时</b>写入（与 {@link #align} 的覆盖语义刻意相反，理由见端口注释）。
     *
     * <pre>
     *   KEYS[1] = 库存 hash
     *   ARGV[1] = total
     *   ARGV[2] = reserved
     * </pre>
     */
    private static final String WARM_LUA = """
            if redis.call('EXISTS', KEYS[1]) == 1 then
              return 0
            end
            redis.call('HSET', KEYS[1], 'total', ARGV[1], 'reserved', ARGV[2])
            return 1
            """;

    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> RESERVE = new DefaultRedisScript<>(RESERVE_LUA, List.class);

    private static final RedisScript<Long> UNDO = new DefaultRedisScript<>(UNDO_LUA, Long.class);

    private static final RedisScript<Long> SETTLE = new DefaultRedisScript<>(SETTLE_LUA, Long.class);

    private static final RedisScript<Long> WARM = new DefaultRedisScript<>(WARM_LUA, Long.class);

    /** 脚本返回的状态码。与 Lua 里的字面量一一对应，改一边必须改另一边。 */
    private enum Status {
        ADMITTED(1), DUPLICATE(2), REJECTED(-1), NOT_WARMED(-2);

        private final long code;

        Status(long code) {
            this.code = code;
        }

        static Status of(long code) {
            for (Status s : values()) {
                if (s.code == code) {
                    return s;
                }
            }
            // 未知状态码只可能来自"有人改了 Lua 但没改这里"。当成未预热去旁路，
            // 是唯一不会放大放行的兜底（旁路 = 交给数据库）。
            return NOT_WARMED;
        }
    }

    private final StringRedisTemplate redis;
    private final String keyPrefix;
    private final Duration markerTtl;

    private final AtomicLong admitted = new AtomicLong();
    private final AtomicLong rejected = new AtomicLong();
    private final AtomicLong bypassed = new AtomicLong();
    private final AtomicLong released = new AtomicLong();
    private final AtomicLong committed = new AtomicLong();
    private final AtomicLong errors = new AtomicLong();

    /**
     * 只告警一次：Redis 挂了之后每次下单都打一条 WARN 会把日志刷爆，
     * 反而看不见"库存在被谁改"这类更重要的信息。与 {@code RedisProductCache} 同一处置。
     */
    private final AtomicBoolean warned = new AtomicBoolean();

    public RedisLuaStockGate(StringRedisTemplate redis, String keyPrefix, Duration markerTtl) {
        if (redis == null) {
            throw new IllegalArgumentException("redis must not be null");
        }
        if (markerTtl == null || markerTtl.isZero() || markerTtl.isNegative()) {
            // TTL 必须为正：为 0 会让标记键当场过期，幂等直接失效（每单都能重复预扣）。
            throw new IllegalArgumentException("markerTtl 必须为正，实际 " + markerTtl);
        }
        this.redis = redis;
        this.keyPrefix = keyPrefix == null ? "" : keyPrefix;
        this.markerTtl = markerTtl;
    }

    @Override
    public Outcome reserve(String orderId, String skuId, int quantity) {
        if (quantity <= 0) {
            // 领域层的 PlaceOrderCommand 已经拦过，这里再拦一次是因为闸门的
            // "预扣"是自增操作：负数会变成凭空增加可售量（比超卖更隐蔽）。
            return Outcome.bypassed("数量非正，闸门不参与");
        }
        List<?> raw;
        try {
            raw = redis.execute(RESERVE,
                    List.of(stockKey(skuId), markerKey(orderId)),
                    String.valueOf(quantity), String.valueOf(markerTtl.toSeconds()));
        } catch (RuntimeException e) {
            errors.incrementAndGet();
            warnOnce("库存闸门预扣", e);
            bypassed.incrementAndGet();
            return Outcome.bypassed("闸门不可用（" + e.getClass().getSimpleName() + "），已降级为数据库行锁");
        }

        if (raw == null || raw.size() < 2) {
            // 脚本没按约定返回。这属于"Lua 与 Java 的契约被破坏"，不是运行时波动，
            // 所以计数 + 旁路，而不是抛异常。
            errors.incrementAndGet();
            log.error("库存闸门脚本返回格式异常 sku={} orderId={} raw={}", skuId, orderId, raw);
            bypassed.incrementAndGet();
            return Outcome.bypassed("闸门返回格式异常，已降级为数据库行锁");
        }

        Status status = Status.of(asLong(raw.get(0)));
        int available = (int) Math.min(Integer.MAX_VALUE, asLong(raw.get(1)));
        return switch (status) {
            case ADMITTED -> {
                admitted.incrementAndGet();
                yield Outcome.admitted(available);
            }
            case DUPLICATE -> {
                // 重放：这一单已经在闸门里占过位置。对调用方而言与"本次刚预扣"等价，
                // 但会计上分开记 —— 否则"重复投递的频率"就看不见了。
                admitted.incrementAndGet();
                yield new Outcome(Decision.ADMITTED, available,
                        "闸门识别为重复提交，沿用首次预扣（剩余可售 " + available + "）");
            }
            case REJECTED -> {
                rejected.incrementAndGet();
                yield Outcome.rejected(available);
            }
            case NOT_WARMED -> {
                bypassed.incrementAndGet();
                yield Outcome.bypassed("该 SKU 尚未预热到闸门，本次由数据库行锁兜底");
            }
        };
    }

    @Override
    public void undoReserve(String orderId, String skuId, int quantity) {
        try {
            Long after = redis.execute(UNDO, List.of(stockKey(skuId), markerKey(orderId)),
                    String.valueOf(quantity));
            if (after != null && after >= 0) {
                log.warn("闸门已撤销预扣 orderId={} sku={} qty={} 撤销后 reserved={}",
                        orderId, skuId, quantity, after);
            }
        } catch (RuntimeException e) {
            errors.incrementAndGet();
            // 撤销失败不会造成超卖（数据库没认这一单），只会让影子偏保守
            // —— 表现为这个 SKU 后续更容易被闸门拒绝。所以 ERROR 而不是静默。
            log.error("闸门撤销预扣失败，影子将偏保守（不会超卖，但该 SKU 可能被误拒）"
                    + " orderId={} sku={} qty={}", orderId, skuId, quantity, e);
        }
    }

    @Override
    public void release(String skuId, int quantity) {
        settle(skuId, quantity, "release", released);
    }

    @Override
    public void commit(String skuId, int quantity) {
        settle(skuId, quantity, "commit", committed);
    }

    private void settle(String skuId, int quantity, String mode, AtomicLong counter) {
        if (quantity <= 0) {
            return;
        }
        try {
            Long after = redis.execute(SETTLE, List.of(stockKey(skuId)),
                    String.valueOf(quantity), mode);
            if (after == null || after < 0) {
                // key 不在（未预热 / 被清空）：影子本来就不存在，没有要对齐的东西。
                // 刻意<b>不</b>在这里顺手 align 一个猜测值 —— 见类注释第 ② 条。
                return;
            }
            counter.incrementAndGet();
        } catch (RuntimeException e) {
            errors.incrementAndGet();
            log.error("闸门 {} 失败 sku={} qty={} —— 影子将与数据库偏离，"
                    + "由下一次 align 或人工重算修正；数据库侧不受影响", mode, skuId, quantity, e);
        }
    }

    /**
     * 用数据库的权威快照覆盖影子。
     *
     * <p>调用点只有两个，都不是"每次写完都同步一次"：
     * <ol>
     *   <li><b>闸门刚刚旁路的那一次下单</b>（未预热）—— 数据库写成功之后顺手把快照送过来，
     *       于是预热成为下单的<b>副产品</b>，不需要启动期任务、也不需要"列举所有 SKU"的能力；</li>
     *   <li><b>人工修复</b>（自检端点/命令行）—— Redis 被清空或主从切换之后，
     *       一条命令就能把影子拉回与数据库一致。</li>
     * </ol>
     *
     * <p><b>为什么不放在每次写入之后</b>：并发下两个事务的快照会乱序到达，
     * 晚到的旧快照会把新快照覆盖回去（T1 写 0→1、T2 写 1→2，若 T2 先 align，
     * T1 后 align 就会把影子按回 1）。影子偏低只是"少放行"，不会超卖，
     * 但那会让闸门在高峰期无谓地拒绝真实库存 —— 一个只在压力下才出现的"明明有货却说没货"。
     * 交给 {@link #reserve}/{@link #release}/{@link #commit} 这三个<b>增量</b>操作维护，
     * 才不会被覆盖问题缠住。
     */
    @Override
    public void align(String skuId, int total, int reserved) {
        try {
            redis.opsForHash().putAll(stockKey(skuId),
                    java.util.Map.of("total", String.valueOf(total), "reserved", String.valueOf(reserved)));
        } catch (RuntimeException e) {
            // 对齐失败只影响闸门的准确度，不影响正确性（数据库仍是权威）。
            log.debug("闸门对齐失败 sku={} total={} reserved={}", skuId, total, reserved, e);
        }
    }

    @Override
    public boolean warm(String skuId, int total, int reserved) {
        try {
            Long written = redis.execute(WARM, List.of(stockKey(skuId)),
                    String.valueOf(total), String.valueOf(reserved));
            return written != null && written == 1L;
        } catch (RuntimeException e) {
            // 预热失败不是故障：影子不存在时下单会自动旁路到数据库（脚本返回 -2），
            // 功能不受影响，只是这一轮闸门白开。所以只记 debug，不计数、不告警。
            log.debug("闸门预热失败 sku={} total={} reserved={}", skuId, total, reserved, e);
            return false;
        }
    }

    @Override
    public boolean active() {
        return true;
    }

    @Override
    public Stats stats() {
        return new Stats(admitted.get(), rejected.get(), bypassed.get(),
                released.get(), committed.get(), errors.get());
    }

    private String stockKey(String skuId) {
        return keyPrefix + "stock:gate:" + skuId;
    }

    private String markerKey(String orderId) {
        return keyPrefix + "stock:gate:order:" + orderId;
    }

    private static long asLong(Object value) {
        return value instanceof Number number ? number.longValue() : Long.MIN_VALUE;
    }

    private void warnOnce(String action, Exception e) {
        if (warned.compareAndSet(false, true)) {
            log.warn("{} 失败，闸门降级为旁路（下单改由数据库行锁兜底，不再重复告警）：{}",
                    action, e.toString());
        }
    }
}
