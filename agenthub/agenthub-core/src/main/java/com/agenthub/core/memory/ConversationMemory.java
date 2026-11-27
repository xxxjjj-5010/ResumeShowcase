package com.agenthub.core.memory;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;

/**
 * 会话记忆 —— 三级淘汰，让长会话既不撑爆上下文、也不失忆。
 *
 * <h2>为什么不能只做"最近 N 轮"</h2>
 * 最简单的记忆实现是滑动窗口：只带最近 N 轮进 prompt。它有个致命缺陷 ——
 * 用户在会话开头说的关键约束（"我们用的是 PG 不是 MySQL"、"金额单位是分"）
 * 会在第 N+1 轮时被无声地丢掉，此后模型的回答开始与本项目事实脱节，
 * 而用户看到的是一个"突然变傻"的助手，完全不知道为什么。
 *
 * <h2>三级结构与各自的职责</h2>
 * <table border="1">
 *   <tr><th>层级</th><th>存放</th><th>进 prompt</th><th>代价</th></tr>
 *   <tr><td>L1 窗口</td><td>最近若干轮<b>原文</b></td><td>总是</td><td>贵（token 全额占用）</td></tr>
 *   <tr><td>L2 摘要</td><td>更早历史的<b>压缩摘要</b></td><td>总是</td><td>便宜，但会丢细节</td></tr>
 *   <tr><td>L3 归档</td><td>更早历史的<b>原文</b>（有界）</td><td>按需召回</td><td>存储便宜，召回有成本</td></tr>
 * </table>
 *
 * <p>淘汰级联的方向是一致的：<b>L1 溢出 → 原文进 L3 + 待折叠 → 攒够一批折叠进 L2 →
 * L3 超上限则丢弃最旧的（此时它的信息已在 L2 里以摘要形式存在）</b>。
 * 每一级的容量都被独立约束，整条链上没有任何一处会无限增长。
 *
 * <h2>三个容易被忽略但会出事的细节</h2>
 * <ol>
 *   <li><b>窗口至少保留 1 轮</b>。窗口被清空后模型只剩摘要，会开始"泛泛而谈"。
 *       极端情况（单轮就超过整个预算，比如一次返回 100KB 的工具结果）
 *       由 {@link #snapshot} 里的内容级截断兜底，而不是把窗口清空。</li>
 *   <li><b>摘要失败不能丢历史</b>。模型超时/限流时摘要会失败，此时<b>必须</b>把待折叠轮次
 *       原样留着下轮重试。如果失败即清空，这几轮历史就永久蒸发了 —— 这是最隐蔽的一类数据丢失，
 *       因为系统看起来一切正常，只是"记性变差"。</li>
 *   <li><b>预算不足时先压摘要、再丢召回、最后才动窗口</b>。三者的价值密度是递减的，
 *       淘汰顺序必须按"先扔最不值钱的"来，而不是按"谁先来的"。</li>
 * </ol>
 *
 * <p>本类<b>有状态</b>，并按会话串行化（方法加了 {@code synchronized}）。
 * 把并发控制推给调用方是危险的：窗口与摘要是两本互相关联的账，
 * 两个线程交错 append 会让账目直接对不上。
 */
public class ConversationMemory {

    private final TokenEstimator estimator;
    private final Summarizer summarizer;
    private final Recaller recaller;
    private final Options options;

    /** L1：原文窗口，首部最旧。 */
    private final Deque<Turn> window = new ArrayDeque<>();

    /** L3：原文归档，首部最旧，供按需召回。 */
    private final Deque<Turn> archive = new ArrayDeque<>();

    /** 已离开窗口、还没被折叠进摘要的轮次。摘要失败时它不会被清空。 */
    private final List<Turn> pendingFold = new ArrayList<>();

    /** L2：滚动摘要。 */
    private String summary;

    private int windowTokens;
    private int pendingFoldTokens;

    private int foldsDone;
    private int summarizeFailures;

