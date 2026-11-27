package com.tradehub.domain.mq;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 本地消息表的<b>窄端口</b>。
 *
 * <h2>它不是"一个表"的 CRUD，而是三件不同的事</h2>
 * <pre>
 *   enqueue  —— 写：必须调用方已经开好事务，和业务数据同生共死
 *   selectDue + advance —— 中继的读取与推进：必须能容忍并发（CAS）
 *   confirm  —— 消费端的回执：中继之外的第二条写路径
 * </pre>
 * 把这三件事放进一个接口，是因为它们共享同一个不变量集合；但方法刻意不多：
 * 没有 {@code findAll}、没有 {@code update}（只有带期望状态的 {@code advance}）、
 * 没有 {@code delete}（终态记录<b>要留着</b>，见下）。
 *
 * <h2>为什么没有 delete：终态记录是证据</h2>
 * 落 {@code CONFIRMED} 的记录看起来"没用了"，但它正是"这条业务意图被送达过"的凭据；
 * 落 {@code FAILED} 的记录更是唯一的事故现场。真 PG 实现里会有<u>单独的</u>归档任务
 * 把超过保留期（比如 7 天）的终态记录搬到历史表 —— 那是运维策略，
 * 不是业务代码该在这个端口上随手做的删除。所以端口上不给 {@code delete}。
 *
 * <h2>幂等入队：同 (topic, bizKey) 只可能有一条</h2>
 * 业务代码可能因为重试而下单两次（用户双击、网关重放），但<b>订单号相同</b>。
 * 此时第二条 {@code enqueue} 必须返回<b>第一条</b>的原样记录，而不是覆盖或报错：
 * <ul>
 *   <li>覆盖 → 把一条可能已 {@code SENT} 的记录打回 {@code INIT}，等于人为制造重投；</li>
 *   <li>报错 → 让一个正常的重试请求变成失败，而重复下单在业务上本应被订单号唯一键挡住。</li>
 * </ul>
 * 这与 {@link LocalTransactionLog#record} 的"同一个 key 永不改变"是同一条纪律，
 * 只是落点不同：那边记的是裁决，这边记的是待办。
 */
public interface LocalMessageStore {

    /**
     * 入表（<b>必须与业务数据在同一个本地事务里调用</b>）。
     *
     * <p>幂等：若 {@code (topic, bizKey)} 已存在，原样返回既有记录，不覆盖、不报错。
     * 因此调用方可以放心在"重试的下单请求"上再次调用它。
     *
     * @return 表里的那条记录（可能是本次写入的，也可能是既有的）
     */
    LocalMessage enqueue(LocalMessage message);

    /** 按消息 ID 查。 */
    Optional<LocalMessage> find(String messageId);

    /** 按业务键查（消费端只有业务键可用，没有消息 ID）。 */
    Optional<LocalMessage> findByBizKey(String topic, String bizKey);

    /**
     * 选中当前到期可投递的记录（中继的输入）。
     *
     * <p>判据有三条，缺一不可：
     * <pre>
     *   state 未到终点          —— CONFIRMED/FAILED 永不再投
     *   nextAttemptAt <= now    —— 退避还没到期的不要提前捞出来
     *   attempts < maxAttempts  —— 预算已空但状态还没落 FAILED 的（例如被手工改过库）也不捞
     * </pre>
     * 第三条看起来冗余（状态机本该保证不存在这种记录），但它是一条<b>防御性判据</b>：
     * 一旦因为任何原因出现了这种记录，被选中就意味着"在没有预算的情况下继续投递"，
     * 而这类记录本来的表现是在表里静静躺着。宁可让它躺着等人来看，
     * 也不要让它继续跑 —— 前者是可发现的，后者是不可发现的。
     *
     * @param limit 单批上限，必须 &ge; 1（限批是为了让中继的一次扫描有界，
     *              不能因为表里积压了一万条就把线程占住几分钟）
     */
    List<LocalMessage> selectDue(Instant now, int limit);

    /**
     * 带期望状态的条件推进（CAS），语义等价于
     * {@code UPDATE ... WHERE message_id = ? AND state = ?}。
     *
     * <p>为什么必须有 CAS，而不是 {@code update(messageId, next)}：
     * 中继是"读到一批 → 逐条投递 → 写回"。投递是耗时操作，读与写之间有窗口；
     * 若有两个中继（滚动发布的旧副本 + 新副本、或者被手工起了第二个），
     * 两边会同时捞到同一条并各投一次 —— 一个无条件 {@code update} 会把这个错误
     * 掩盖成"最后写的赢"，而下游已经收到了两条。<b>下游的幂等是必要的，
     * 但中继不该靠下游来兜自己的错。</b>
     *
     * <p><b>终态不可改写</b>：当前状态若已是终点（{@code CONFIRMED}/{@code FAILED}），
     * 一律返回 {@code false}，即使 {@code next} 是同一个终态。调用方应把 {@code false}
     * 当成"这条已经被别人处理完了"，而不是错误 —— 于是"跳过"变成一条正常的控制流。
     *
     * @param expected 读取这条记录时它处于的状态
     * @param next     要写入的新版本（其 {@code messageId} 必须与 {@code messageId} 相同）
     * @return 是否真的写入成功（{@code false} = 状态不匹配 / 已到终点 / 记录不存在）
     */
    boolean advance(String messageId, LocalMessageState expected, LocalMessage next);

    /**
     * 消费端确认（按业务键，因为消费端手里只有业务键）。
     *
     * <p>转移到 {@code CONFIRMED} 只在 {@code SENT} 上成立；
     * 对已经是 {@code CONFIRMED} 的再次确认返回 {@code true}（幂等）。
     * 记录不存在、或处于 {@code INIT}/{@code FAILED} 时返回 {@code false}。
     */
    boolean confirm(String topic, String bizKey);

    /** 全表各状态的记录数（供排障端点与"积压是否在增长"的告警使用）。 */
    Map<LocalMessageState, Long> countByState();

    /**
     * 指定主题下各状态的记录数。
     *
     * <p>为什么在"全表计数"之外还要一个按主题的：一条消息"发出去没有"这件事<b>只有按主题看才有意义</b>。
     * 全表的 {@code INIT} 存量涨了，运维无法判断是"关单消息堵了"还是"某条新链路在试运行"；
     * 而"关单消息的 {@code CONFIRMED} 有几条"可以直接翻译成一句业务事实 ——
     * <b>有几个订单已经排上了自动关单</b>。这是排障端点最该回答的问题，
     * 也是 #25-4 留下的那个缺口在 #25-5 之后唯一诚实的量化形式。
     *
     * <p>刻意不提供"按业务键计数"之类的更细粒度：那会让端口开始承担查询侧（CQRS 的 Q）的职责，
     * 而本端口的每一个方法都必须是"运行时自己要用到的动作"。
     */
    Map<LocalMessageState, Long> countByState(String topic);

    /** 便捷计数（全表）；缺失状态记为 0。 */
    default long countOf(LocalMessageState state) {
        return countByState().getOrDefault(state, 0L);
    }

    /** 便捷计数（按主题）；缺失状态记为 0。 */
    default long countOf(String topic, LocalMessageState state) {
        return countByState(topic).getOrDefault(state, 0L);
    }

    /**
     * 业务键的复合形式：{@code topic} 与 {@code bizKey} 拼接。
     *
     * <p>用 {@code \u0000} 而不是 {@code ":"} 或 {@code "|"} 做分隔符：
     * 主题名和订单号都是外部可影响的值（主题来自配置，订单号里带用户 ID 片段），
     * 用一个可能出现在它们里面的字符做分隔符，就会产生
     * {@code ("a:b", "c")} 与 {@code ("a", "b:c")} 撞成同一个键的碰撞 ——
     * 表现为"两条不同的消息互相覆盖"，而这类 bug 在真实数据里极难复现。
     * {@code \u0000} 在 Java 字符串里合法，且不可能出现在主题名或订单号中。
     */
    static String businessKey(String topic, String bizKey) {
        return topic + '\u0000' + bizKey;
    }
}
