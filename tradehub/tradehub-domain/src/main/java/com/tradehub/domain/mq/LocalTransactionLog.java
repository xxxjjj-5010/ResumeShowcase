package com.tradehub.domain.mq;

import java.time.Instant;
import java.util.Optional;

/**
 * 本地事务日志（半消息模型的<b>回查依据</b>）。
 *
 * <h2>它为什么必须存在</h2>
 * {@link LocalTransactionExecutor#check(String)} 在物理上只能拿到一个业务主键：
 * 不同线程、几秒到几十秒之后、甚至进程重启之后。所以"我这个业务主键对应的本地事务
 * 到底提交了没有"这个问题，<b>唯一的答案来源就是一份持久化记录</b>。
 *
 * <p>没有这份记录时，回查只能靠猜，而两种猜法都是事故：
 * <pre>
 *   猜 COMMIT  → 本地事务其实失败了，下游收到一条"订单已创建"的消息，
 *                于是去扣库存、发券，扣到一个不存在的订单上 —— 多扣、多送
 *   猜 ROLLBACK → 本地事务其实成功了，下游永远收不到消息 —— 订单躺在库里没人发货
 * </pre>
 *
 * <h2>三态与 {@link LocalTransactionState} 的对应</h2>
 * <pre>
 *   日志里有 COMMITTED  → COMMIT
 *   日志里有 ROLLED_BACK→ ROLLBACK
 *   日志里查不到        → UNKNOWN（还在写、或者写日志的那次事务回滚了）
 * </pre>
 * 注意第三条<b>不是</b> ROLLBACK。"查不到"要返回 UNKNOWN 让 broker 稍后再问一次，
 * 因为"事务正在提交中、日志还没可见"和"事务确实失败了"是两个完全不同的状态，
 * 而回查机制存在的全部意义就是能等到它们分开。
 *
 * <h2>为什么回滚原因是一个枚举而不是一句话</h2>
 * 这句话有两个读者：排障的人和 API 的错误信息。前者要细节，后者要<b>稳定的分类</b>
 * （"库存不足"该返回 A0201 让用户换个数量，"订单写库失败"该返回 B0001 让用户稍后重试）。
 * 如果原因只是一段人类可读文本，上层就只能靠 {@code reason.contains("库存")} 去猜 ——
 * 文案一改，错误码就跟着错。所以这里是 {@code 枚举分类 + 自由文本细节} 两段式。
 */
public interface LocalTransactionLog {

    /**
     * 记录一次本地事务的最终裁决。
     *
     * <p>实现必须保证：<b>同一个 bizKey 的裁决一旦写下就不再改变</b>。
     * 重复写相同的裁决应当静默幂等（重试、补偿重投都会走到这里）；
     * 写入<b>不同</b>的裁决说明出现了"同一次事务被裁决了两次且结果不同"的严重 bug，
     * 实现应当抛异常拒绝覆盖 —— 覆盖等于把事故现场擦掉。
     *
     * @param state 只能是 COMMIT 或 ROLLBACK（UNKNOWN 表达的是"事实未知"，不能当事实落库）
     * @param cause 回滚原因码；COMMIT 时必须是 {@link RollbackCause#NONE}
     * @param reason 人类可读的细节，可为空
     */
    void record(String bizKey, LocalTransactionState state, RollbackCause cause, String reason);

    /** 读取某次本地事务的裁决记录；尚无记录时返回空。 */
    Optional<Entry> find(String bizKey);

    /** 便捷读取：查不到即 {@link LocalTransactionState#UNKNOWN}，绝不用其他值兜底。 */
    default LocalTransactionState lookup(String bizKey) {
        return find(bizKey).map(Entry::state).orElse(LocalTransactionState.UNKNOWN);
    }

    /**
     * 回滚原因码。新增取值时，上层 {@code RollbackCause -> ErrorCode} 的映射会因
     * {@code switch} 不穷尽而编译失败 —— 这是刻意的，逼着加原因的人同时决定它该怎么报错。
     */
    enum RollbackCause {

