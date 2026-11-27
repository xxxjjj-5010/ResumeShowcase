package com.agenthub.app.memory;

import com.agenthub.core.memory.Summarizer;
import com.agenthub.core.memory.Turn;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 抽取式摘要器 —— 真实 LLM 摘要的<b>离线替身</b>。
 *
 * <h2>它替的是什么，以及替不了什么</h2>
 * 生产上这个位置应该是一次模型调用："把旧摘要和这几轮对话合并成一段新摘要"。
 * 那样做能真正压缩信息（"用户先问了年假，又问出差住宿，还确认了合同双签"），
 * 但必然带上 Key、网络、按量计费三件事，于是"想验证记忆在第几轮开始失忆"
 * 这件事就变成了"先配 Key 再为一堆重复请求付钱"。
 *
 * <p>所以这里做一件事：<b>抽取而不改写</b> —— 每轮取首句（首句通常就是结论句），
 * 加上此前摘要，按上限裁掉最旧的部分。它不能把三轮内容合并成一句，
 * 因此压缩率低于真模型；但在"预算控制、失败重试、折叠时机"这些
 * <b>真正容易出错的编排逻辑</b>上，它与真模型完全等价 —— 那些逻辑正是这里要验证的东西。
 *
 * <h2>三条必须守住的约定</h2>
 * <ol>
 *   <li><b>绝不返回空白</b>。{@code ConversationMemory} 把空白视为摘要失败，
 *       会把待折叠轮次原样留着下轮重试 —— 一个"总是返回空"的摘要器
 *       会让待折叠队列无限增长，而表面上只是"记性变差"。</li>
 *   <li><b>确定性</b>。同一输入必须给出同一输出，否则"同样的会话跑两次结果不同"
 *       会变成无法排查的问题（真模型有采样随机性，所以它必须另行处理）。</li>
 *   <li><b>产出长度有上界</b>。摘要本身也占 prompt 预算，
 *       产出长度失控会让 {@code snapshot} 每次都要执行"头尾保留式截断"。</li>
 * </ol>
 *
 * <h2>预算怎么分：旧摘要与新一轮各留一份，不让它们抢</h2>
 * 沿用 {@code ConversationMemory.snapshot} 的同一套思路 —— 预先划额度，
 * 而不是"谁先来谁先占"。这里给此前摘要最多 2/5，其余给轮次；
 * 空间不足时被裁掉的是<b>最旧的那一轮</b>，而不是整段旧摘要，
 * 因为旧摘要里装着会话开头定下的那些关键约束（"我们用的是 PG"）。
 */
public final class ExtractiveSummarizer implements Summarizer {

    /** 轮次文本取到第几个字符（首句再长也不截到这句之外）。 */
    private static final int FIRST_SENTENCE_LIMIT = 80;

    /** 此前摘要可占的比例，其余留给轮次。 */
    private static final double PREVIOUS_SUMMARY_SHARE = 0.4d;

    /**
     * 产出上限的下界。
     *
     * <p>低于这个值时，摘要里连一个"【用户】"这样的角色标签加一个字都放不下，
     * 产出必然是垃圾。此时正确的做法是<b>在启动期报错</b>，而不是让它每次对话都
     * 静默摘要失败 —— 那会让 {@code ConversationMemory} 的待折叠队列无限增长，
     * 表现只是"助手记性越来越差"，而排查起来要从对话质量倒推回配置项。
     */
    private static final int MIN_CHARS = 8;

    private final int maxChars;

    public ExtractiveSummarizer(int maxChars) {
        if (maxChars < MIN_CHARS) {
            throw new IllegalArgumentException(
                    "maxChars 必须 ≥ " + MIN_CHARS + "（收到 " + maxChars + "）—— "
                            + "再小的话任何产出都是垃圾，应当在启动期就失败而不是每次对话都摘要失败");
        }
        this.maxChars = maxChars;
    }

    public int maxChars() {
        return maxChars;
    }

