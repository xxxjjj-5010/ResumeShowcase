package com.tradehub.domain.mq;

import java.time.Instant;

/**
 * 本地消息表里的一条消息（<b>不可变</b>）。
 *
 * <h2>它要解决的问题，一句话</h2>
 * 第 #25-4 轮留下一个缺口：订单已经提交、库存已经预扣，但"30 分钟后关单"这条延迟消息
 * <b>是在本地事务提交之后、另外一个方法里</b>发出去的。进程若恰好死在这两步之间，
 * 订单就永远不会被自动关单，库存被永久占用，而且<b>没有任何记录能证明这条消息本该存在</b> ——
 * 事后既无法发现，也无法补发。
 *
 * <p>治法不是"把发消息挪进事务里"（跨网络调用不可能和本地事务原子），
 * 而是把<b>发消息这件事本身写进本地事务</b>：
 * <pre>
 *   一个本地事务里同时落三样东西：订单、库存变更、一条 state=INIT 的消息
 *   ↓ 事务提交成功 —— 至此"这条消息该发"已经是持久事实
 *   中继（另一个线程/定时任务）扫描 INIT → 投递 → 推进状态
 * </pre>
 * 于是"消息该不该发"和"订单在不在"共享同一个原子性，缺口消失。
 * 剩下的只有"投递失败了怎么办"，而那是可重试的、可观测的。
 *
 * <h2>为什么 {@code maxAttempts} 要存在消息里，而不是只放在 {@link RetryPolicy} 里</h2>
 * 策略是"怎么退避"，预算是"还能试几次"。把预算固化在消息上，是为了让
 * <b>改配置不会追溯地改变在途消息的命运</b>：如果预算只来自当前配置，
 * 那么把 {@code maxAttempts} 从 5 调成 3 的那一刻，一条已经试了 4 次的旧消息
 * 会在下一次扫描时突然被判死；调成 10 又会把一批早已放弃的消息复活。
 * 存进消息里，改配置只影响新消息 —— 这是一个可以被解释的行为。
 *
 * @param messageId      消息唯一 ID（本地生成，主键）
 * @param topic          目标主题
 * @param bizKey         业务主键（消费端幂等键；与 topic 一起唯一）
 * @param body           消息体（已在事务内序列化完成 —— 见下方说明）
 * @param delayLevel     延迟档位：{@code 0} 表示普通消息，{@code 1..18} 见 {@link DelayLevel}
 * @param state          当前状态
 * @param attempts       已经发生过的投递尝试次数（从 0 开始）
 * @param maxAttempts    本条消息的投递预算（最多尝试几次）
 * @param nextAttemptAt  下次允许被中继选中的时刻
 * @param lastError      最近一次失败的原因；从未失败过则为 {@code null}
 * @param createdAt      入表时刻（等于业务事务提交时刻）
 * @param updatedAt      最近一次状态变更时刻
 */