    public ConversationMemory(TokenEstimator estimator,
                              Summarizer summarizer,
                              Recaller recaller,
                              Options options) {
        if (estimator == null || summarizer == null || recaller == null) {
            throw new IllegalArgumentException("estimator/summarizer/recaller 均不可为 null");
        }
        if (options == null) {
            throw new IllegalArgumentException("options must not be null");
        }
        this.estimator = estimator;
        this.summarizer = summarizer;
        this.recaller = recaller;
        this.options = options;
    }

    /** 用默认参数与默认召回器装配。 */
    public static ConversationMemory withDefaults(Summarizer summarizer) {
        return new ConversationMemory(TokenEstimator.defaults(), summarizer,
                Recaller.keywordOverlap(), Options.defaults());
    }

    /**
     * 用指定预算装配。
     *
     * <p>预算必须来自配置，而不是写死默认值：三级记忆的容量上限直接决定了
     * "长会话在第几轮开始失忆"，而这个拐点应当由"模型上下文多大、单轮平均多长"推导出来，
     * 不同部署的答案不一样。
     */
    public static ConversationMemory withOptions(Summarizer summarizer, Options options) {
        return new ConversationMemory(TokenEstimator.defaults(), summarizer,
                Recaller.keywordOverlap(), options);
    }

    // ------------------------------------------------------------------
    // 写入
    // ------------------------------------------------------------------

    /** 追加一轮对话，并触发必要的淘汰与摘要。 */
    public synchronized void append(Turn turn) {
        if (turn == null) {
            throw new IllegalArgumentException("turn must not be null");
        }
        window.addLast(turn);
        windowTokens += turn.tokens();
        evictOverflow();
        foldIfNeeded();
    }

    /** 便捷重载。 */
    public synchronized void append(Turn.Role role, String content, long atMillis) {
        append(Turn.of(role, content, atMillis, estimator));
    }

    /** 清空全部三级。会话关闭或用户主动"清空上下文"时调用。 */
    public synchronized void clear() {
        window.clear();
        archive.clear();
        pendingFold.clear();
        summary = null;
        windowTokens = 0;
        pendingFoldTokens = 0;
    }

    /**
     * L1 溢出淘汰。
     *
     * <p>循环条件里带了 {@code window.size() > 1}：最后一条无论如何留在窗口里。
     * 它可能让 {@code windowTokens} 暂时超过预算（单条超大轮次的情况），
     * 这部分超出会在 {@link #snapshot} 里被内容级截断处理掉 ——
     * 因为"截断内容"和"丢掉整条"是两个不同的决定，前者必须由能看到输出格式的人来做。
     */
    private void evictOverflow() {
        while (windowTokens > options.windowTokenBudget() && window.size() > 1) {
            Turn evicted = window.pollFirst();
            windowTokens -= evicted.tokens();

            // L3：原文留档，供第三级按需召回
            archive.addLast(evicted);
            trimArchive();

            // 待折叠：攒批，避免每轮都调一次模型摘要
            pendingFold.add(evicted);
            pendingFoldTokens += evicted.tokens();
        }
    }

    /** L3 超上限时丢弃最旧的。它们的信息已由 L2 摘要承载，所以这里丢是安全的。 */
    private void trimArchive() {
        while (archive.size() > options.maxArchiveTurns()) {
            archive.pollFirst();
        }
    }

    /** 待折叠轮次攒够一批后压缩进 L2。 */
    private void foldIfNeeded() {
        if (pendingFoldTokens < options.summarizeAfterTokens()) {
            return;
        }
        String merged;
        try {
            merged = summarizer.summarize(summary, List.copyOf(pendingFold));
        } catch (RuntimeException e) {
            // 摘要失败 -> 历史原样保留，下轮重试。这里绝不清空 pendingFold。
            summarizeFailures++;
            return;
        }
        if (merged == null || merged.isBlank()) {
            summarizeFailures++;
            return;
        }
        summary = merged;
        pendingFold.clear();
        pendingFoldTokens = 0;
        foldsDone++;
    }

