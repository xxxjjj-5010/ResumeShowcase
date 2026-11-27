package com.tradehub.domain.stock;

/**
 * 库存<b>准入闸门</b>（窄端口）—— 高并发下挡在数据库前面的那一道。
 *
 * <h2>它在双层扣减里的位置：闸门 + 兜底，而不是"两个都算数"</h2>
 * <pre>
 *   请求 ──► ① 闸门（Redis Lua，一次 RTT，原子）
 *              │  拒绝 ──► 立刻返回「库存不足」，数据库连一条连接都没占用
 *              │  通过 ──► ② 数据库行锁（FOR UPDATE + 条件更新）—— 唯一权威
 *              │  旁路 ──► 直接进 ②（Redis 不可用 / 未预热）
 *              └─► ② 失败（并发抢到最后一件、SKU 被删、存储故障）
 *                        └─► ③ 撤销闸门里那一次预扣，回到与数据库一致
 * </pre>
 *
 * <h2>为什么闸门<b>不</b>是账本（这条决定了整套设计的正确性）</h2>
 * 闸门里的数字是 {@code total/reserved} 的一份<b>影子</b>，它可以因为 Redis 重启、
 * 被清空、主从切换而丢失或过期。<b>数据库那一层才是唯一权威</b>：
 * <ul>
 *   <li>影子<b>偏保守</b>（比数据库少放行）→ 只是少卖了货，可以接受；</li>
 *   <li>影子<b>偏乐观</b>（比数据库多放行）→ ② 会用行锁把它挡回来，然后走 ③ 撤销。
 *       所以即使影子全错，也<b>不会超卖</b> —— 超卖只可能由 ② 的错误造成。</li>
 * </ul>
 * 这条分工必须写在端口上，因为它是"Redis 挂了还能不能下单"这个问题的唯一答案：
 * <b>能</b>，退化成单层（数据库）而已，功能不受影响，只是吞吐回到数据库的天花板。
 *
 * <h2>与限流/配额的关键区别：这里可以安全地"失败即放行"</h2>
 * 限流器连不上 Redis 时必须<b>快速失败</b>（放过限流有安全含义），而闸门连不上 Redis 时
 * 必须<b>降级放行</b>（交给数据库兜底）。两者接的是同一个 Redis，
 * 失败策略却正好相反 —— 混用一条"中间件挂了就拒绝"的通用规则，会在这两处各错一次。
 *
 * <h2>为什么 {@link #reserve} 要带 {@code orderId}</h2>
 * 因为它必须是<b>幂等</b>的。事务消息的上游会重试、broker 回查后会重放，
 * 同一个订单号可能进这个方法两次。若只按 SKU 做 {@code HINCRBY}，
 * 第二次会把库存扣成两件 —— 而数据库那边有订单号唯一约束与本地事务日志会挡住重复，
 * 于是"闸门扣了两件、数据库只认一件"，两边从此对不上。
 * 带订单号之后，闸门用一枚短 TTL 的标记键实现"同一单只预扣一次"，
 * 与数据库侧的幂等键（订单号）严格同源。
 */
public interface StockGate {

    /**
     * 尝试为这一单预扣。
     *
     * <p><b>不抛异常</b>：闸门是优化层，它的任何故障都必须表现为
     * {@link Decision#BYPASSED}（交给数据库兜底），而不是把一次下单打成 500。
     *
     * @param orderId  订单号（幂等键，与数据库侧同源）
     * @param skuId    SKU
     * @param quantity 数量（必须为正）
     */
    Outcome reserve(String orderId, String skuId, int quantity);

    /**
     * 撤销一次"已经通过闸门但数据库没认"的预扣（③）。
     *
     * <p>幂等：重复调用、或对一单从未通过闸门的订单调用，都是无害的空操作 ——
     * 它靠标记键判断"这一单到底有没有在闸门里占过位置"。
     *
     * <p>刻意与 {@link #release} 分开：{@code release} 是<b>业务上的归还</b>
     * （取消/超时，数据库那边也真的把 reserved 减了），而本方法是<b>补偿</b>
     * （数据库那边从来就没加过）。混成一个方法，会让"归还了两次"这种事故
     * 在闸门里表现为余额悄悄变负，而在数据库里一切正常 —— 最难查的一类不一致。
     */
    void undoReserve(String orderId, String skuId, int quantity);

    /**
     * 业务归还（用户取消 / 超时关单）：闸门里的 reserved 减回去。
     *
     * <p>它与数据库侧的 {@link StockDomainService#release} 是同一件事的两半，
     * 必须由<b>同一个调用点</b>触发 —— 分成两处写，迟早有一处被漏掉，
     * 而症状是"闸门越来越保守，最后明明有货却全被拒"。
     */
    void release(String skuId, int quantity);

    /**
     * 预扣转实扣（支付成功）：闸门里的 total 与 reserved 一起减。
     *
     * <p>与 {@link StockDomainService#commit} 的语义逐字对应。只减 reserved 会让
     * 影子总量虚高，下一轮就会多放行 —— 那正是影子开始说谎的起点。
     */
    void commit(String skuId, int quantity);

    /** 闸门是否真的在工作（{@code false} = 所有调用都会 BYPASSED）。自检端点用它区分"没开"和"开了但为空"。 */
    boolean active();