    @Override
    public String summarize(String previousSummary, List<Turn> turnsToFold) {
        if (turnsToFold == null || turnsToFold.isEmpty()) {
            // 调用方只在待折叠非空时才会调到这里。返回空 = 通知上层"这次没摘要成"，
            // 上层会保留待折叠轮次下轮重试 —— 比捏造一段没有内容的摘要诚实。
            return null;
        }

        int previousBudget = (int) (maxChars * PREVIOUS_SUMMARY_SHARE);
        int turnsBudget = maxChars - previousBudget;

        String previousPart = null;
        if (previousSummary != null && !previousSummary.isBlank()) {
            previousPart = truncate(squash(previousSummary), previousBudget);
        }

        List<String> lines = new ArrayList<>();
        for (Turn turn : turnsToFold) {
            lines.add("【" + turn.role().label() + "】" + firstSentence(turn.content()));
        }

        // 从最新往回装：越新的轮次越重要，空间不够时先保住它。
        List<String> chosen = new ArrayList<>();
        int used = 0;
        for (int i = lines.size() - 1; i >= 0; i--) {
            String line = lines.get(i);
            int cost = line.length() + 1;
            if (used + cost > turnsBudget) {
                if (!chosen.isEmpty()) {
                    break;
                }
                // 一句都装不下：把最新的一句裁进剩余额度。
                // 宁可给模型半句话，也好过让它以为这段时间什么都没发生。
                line = truncate(line, Math.max(1, turnsBudget - used - 1));
                cost = line.length() + 1;
            }
            chosen.add(line);
            used += cost;
            if (used >= turnsBudget) {
                break;
            }
        }
        Collections.reverse(chosen);

        StringBuilder sb = new StringBuilder();
        if (previousPart != null && !previousPart.isBlank()) {
            sb.append("【此前摘要】").append(previousPart);
        }
        for (String line : chosen) {
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(line);
        }
        if (sb.length() == 0) {
            // 走不到这里（turnsToFold 非空且每轮内容非空白），但留下这句是为了让
            // "绝不返回空白"这条约定即便在将来被改坏，也能被看成一次显式的失败，
            // 而不是一个静默的空摘要。
            return null;
        }
        return truncate(sb.toString(), maxChars);
    }

    /**
     * 取首句。
     *
     * <p>中英文都用同一套标点集合：句末标点（。！？；）与换行。
     * 不引分词器、不做语义判断 —— 这是离线替身，"挑出最能代表这轮内容的一句"
     * 本就需要模型，用规则假装做到只会引入不确定的行为。
     *
     * <p><b>顺序不能反</b>：先按原文找边界、再压平。{@link #squash} 会把换行也一并抹成空格，
     * 若先压平再找边界，"换行也是句末标点"这条规则就永远走不到 ——
     * 一行一句的列表（"第一行\n第二行"）会被整段当成一句话取回来。
     */
    static String firstSentence(String content) {
        if (content == null || content.isEmpty()) {
            return "";
        }
        int cut = content.length();
        for (int i = 0; i < content.length(); i++) {
            char c = content.charAt(i);
            if (c == '。' || c == '！' || c == '？' || c == '；' || c == ';' || c == '\n') {
                cut = i + 1;
                break;
            }
        }
        return truncate(squash(content.substring(0, cut)), FIRST_SENTENCE_LIMIT);
    }

    /** 把多行压成一行：摘要里保留换行会让"占用多少字符"难以估计。 */
    static String squash(String text) {
        return text == null ? "" : text.replaceAll("\\s+", " ").trim();
    }

    /** 按字符数截断，尾部加省略号。返回长度恒 ≤ limit。 */
    private static String truncate(String text, int limit) {
        if (limit <= 0) {
            return "";
        }
        if (text.length() <= limit) {
            return text;
        }
        if (limit == 1) {
            return "…";
        }
        return text.substring(0, limit - 1) + "…";
    }
}