    // ------------------------------------------------------------------
    // 读取
    // ------------------------------------------------------------------

    /**
     * 产出本轮的上下文快照。
     *
     * <h2>预算模型：三个额度分别预留，不是抢同一个池子</h2>
     * {@code windowTokenBudget} 与 {@code summaryTokenBudget} 是<b>各自的保留额度</b>，
     * {@code totalPromptBudget} 减去这两个才是召回能用的余量。
     *
     * <p>为什么不能让三者抢同一个池子：召回是"按相关度排序后装入"，而相关度是启发式的，
     * 一旦它能挤占窗口的额度，就会出现"召回了 5 条历史片段，导致用户在上一句说的话没进上下文"
     * 这种荒唐结果 —— 而模型的表现会从"记性好"直接掉到"听不懂话"。
     * 预留额度把这种可能性从设计上排除掉，代价只是总预算的分配需要人工定一次。
     *
     * <p>淘汰顺序（价值密度递减）：截断摘要 → 丢弃低相关召回 → 从最旧的窗口轮次往前丢 →
     * 对剩下的最新一条做内容级截断。
     *
     * @param currentQuestion 当前用户问题，用于第三级召回
     */
    public synchronized Snapshot snapshot(String currentQuestion) {
        boolean truncated = false;
        int used = 0;

        // --- L2 摘要：在它自己的预留额度内，超了就头尾保留式截断 ---
        String effectiveSummary = null;
        if (summary != null && !summary.isBlank()) {
            effectiveSummary = summary;
            if (estimator.estimate(effectiveSummary) > options.summaryTokenBudget()) {
                effectiveSummary = truncateToTokens(effectiveSummary, options.summaryTokenBudget());
                truncated = true;
            }
            used += estimator.estimate(effectiveSummary);
        }

        // --- L3 召回：只能用"总预算 - 窗口预留 - 已用"这部分，抢不到窗口的额度 ---
        List<Turn> recalled = new ArrayList<>();
        int recallRoom = options.totalPromptBudget() - options.windowTokenBudget() - used;
        if (recallRoom > 0) {
            int roomStart = recallRoom;
            for (Turn t : recaller.recall(currentQuestion, List.copyOf(archive), options.recallTopK())) {
                if (t.tokens() <= recallRoom) {
                    recalled.add(t);
                    recallRoom -= t.tokens();
                } else {
                    truncated = true;
                }
            }
            used += roomStart - recallRoom;
        }

        // --- L1 窗口：先从最新往回装，保证"最近发生的事"优先留下 ---
        List<Turn> newestFirst = new ArrayList<>();
        Iterator<Turn> desc = window.descendingIterator();
        while (desc.hasNext()) {
            newestFirst.add(desc.next());
        }

        int windowRoom = Math.min(options.windowTokenBudget(), options.totalPromptBudget() - used);
        List<Turn> keptNewestFirst = new ArrayList<>();
        for (Turn t : newestFirst) {
            if (t.tokens() <= windowRoom) {
                keptNewestFirst.add(t);
                windowRoom -= t.tokens();
                used += t.tokens();
                continue;
            }
            if (keptNewestFirst.isEmpty() && windowRoom > 0) {
                // 最新的一轮都放不下：截断内容塞进去。
                // 宁可给模型看半句话，也好过让它完全不知道用户刚说了什么。
                String cut = truncateToTokens(t.content(), windowRoom);
                int cutTokens = estimator.estimate(cut);
                keptNewestFirst.add(new Turn(t.role(), cut, t.atMillis(), cutTokens));
                used += cutTokens;
            }
            truncated = true;
            break;
        }
        Collections.reverse(keptNewestFirst);

        return new Snapshot(effectiveSummary, List.copyOf(recalled),
                List.copyOf(keptNewestFirst), used, truncated);
    }