    /**
     * 用数据库的权威快照覆盖影子（预热 / 修复）。
     *
     * <p>它不是"每次写完都同步一次"—— 那样会让影子在并发下被旧快照覆盖回去
     * （详见 {@code RedisLuaStockGate#align} 的注释）。它的调用点是<b>闸门刚刚旁路的那一次</b>
     * 和<b>人工修复</b>：前者让预热成为下单的副产品，后者让"Redis 被清空"可被一条命令修回来。
     *
     * <p>默认空实现：没有影子可对齐的装配（如纯数据库单层）不需要它。
     */
    default void align(String skuId, int total, int reserved) {
    }

    /**
     * 预热：<b>只在影子不存在时</b>写入初始快照。
     *
     * <p>与 {@link #align} 的区别是"存不存在"这三个字，而它决定了重启行为：
     * <ul>
     *   <li>{@code align} 覆盖 —— 人工修复用，因为修复的前提就是"影子是错的"；</li>
     *   <li>{@code warm} 不覆盖 —— 启动期用。Redis 里那份影子可能已经跟着当天几百单
     *       走到了 {@code reserved=37}，而种子配置里永远是 {@code reserved=0}；
     *       启动时无条件覆盖，等于<b>每次发版都凭空还回 37 件库存</b>。</li>
     * </ul>
     * 这个区别不能靠调用方自觉（"记得别在启动时调 align"是一句会被忘记的话），
     * 所以拆成两个名字：看到 {@code warm} 就知道它不会覆盖。
     *
     * @return {@code true} = 本次真的写入了（影子原本不存在）
     */
    default boolean warm(String skuId, int total, int reserved) {
        return false;
    }

    /** 观测。 */
    Stats stats();

    /**
     * 一次预扣的裁决。
     *
     * <p>三种结局必须分开，因为它们指向完全不同的下一步：
     * <ul>
     *   <li>{@link Decision#ADMITTED} —— 闸门已占位，进数据库；数据库若拒绝，记得 {@link #undoReserve}；</li>
     *   <li>{@link Decision#REJECTED} —— <b>终局</b>，不必进数据库（这是闸门存在的全部意义）；</li>
     *   <li>{@link Decision#BYPASSED} —— 闸门没参与，直接进数据库，行为与"没有闸门"完全一致。</li>
     * </ul>
     */
    enum Decision {
        ADMITTED("已预扣"),
        REJECTED("已拒绝"),
        BYPASSED("已旁路");

        private final String label;

        Decision(String label) {
            this.label = label;
        }

        public String getLabel() {
            return label;
        }
    }

    /**
     * @param decision  裁决
     * @param available 闸门认为的剩余可售量；{@link Decision#BYPASSED} 时为 {@code -1}（未知，不是 0）
     * @param detail    人类可读说明（进日志与自检端点）
     */
    record Outcome(Decision decision, int available, String detail) {

        public Outcome {
            if (decision == null) {
                throw new IllegalArgumentException("decision must not be null");
            }
            if (detail == null) {
                detail = "";
            }
        }

        public static Outcome admitted(int available) {
            return new Outcome(Decision.ADMITTED, available, "闸门已预扣，剩余可售 " + available);
        }

        public static Outcome rejected(int available) {
            return new Outcome(Decision.REJECTED, available, "闸门拒绝：剩余可售 " + available);
        }

        public static Outcome bypassed(String reason) {
            // available 用 -1 而不是 0：0 是一个"确实卖完了"的真实结论，
            // 而旁路时我们<b>什么都不知道</b>。用一个能被一眼看出"未知"的值，
            // 才不会在自检端点里被读成"库存为 0"。
            return new Outcome(Decision.BYPASSED, -1, reason);
        }

        public boolean admitted() {
            return decision == Decision.ADMITTED;
        }
    }

    /**
     * @param admitted 闸门放行次数
     * @param rejected 闸门拒绝次数（<b>这个数就是"被挡在数据库之前"的请求量</b>）
     * @param bypassed 旁路次数（Redis 不可用或未预热）
     * @param released 业务归还次数
     * @param committed 预扣转实扣次数
     * @param errors   闸门内部故障次数（<b>不为 0 说明 Redis 侧有问题，但下单没受影响</b>）
     */
    record Stats(long admitted, long rejected, long bypassed, long released, long committed, long errors) {

        /** 闸门替数据库挡下的比例。分母为 0 时返回 0，而不是 NaN。 */
        public double rejectRatio() {
            long total = admitted + rejected + bypassed;
            return total == 0 ? 0.0 : (double) rejected / total;
        }
    }

    /** 便于测试与"没有 Redis"的装配：一个恒旁路的空实现。 */
    static StockGate noop() {
        return new StockGate() {
            @Override
            public Outcome reserve(String orderId, String skuId, int quantity) {
                return Outcome.bypassed("闸门未启用");
            }

            @Override
            public void undoReserve(String orderId, String skuId, int quantity) {
            }

            @Override
            public void release(String skuId, int quantity) {
            }

            @Override
            public void commit(String skuId, int quantity) {
            }

            @Override
            public boolean active() {
                return false;
            }

            @Override
            public Stats stats() {
                return new Stats(0, 0, 0, 0, 0, 0);
            }
        };
    }
}
