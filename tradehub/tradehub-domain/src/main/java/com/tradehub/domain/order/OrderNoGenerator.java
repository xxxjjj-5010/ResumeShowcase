package com.tradehub.domain.order;

import com.tradehub.common.exception.BizException;
import com.tradehub.common.exception.TradeErrorCode;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * 订单号生成器（基因法）。
 *
 * <p>订单号结构（定长 {@value #LENGTH} 位纯数字，全部用 {@code String}，不用 long ——
 * 22 位十进制已超过 {@code Long.MAX_VALUE} 的 19 位）：
 *
 * <pre>
 *   时间戳(17)          分片基因(2)   序列(3)
 *   yyyyMMddHHmmssSSS   shardIndex   seq
 *   └──────────────┴─── 22 位 ────┘
 * </pre>
 *
 * <h2>为什么要塞"分片基因"</h2>
 * 订单表按 {@code userId} 分库分表。如果订单号里不带分片信息，那么"用订单号查订单"就必须
 * 广播到所有分片（N 个库 × M 张表全查一遍再归并），一张订单一次查询 = 16 次 DB 往返。
 *
 * <p>基因法把 {@code userId} 算出的分片序号直接写进订单号，于是<b>只看订单号就能定位到唯一的库和表</b>，
 * 查询退化成一次主键点查。代价是分片数一旦变更，老订单号的基因就"过期"了 —— 所以
 * {@link #locate} 会校验基因合法性并显式报错，而不是悄悄路由到错误的分片把数据写脏。
 *
 * <h2>为什么前缀是时间戳</h2>
 * 字符串字典序在<b>毫秒粒度</b>上等于时间序，这让订单号可以直接用作 ES/RocksDB 的排序键，
 * 也让人眼扫一遍分页结果就能看出时间关系。
 *
 * <p>注意这个性质的边界：<b>只有同一用户（同一基因）的订单号才保证整串严格递增</b>。
 * 因为 gene 位排在 seq 位之前，同一毫秒内两个不同用户的订单号，顺序由 gene 主导而非时间。
 * 它们属于同一毫秒，时间语义不受影响；但如果业务需要"按订单号全局严格排序"，
 * 就得把结构改成 {@code 时间戳 + 序列 + 基因}。这里保留 gene 在前的布局，
 * 是因为它让 {@code ORDER BY order_no} 在同城多机房场景下更利于按基因局部性聚集写入。
 * DB 里始终单独存 {@code create_time}，范围查询走索引，不依赖订单号。
 *
 * <h2>唯一性怎么保证</h2>
 * 时间戳（毫秒） + 序列（同毫秒内递增）已经保证单实例不重复。多实例部署时序列<b>必须</b>换成
 * 全局发号器（Redis {@code INCR} 一个 per-millisecond key，或号段模式），
 * 所以序列来源被抽成 {@link SequenceSupplier} 接口，由 Spring 配置注入，
 * 而这个类本身保持无状态依赖、可单测。
 *
 * <h2>⚠️ 唯一性的前提：时间戳与序列号必须来自同一次落座（2026-09-28 修）</h2>
 * 早期实现是"先读时钟，再单独要一个序列号"：
 * <pre>
 *   Instant now = clock.instant();           // 时间戳在这里定下
 *   int seq = sequenceSupplier.next(now.toEpochMilli());   // 序列号在锁里定下
 * </pre>
 * 两件事不在同一个临界区里，于是<b>到达序列号实现的顺序可以与读时钟的顺序不同</b>：
 * 线程 A 读到 {@code ms=100}，被调度挂起；线程 C 读到 {@code ms=101} 并先取号
 * （实现把 lastMilli 推进到 101、序列清零）；A 随后带着 {@code ms=100} 回来，
 * 实现发现"毫秒变了"就把序列<b>清零重发</b> —— 于是 {@code (100,0)} 被发了第二次。
 *
 * <p>真 PG + 真 RocketMQ 压测（128 并发、256 单）真实抓到过它，症状是三连：
 * <pre>
 *   trade_order 主键冲突      → 后到者本地事务回滚（ORDER_INSERT_FAILED）
 *   local_tx_log 拒绝覆盖     → 后到者的 ROLLBACK 裁决写不进去（赢家已记 COMMIT）
 *   接口返回自相矛盾的报文    → code=2 系统繁忙，detail 却是"订单已创建，库存已预扣…"
 * </pre>
 * 所以发号被收成一个不可分割的动作：{@link SequenceSupplier#next} 返回一个
 * {@link Seat}（<b>哪个毫秒 + 该毫秒里的哪个序列</b>），时间戳也取自它 ——
 * 回退必须一路传导到订单号前缀，只回退序列号是不够的。
 */
public final class OrderNoGenerator {

    public static final int TIMESTAMP_LEN = 17;
    public static final int GENE_LEN = 2;
    public static final int SEQUENCE_LEN = 3;
    public static final int LENGTH = TIMESTAMP_LEN + GENE_LEN + SEQUENCE_LEN;

    /** 同毫秒内最多 {@value #MAX_SEQUENCE}+1 个订单。超过说明这一毫秒的容量打满了，必须换毫秒重试。 */
    public static final int MAX_SEQUENCE = 999;

    private static final DateTimeFormatter TS_FORMAT = DateTimeFormatter.ofPattern("yyyyMMddHHmmssSSS");

    private final ShardSpec shardSpec;
    private final SequenceSupplier sequenceSupplier;
    private final Clock clock;

    public OrderNoGenerator(ShardSpec shardSpec, SequenceSupplier sequenceSupplier, Clock clock) {
        if (shardSpec == null) {
            throw new IllegalArgumentException("shardSpec must not be null");
        }
        if (sequenceSupplier == null) {
            throw new IllegalArgumentException("sequenceSupplier must not be null");
        }
        this.shardSpec = shardSpec;
        this.sequenceSupplier = sequenceSupplier;
        this.clock = clock == null ? Clock.system(ZoneId.of("Asia/Shanghai")) : clock;
    }

    /** 使用默认的"毫秒 + 进程内自增"序列，仅适用于单实例或本地开发。 */
    public static OrderNoGenerator forSingleInstance(ShardSpec shardSpec) {
        return new OrderNoGenerator(shardSpec, new LocalSequenceSupplier(), Clock.system(ZoneId.of("Asia/Shanghai")));
    }

    // ------------------------------------------------------------------
    // 生成
    // ------------------------------------------------------------------

    /**
     * 生成订单号。
     *
     * @param userId 下单用户 ID，决定分片基因
     */
    public String next(String userId) {
        if (userId == null || userId.isBlank()) {
            throw BizException.of(TradeErrorCode.PARAM_INVALID, "userId 不能为空，否则无法计算分片基因");
        }
        int gene = shardGene(userId, shardSpec);
        // ⚠️ 时间戳与序列号必须一起拿到（见类注释里那段"唯一性的前提"）。
        //    时钟在这里读、序列号在实现里取，但两者由同一次 next() 落定 ——
        //    实现负责把"读数顺序 ≠ 到达顺序"这件事吸收掉，绝不重发已用过的号位。
        Seat seat = sequenceSupplier.next(clock.instant().toEpochMilli());
        if (seat.sequence() < 0 || seat.sequence() > MAX_SEQUENCE) {
            // 本毫秒内序列耗尽。绝不回绕、绝不复用 —— 回绕就会产生重复订单号。
            throw BizException.retryable(TradeErrorCode.SEQUENCE_EXHAUSTED,
                    "毫秒 " + seat.epochMilli() + " 内订单号序列已用尽，请换一毫秒重试", null);
        }
        // 时间戳取"已落座"的那个毫秒，不是刚刚读到的那个：时钟回拨时前者更大，
        // 用它才能让订单号前缀与序列号一起单调（见 SequenceSupplier 的契约）。
        String timestamp = TS_FORMAT.format(Instant.ofEpochMilli(seat.epochMilli()).atZone(clock.getZone()));
        StringBuilder sb = new StringBuilder(LENGTH);
        sb.append(timestamp)
          .append(pad(gene, GENE_LEN))
          .append(pad(seat.sequence(), SEQUENCE_LEN));
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // 解析
    // ------------------------------------------------------------------

    /** 提取时间戳部分（17 位）。 */
    public static String timestampOf(String orderNo) {
        validate(orderNo);
        return orderNo.substring(0, TIMESTAMP_LEN);
    }

    /** 提取分片基因。 */
    public static int geneOf(String orderNo) {
        validate(orderNo);
        return Integer.parseInt(orderNo.substring(TIMESTAMP_LEN, TIMESTAMP_LEN + GENE_LEN));
    }

    /** 提取同毫秒内的序列号。 */
    public static int sequenceOf(String orderNo) {
        validate(orderNo);
        return Integer.parseInt(orderNo.substring(TIMESTAMP_LEN + GENE_LEN));
    }

    /**
     * 由订单号直接定位分库分表位置 —— 这是基因法的全部意义所在。
     *
     * @throws BizException 订单号格式非法，或基因超出当前分片规格（说明分片数被改过，
     *                      此时必须显式失败而不是猜一个位置）
     */
    public static ShardLocation locate(String orderNo, ShardSpec spec) {
        int gene = geneOf(orderNo);
        if (gene >= spec.shardCount()) {
            throw BizException.of(TradeErrorCode.PARAM_INVALID,
                    "订单号分片基因 " + gene + " 超出当前分片总数 " + spec.shardCount()
                            + "，分片规格可能已变更，拒绝路由");
        }
        return spec.locate(gene);
    }

    /**
     * 计算某个 userId 应落在哪个分片。
     *
     * <p>这里用 {@code Math.floorMod(hashCode, shardCount)}。{@code String.hashCode} 是 JDK
     * 规范定义的稳定实现，跨进程跨版本一致，够用；但它对短 ID 的雪崩效应一般，
     * 真实系统建议换成 64 位哈希（MurmurHash3 / xxHash）后取模，分布更均匀。
     * 这个选择不影响对外契约（基因仍然只是 2 位数字），所以留作后续替换点。
     */
    public static int shardGene(String userId, ShardSpec spec) {
        return Math.floorMod(userId.hashCode(), spec.shardCount());
    }

    private static void validate(String orderNo) {
        if (orderNo == null || orderNo.length() != LENGTH) {
            throw BizException.of(TradeErrorCode.PARAM_INVALID, "订单号长度必须为 " + LENGTH);
        }
        for (int i = 0; i < orderNo.length(); i++) {
            char c = orderNo.charAt(i);
            if (c < '0' || c > '9') {
                throw BizException.of(TradeErrorCode.PARAM_INVALID, "订单号必须为纯数字，位置 " + i + " 非法");
            }
        }
    }

    private static String pad(int value, int width) {
        String s = Integer.toString(value);
        if (s.length() >= width) {
            return s;
        }
        return "0".repeat(width - s.length()) + s;
    }

    // ------------------------------------------------------------------
    // 分片规格
    // ------------------------------------------------------------------

    /**
     * 分片规格。
     *
     * @param dataSourceCount       库数量
     * @param tableCountPerDataSource 每库的表数量
     */
    public record ShardSpec(int dataSourceCount, int tableCountPerDataSource) {

        public ShardSpec {
            if (dataSourceCount <= 0 || tableCountPerDataSource <= 0) {
                throw new IllegalArgumentException("分片规格必须为正数");
            }
            if (dataSourceCount * tableCountPerDataSource > 100) {
                // 基因只有 2 位十进制，分片数超过 100 就编码不下，必须扩位（改 GENE_LEN）
                throw new IllegalArgumentException("基因位宽仅 2 位，分片总数不能超过 100");
            }
        }

        public int shardCount() {
            return dataSourceCount * tableCountPerDataSource;
        }

        /** 基因 -> 具体的库下标与表下标。 */
        public ShardLocation locate(int gene) {
            if (gene < 0 || gene >= shardCount()) {
                throw BizException.of(TradeErrorCode.PARAM_INVALID, "基因 " + gene + " 越界");
            }
            return new ShardLocation(gene / tableCountPerDataSource, gene % tableCountPerDataSource);
        }
    }

    /**
     * 分片位置。
     *
     * @param dataSourceIndex 库下标（0-based）
     * @param tableIndex      表下标（0-based）
     */
    public record ShardLocation(int dataSourceIndex, int tableIndex) {

        /** 形如 {@code trade_order_1_3}，直接可用于拼表名。 */
        public String tableName(String logicalName) {
            return logicalName + "_" + dataSourceIndex + "_" + tableIndex;
        }
    }

    // ------------------------------------------------------------------
    // 序列来源
    // ------------------------------------------------------------------

    /**
     * 一次发号的落座：<b>用哪个毫秒</b>与<b>该毫秒里的哪个序列号</b>。
     *
     * <p>把两者合成一个值返回，而不是只返回序列号 —— 因为"回退"必须一路传导到订单号前缀。
     * 若实现吸收了乱序却只回退了序列号，回来的是 {@code (旧毫秒, 新序列)}，
     * 仍可能撞上第一轮用过的组合；只有"毫秒 + 序列"整体单调，重复才不可能出现。
     */
    public record Seat(long epochMilli, int sequence) {
    }

    /**
     * 号位来源。
     *
     * <p>抽成接口是为了让"多实例唯一"这件事可以替换实现：本地开发用进程内自增，
     * 生产用 Redis {@code INCR}。生成器本身不需要知道用的是哪种。
     */
    @FunctionalInterface
    public interface SequenceSupplier {

        /**
         * 取一个号位。
         *
         * <p><b>契约（两条同时满足，缺一就会重发订单号）：</b>
         * <ol>
         *   <li>对同一个 {@code epochMilli}，任何两次调用返回的 {@code sequence} 都不同；</li>
         *   <li>返回的 {@code epochMilli} <b>单调不减</b>：入参是调用方在锁外读到的时钟，
         *       并发下会乱序到达、时钟回拨时会变小。实现必须把这种情况吸收掉
         *       （改用已生效的、更大的毫秒继续自增），而不是把序列号清零重发。</li>
         * </ol>
         *
         * <p>第 2 条是对实现的硬要求，不是"尽力而为"：违反它的唯一后果就是重复订单号，
         * 而重复订单号在下游是主键冲突 + 回滚裁决被拒绝覆盖（见类注释）。
         *
         * @param epochMilli 调用方刚读到的毫秒（可能小于实现已生效的毫秒）
         * @return 落座的毫秒与该毫秒内的序列号
         */
        Seat next(long epochMilli);
    }

    /** 进程内自增号位。多实例部署下会产生重复订单号，仅限单实例/本地使用。 */
    static final class LocalSequenceSupplier implements SequenceSupplier {

        /** 已生效的毫秒。只在 {@link #next} 的临界区内读写。 */
        private long lastMilli = -1L;

        /** 已生效毫秒内发到哪个序列号。语义见 {@link SequenceSupplier} 的契约。 */
        private int seq = 0;

        @Override
        public Seat next(long epochMilli) {
            synchronized (this) {
                if (epochMilli > lastMilli) {
                    // 时间前进：这是唯一允许清零序列号的分支 —— 换了一毫秒，序列从 0 起。
                    lastMilli = epochMilli;
                    seq = 0;
                    return new Seat(lastMilli, 0);
                }
                // 入参不大于已生效毫秒（乱序到达 / 时钟回拨）：绝不回退。
                // 沿用已生效的毫秒继续自增，"毫秒 + 序列"因此严格单调，重复号不可能出现。
                // 旧实现这里用的是 `lastMilli != epochMilli`，于是迟到的旧毫秒会把序列清零重发。
                return new Seat(lastMilli, ++seq);
            }
        }
    }
}