    /**
     * 按 token 预算截断文本：<b>保留头部 70% + 尾部 30%</b>，中间用省略标记替换。
     *
     * <p>为什么留尾巴：长文本的结论、结论性列表、报错栈的最后一行往往在末尾，
     * 只留头部会让模型看不到"所以结果是失败"这种最关键的一句。
     *
     * <p>兜底保证：无论预算多小，返回值都满足 {@code estimate(结果) <= maxTokens}。
     * 极端情况下退化为"只取前 {@code maxTokens} 个字符"——
     * 因为任何文本的 token 数都不会超过它的字符数，这个上界恒成立。
     */
    String truncateToTokens(String content, int maxTokens) {
        if (content == null || content.isEmpty() || maxTokens <= 0) {
            return "";
        }
        if (estimator.estimate(content) <= maxTokens) {
            return content;
        }
        int headLen = (int) (content.length() * ((double) maxTokens / estimator.estimate(content)) * 0.7d);
        int tailLen = (int) (content.length() * ((double) maxTokens / estimator.estimate(content)) * 0.3d);

        while (headLen + tailLen > 2) {
            int omitted = content.length() - headLen - tailLen;
            String candidate = content.substring(0, headLen)
                    + "\n…[已省略 " + omitted + " 字]…\n"
                    + content.substring(content.length() - tailLen);
            if (estimator.estimate(candidate) <= maxTokens) {
                return candidate;
            }
            headLen = headLen * 9 / 10;
            tailLen = tailLen * 9 / 10;
        }
        // 预算太小，连省略标记都放不下
        String fallback = content.substring(0, Math.min(content.length(), maxTokens));
        while (fallback.length() > 1 && estimator.estimate(fallback) > maxTokens) {
            fallback = fallback.substring(0, fallback.length() * 9 / 10);
        }
        return fallback;
    }

    // ------------------------------------------------------------------
    // 持久化
    // ------------------------------------------------------------------

    /**
     * 把三级状态导出成一个可序列化的值。
     *
     * <h2>为什么必须导出状态，而不是"把轮次存下来、下次重放一遍"</h2>
     * 重放看起来更简单：只要把历史轮次列表存起来，恢复时逐条 {@link #append} 即可。
     * 但它<b>不是等价的</b>：
     * <ol>
     *   <li>{@code append} 会触发淘汰与摘要。恢复一个 40 轮的会话会重新调用 40 次
     *       摘要器 —— 而摘要是要花钱的模型调用，且每次结果都会漂移（采样差异）。
     *       于是"重启服务"这个动作会悄悄改写历史摘要。</li>
     *   <li>重放要求把<b>所有</b>轮次原文都存下来，包括早已被 L3 丢掉的。
     *       存储成本随会话长度无界增长，而这个成本正好落在"最老的、最不值得留"的数据上。</li>
     * </ol>
     * 导出状态没有这两个问题：存的是"当前这三本账"，大小由三级的上限决定，与会话长度无关；
     * 恢复是赋值而不是重算，不会产生任何模型调用。
     *
     * <p>恢复时<b>不做</b>预算校验、也不触发淘汰：导入的是"上次运行结束时的合法状态"，
     * 它当时合法，现在也合法。若中途改小了预算，多余的轮次会在下一次 append 时被正常淘汰 ——
     * 让淘汰逻辑只存在于一个地方。
     */
    public synchronized State exportState() {
        return new State(summary,
                List.copyOf(window),
                List.copyOf(archive),
                List.copyOf(pendingFold),
                foldsDone,
                summarizeFailures);
    }