public record LocalMessage(String messageId,
                           String topic,
                           String bizKey,
                           String body,
                           int delayLevel,
                           LocalMessageState state,
                           int attempts,
                           int maxAttempts,
                           Instant nextAttemptAt,
                           String lastError,
                           Instant createdAt,
                           Instant updatedAt) {

    /**
     * 普通消息的延迟档位取值：{@code 0} 表示不延迟。
     *
     * <p>用 0 而不是让 {@code Integer} 为 {@code null}：延迟与否是一个必然有答案的问题，
     * 让它可以为空只会把判断散到各个调用点（然后某处忘了判空）。
     */
    public static final int NO_DELAY = 0;

    /**
     * 全字段校验。放在这里而不是散在各个迁移方法里，是因为这些不变量<b>对每一个状态都成立</b>：
     * 任何一条来自"构造正确"的迁移方法的消息，都必须通过这里。
     *
     * <p>特别注意 {@code body} 必须<b>在构造时就已序列化完成</b>：把对象带进消息表、
     * 在投递时才序列化，等于把"序列化可能失败"这件事挪到了事务之外 ——
     * 那时订单已经提交，失败的后果是消息永远发不出去，而这正是本机制要消灭的情况。
     */
    public LocalMessage {
        if (messageId == null || messageId.isBlank()) {
            throw new IllegalArgumentException("messageId must not be blank");
        }
        if (topic == null || topic.isBlank()) {
            throw new IllegalArgumentException("topic must not be blank");
        }
        if (bizKey == null || bizKey.isBlank()) {
            throw new IllegalArgumentException("bizKey must not be blank：它是消费端的幂等键，为空等于放弃幂等");
        }
        if (body == null || body.isBlank()) {
            throw new IllegalArgumentException("body must not be blank（投递前必须已完成序列化）");
        }
        if (delayLevel != NO_DELAY && !DelayLevel.isValid(delayLevel)) {
            throw new IllegalArgumentException(DelayLevel.rangeError(delayLevel));
        }
        if (state == null) {
            throw new IllegalArgumentException("state must not be null");
        }
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts 必须 >= 1，实际 " + maxAttempts);
        }
        if (attempts < 0 || attempts > maxAttempts) {
            // attempts > maxAttempts 说明有人绕过了预算检查自己加了一次。
            // 放它过去，这条消息就会在没有预算的情况下继续被选中，上限形同虚设。
            throw new IllegalArgumentException("attempts(" + attempts + ") 必须落在 0..maxAttempts(" + maxAttempts + ") 内");
        }
        if (nextAttemptAt == null) {
            throw new IllegalArgumentException("nextAttemptAt must not be null");
        }
        if (createdAt == null || updatedAt == null) {
            throw new IllegalArgumentException("createdAt/updatedAt must not be null");
        }
        if (updatedAt.isBefore(createdAt)) {
            throw new IllegalArgumentException("updatedAt(" + updatedAt + ") 早于 createdAt(" + createdAt + ")");
        }
    }

    /**
     * 与业务数据<b>在同一个本地事务里</b>落表的初始记录。
     *
     * <p>{@code nextAttemptAt = now} 而不是 {@code now + 某个延迟}：入表即"待投递"，
     * 中继下一次扫描就该看到它。这里不引入延迟是正确的，因为<b>业务语义上的延迟
     * 由 {@code delayLevel} 表达，由 broker 执行</b>；本地消息表上的时间只用来控制
     * "什么时候重试投递动作"，两者是两件事，混在一起会让"重试"顺带把业务延迟也放大。
     */
    public static LocalMessage initial(String messageId,
                                      String topic,
                                      String bizKey,
                                      String body,
                                      int delayLevel,
                                      int maxAttempts,
                                      Instant now) {
        return new LocalMessage(messageId, topic, bizKey, body, delayLevel, LocalMessageState.INIT,
                0, maxAttempts, now, null, now, now);
    }

    /** 这条消息是否要求 broker 延迟投递（决定受理后进 {@code SENT} 还是直接 {@code CONFIRMED}）。 */
    public boolean delayed() {
        return delayLevel != NO_DELAY;
    }

    /** 投递预算是否已耗尽（按"已经发生的尝试次数"计）。 */
    public boolean exhausted() {
        return state.pending() && attempts >= maxAttempts;
    }

    /** 本次投递将是第几次尝试（从 1 开始）；若已无预算返回 {@code 0}。 */
    public int nextAttemptNumber() {
        return exhausted() ? 0 : attempts + 1;
    }

    /**
     * broker 已受理这次投递。
     *
     * <p>去向取决于是否延迟消息，这是本机制里最容易写错的一处分支：
     * <ul>
     *   <li><b>延迟消息 → {@link LocalMessageState#CONFIRMED}</b>。它的"生效"发生在
     *       几十分钟之后、在消费者那里，中继等不到也不该等。若让它停在 {@code SENT}
     *       等下游确认，中继会判定它没送达并按退避重投 ——
     *       把一条 30 分钟后才该关单的消息变成一串立刻关单的消息。</li>
     *   <li><b>普通消息 → {@link LocalMessageState#SENT}</b>。受理不等于送达，
     *       等下游确认；确认超时后按同一条时间线重投（至多一次投递失败等价）。</li>
     * </ul>
     *
     * @param at              本次受理时刻
     * @param confirmDeadline 普通消息等待下游确认的截止时刻（延迟消息忽略此参数）
     */
    public LocalMessage acceptedByBroker(Instant at, Instant confirmDeadline) {
        requirePending("acceptedByBroker");
        int attemptNo = attempts + 1;
        if (attemptNo > maxAttempts) {
            throw new IllegalStateException("投递预算已用尽（attempts=" + attempts
                    + ", maxAttempts=" + maxAttempts + "），不应再发起第 " + attemptNo + " 次投递："
                    + "messageId=" + messageId);
        }
        if (!delayed() && confirmDeadline == null) {
            throw new IllegalArgumentException("普通消息必须给出下游确认截止时刻（否则 SENT 会永远不被重投）");
        }
        return new LocalMessage(messageId, topic, bizKey, body, delayLevel,
                delayed() ? LocalMessageState.CONFIRMED : LocalMessageState.SENT,
                attemptNo, maxAttempts,
                delayed() ? at : confirmDeadline,
                null, createdAt, at);
    }

    /**
     * 这次投递失败，但还有预算，退回待投递态等下一轮。
     *
     * <p>{@code lastError} 在这里<b>不是</b>可选的：一条反复失败的消息，最终要么成功要么落
     * {@code FAILED}，而那时候运维唯一能看到的现场就是这句话。如果失败时只 +1 不记原因，
     * 落 {@code FAILED} 的那一刻写下的是最后一次失败的原因 —— 而那通常不是最有信息量的一次
     * （往往是"连接被拒"这类末梢症状）。所以每次失败都覆盖写，把最新现场留在表里。
     *
     * <p>状态<b>保持原样</b>：原本是 {@code INIT} 就还是 {@code INIT}，原本是 {@code SENT}
     * （重投失败）就还是 {@code SENT}。已经交给过 broker 一次这件事不会因为一次重投失败而撤销。
     *
     * @param nextAttemptAt 下一次允许尝试的时刻（由 {@link RetryPolicy} 算出）
     */
    public LocalMessage deliveryRejected(Instant at, Instant nextAttemptAt, String error) {
        requirePending("deliveryRejected");
        int attemptNo = attempts + 1;
        if (attemptNo >= maxAttempts) {
            // 这是刻意设的闸门：最后一次尝试失败必须落 FAILED，而不是"再排一次等重试"。
            // 少这个判断，末尾那条记录会一直挂在 INIT 上等一个永远不会到来的下一次，
            // 而扫描器因为预算判断又不会选中它 —— 一条静默卡死的记录。
            throw new IllegalStateException("第 " + attemptNo + " 次已是最后一次尝试（maxAttempts=" + maxAttempts
                    + "），失败必须落 FAILED 而不是排重试：messageId=" + messageId);
        }
        return new LocalMessage(messageId, topic, bizKey, body, delayLevel, state,
                attemptNo, maxAttempts, nextAttemptAt, requireText(error), createdAt, at);
    }

    /**
     * 把这条消息判死（重试预算耗尽，或遇到不可重试的错误）。
     *
     * <p>允许从任何待投递状态进入，且<b>不校验 attempts</b>：除了"试满预算"，
     * 还有一类失败是没有重试价值的 —— 消息体超过 broker 上限、topic 不存在、
     * 目标被永久下线。让它们也去消耗 5 次投递预算，只会把一条注定失败的消息
     * 拖上几分钟才报警。调用方分得清这两种情况，这里不做过度约束。
     */
    public LocalMessage deliveryFailed(Instant at, String error) {
        requirePending("deliveryFailed");
        return new LocalMessage(messageId, topic, bizKey, body, delayLevel, LocalMessageState.FAILED,
                attempts + 1, maxAttempts, at, requireText(error), createdAt, at);
    }

    /**
     * 下游确认已消费。
     *
     * <p>重复确认是幂等的（返回自身）：确认这件事走网络，重发一次确认是常态，
     * 让它在第二次时报错只会逼上层写一个没有意义的 try/catch。
     *
     * <p>但 {@code INIT} 上确认是<b>错</b>：还没投递给 broker 的消息不可能被 downstream 消费到，
     * 出现这种情况必然是"消息 ID 用错了"或"确认走错了通道"，这种错误必须炸出来 ——
     * 静默接受它，就会把一条从未送达的消息标记成已完成。
     */
    public LocalMessage confirmed(Instant at) {
        if (state == LocalMessageState.CONFIRMED) {
            return this;
        }
        if (state != LocalMessageState.SENT) {
            throw new IllegalStateException("当前状态 " + state + " 不能被下游确认"
                    + "（只有 SENT 等得到确认；INIT 说明它还没被投递出去）：messageId=" + messageId);
        }
        return new LocalMessage(messageId, topic, bizKey, body, delayLevel, LocalMessageState.CONFIRMED,
                attempts, maxAttempts, at, lastError, createdAt, at);
    }

    private void requirePending(String action) {
        if (state.terminal()) {
            throw new IllegalStateException("状态 " + state + " 是终点，不能再执行 " + action
                    + "（终态不可降级：一旦允许，已确认的消息会被重投、已放弃的消息会自己复活）："
                    + "messageId=" + messageId);
        }
    }

    private static String requireText(String error) {
        if (error == null || error.isBlank()) {
            throw new IllegalArgumentException("失败原因不能为空：落库的现场信息是事后唯一的排障依据");
        }
        return error;
    }
}