        /** 提交成功，无回滚原因。 */
        NONE,

        /** 库存不足：业务拒绝，可直接提示用户。 */
        STOCK_NOT_ENOUGH,

        /** SKU 不存在：种子数据缺失或参数错误。 */
        SKU_NOT_FOUND,

        /** 写订单失败：本地事务的一致性被破坏，需要人工介入。 */
        ORDER_INSERT_FAILED,

        /**
         * 关单消息入表失败：本地消息表写不进去，这一单的自动关单没有落点。
         *
         * <p>为什么它必须与 {@link #ORDER_INSERT_FAILED} 分开：两者的<b>处置完全不同</b>。
         * 写订单失败是"业务数据没能落库"（查订单表的那条唯一键即可）；
         * 而这条是"订单能落库，但负责关单的那条待办记录写不进去" ——
         * 排障时要看的是消息表的健康度（连接池、磁盘），不是订单表。
         * 合成一个原因码之后，运维会拿着一个错误的方向查很久。
         *
         * <p>⚠️ 在 {@code atomic() == true} 的装配下（真 PG 同事务，见 #25-5c）
         * 它的<b>含义变窄了</b>：不再是"要不要整体回滚"的依据（三处写入本来就同生共死），
         * 而只剩"最早失败的是哪一处写入"这个排障分类。所以它在两种装配下都会出现，
         * 只是"谁因为它做了什么事"不同：
         * <pre>
         *   atomic() == false → 触发一次显式补偿（把库存还回去）+ 落这条裁决
         *   atomic() == true  → 事务整体回滚 + 落这条裁决（没有任何补偿动作）
         * </pre>
         */
        TIMEOUT_MESSAGE_ENQUEUE_FAILED,

        /** 执行器收到的入参不是下单命令：编程错误。 */
        BAD_ARGUMENT,

        /** 其他未预期异常：兜底分类。 */
        INTERNAL_ERROR
    }

    /**
     * 一条本地事务裁决记录。
     *
     * @param bizKey     业务主键（订单号）
     * @param state      裁决结果，只可能是 COMMIT 或 ROLLBACK
     * @param cause      回滚原因码
     * @param reason     人类可读细节
     * @param recordedAt 记录时间
     */
    record Entry(String bizKey, LocalTransactionState state, RollbackCause cause,
                 String reason, Instant recordedAt) {

        public Entry {
            if (bizKey == null || bizKey.isBlank()) {
                throw new IllegalArgumentException("bizKey must not be blank");
            }
            if (state != LocalTransactionState.COMMIT && state != LocalTransactionState.ROLLBACK) {
                // UNKNOWN 不能落库：日志记录的是"已经发生的事实"，
                // 而 UNKNOWN 表达的是"事实未知"。把 UNKNOWN 写进去，
                // 回查就永远查不出结果，半消息会一直悬到超时被丢弃。
                throw new IllegalArgumentException("本地事务日志只能记录 COMMIT 或 ROLLBACK，实际 " + state);
            }
            if (cause == null) {
                throw new IllegalArgumentException("cause must not be null");
            }
            if (state == LocalTransactionState.COMMIT && cause != RollbackCause.NONE) {
                throw new IllegalArgumentException("提交成功却带着回滚原因 " + cause + "，两者必有一个是错的");
            }
            if (state == LocalTransactionState.ROLLBACK && cause == RollbackCause.NONE) {
                // 没有原因的回滚是无法排障的：回查只会告诉运维"这条消息被丢弃了"，
                // 而不知道是谁、为什么丢的。
                throw new IllegalArgumentException("回滚必须带上原因码，否则事后无法排障");
            }
            if (recordedAt == null) {
                throw new IllegalArgumentException("recordedAt must not be null");
            }
        }

        public boolean committed() {
            return state == LocalTransactionState.COMMIT;
        }
    }
}