    /**
     * 用给定状态替换当前全部状态。
     *
     * <p>两个计数器（{@code foldsDone} / {@code summarizeFailures}）也一起恢复：
     * {@code summarizeFailures} 是"记忆是否在持续劣化"的唯一信号，
     * 每次重启都归零会让这个指标永远看不出长期趋势。
     */
    public synchronized void importState(State state) {
        if (state == null) {
            throw new IllegalArgumentException("state must not be null");
        }
        window.clear();
        archive.clear();
        pendingFold.clear();

        // 每一轮都用当前估算器重新称一遍，而不是沿用存储里的 tokens 字段。
        //
        // 这不是"多此一举的重算"：tokens 是随轮次一起被序列化下来的，
        // 它记录的是**写入那次运行时**所用估算器的口径。估算器一旦可替换
        // （例如从"按字符数估"换成真 tokenizer），存储里的数字与当前口径就不再一致，
        // 而预算账目、淘汰判断用的都是当前口径。若照抄旧值，账目会永久歪掉且无从纠正。
        // 注意必须重建每一轮本身（而不是只把总数重算）：淘汰链是逐轮扣减 tokens 的，
        // 汇总数对了、每轮的数不对，一样会歪。
        windowTokens = reEstimatedInto(window, state.window());
        reEstimatedInto(archive, state.archive());
        pendingFoldTokens = reEstimatedInto(pendingFold, state.pendingFold());

        summary = state.summary();
        foldsDone = state.foldsDone();
        summarizeFailures = state.summarizeFailures();
    }

    /** 按当前估算器重建轮次并装入集合，返回这批轮次的 token 合计。 */
    private int reEstimatedInto(Collection<Turn> target, List<Turn> source) {
        int total = 0;
        for (Turn t : source) {
            Turn fresh = Turn.of(t.role(), t.content(), t.atMillis(), estimator);
            target.add(fresh);
            total += fresh.tokens();
        }
        return total;
    }

    /**
     * 记忆的完整状态快照。
     *
     * <p>它是一个<b>纯数据</b>记录，不含任何存储细节（不关心存 Redis 还是文件），
     * 也不含任何业务逻辑 —— 这样核心层不需要为了"能被持久化"而引入序列化框架。
     * 具体怎么编码（JSON、Protobuf）是应用层的事。
     *
     * <p>刻意<b>不</b>把 {@code windowTokens} / {@code pendingFoldTokens} 放进来：
     * 它们是前三个列表的派生量，存两份一定会不一致，而不一致的那一份会被相信。
     * 同理，每一轮自带的 {@code Turn.tokens} 在 {@link #importState} 时也会被当前
     * {@link TokenEstimator} 重算 —— 序列化只是把这些数字带过来，不构成口径依据。
     *
     * @param summary           当前滚动摘要，可为 null
     * @param window            L1 窗口（时间正序）
     * @param archive           L3 归档（时间正序）
     * @param pendingFold       已离开窗口、待折叠进摘要的轮次
     * @param foldsDone         成功折叠次数
     * @param summarizeFailures 摘要失败次数
     */
    public record State(String summary,
                        List<Turn> window,
                        List<Turn> archive,
                        List<Turn> pendingFold,
                        int foldsDone,
                        int summarizeFailures) {

        public State {
            window = window == null ? List.of() : List.copyOf(window);
            archive = archive == null ? List.of() : List.copyOf(archive);
            pendingFold = pendingFold == null ? List.of() : List.copyOf(pendingFold);
            if (foldsDone < 0 || summarizeFailures < 0) {
                throw new IllegalArgumentException("计数器不得为负: foldsDone=" + foldsDone
                        + ", summarizeFailures=" + summarizeFailures);
            }
        }

        /** 是否为空状态。空的含义是"这是一个全新会话"，调用方据此省掉一次反序列化。 */
        public boolean isEmpty() {
            return summary == null && window.isEmpty() && archive.isEmpty() && pendingFold.isEmpty();
        }
    }

    // ------------------------------------------------------------------
    // 观测
    // ------------------------------------------------------------------

    public synchronized int windowSize() {
        return window.size();
    }

    public synchronized int windowTokens() {
        return windowTokens;
    }

    public synchronized int archiveSize() {
        return archive.size();
    }

    public synchronized int pendingFoldSize() {
        return pendingFold.size();
    }

    public synchronized int pendingFoldTokens() {
        return pendingFoldTokens;
    }

    public synchronized String summary() {
        return summary;
    }

    /** 成功折叠进摘要的次数。 */
    public synchronized int foldsDone() {
        return foldsDone;
    }

    /** 摘要失败的次数。这个指标必须暴露出去 —— 它长期大于 0 说明记忆在持续劣化。 */
    public synchronized int summarizeFailures() {
        return summarizeFailures;
    }

    // ------------------------------------------------------------------
    // 对外类型
    // ------------------------------------------------------------------

    /**
     * 一轮对话的上下文快照。
     *
     * @param summary        压缩后的历史摘要，可能为 {@code null}
     * @param recalled       按需召回的相关历史原文（时间正序）
     * @param window         最近对话原文（时间正序）
     * @param estimatedTokens 三部分合计的估算 token 数
     * @param truncated      本轮是否发生过截断或丢弃
     */
    public record Snapshot(String summary,
                           List<Turn> recalled,
                           List<Turn> window,
                           int estimatedTokens,
                           boolean truncated) {

        /** 渲染成可直接拼进 system prompt 的文本块。空的部分不会产生空标题。 */
        public String render() {
            StringBuilder sb = new StringBuilder();
            if (summary != null && !summary.isBlank()) {
                sb.append("【历史摘要】\n").append(summary).append('\n');
            }
            if (!recalled.isEmpty()) {
                sb.append("【相关历史片段】\n");
                for (Turn t : recalled) {
                    sb.append(t.render()).append('\n');
                }
            }
            if (!window.isEmpty()) {
                sb.append("【最近对话】\n");
                for (Turn t : window) {
                    sb.append(t.render()).append('\n');
                }
            }
            return sb.toString();
        }
    }

    /**
     * 记忆参数。
     *
     * <p>{@code windowTokenBudget} 与 {@code summaryTokenBudget} 是两块<b>独立的预留额度</b>，
     * 两者之和不得超过 {@code totalPromptBudget}；剩下的部分才是第三级召回能用的余量。
     * 这个约束在构造时就校验，是为了让"快照总 token 数不超过总预算"成为结构性保证，
     * 而不是靠运行期小心翼翼地判断。
     *
     * @param windowTokenBudget   L1 窗口的 token 预留额度
     * @param summarizeAfterTokens 待折叠轮次累计到多少 token 就压进摘要
     * @param maxArchiveTurns     L3 归档最多保留多少轮
     * @param recallTopK          每轮最多召回几条归档
     * @param summaryTokenBudget  L2 摘要的 token 预留额度（超出会被头尾保留式截断）
     * @param totalPromptBudget   三部分合计的 token 上限
     */
    public record Options(int windowTokenBudget,
                          int summarizeAfterTokens,
                          int maxArchiveTurns,
                          int recallTopK,
                          int summaryTokenBudget,
                          int totalPromptBudget) {

        public Options {
            if (windowTokenBudget <= 0 || summarizeAfterTokens <= 0 || maxArchiveTurns <= 0) {
                throw new IllegalArgumentException("预算与上限必须为正");
            }
            if (recallTopK < 0 || summaryTokenBudget <= 0 || totalPromptBudget <= 0) {
                throw new IllegalArgumentException("预算与上限必须为正");
            }
            if (summaryTokenBudget + windowTokenBudget > totalPromptBudget) {
                throw new IllegalArgumentException(
                        "窗口预留 + 摘要预留不得超过总预算，否则必然有一级被饿死: window="
                                + windowTokenBudget + ", summary=" + summaryTokenBudget
                                + ", total=" + totalPromptBudget);
            }
        }

        public static Options defaults() {
            return new Options(2_000, 800, 200, 3, 400, 3_000);
        }
    }
}
