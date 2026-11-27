package com.agenthub.core.memory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 归档轮次的召回器 —— 会话记忆的第三级。
 *
 * <h2>为什么摘要之外还需要这一级</h2>
 * 摘要必然丢细节。用户在 30 轮前说过"我们的订单号是 22 位纯数字"，
 * 这个信息在摘要里很可能被压成"讨论过订单编号规则"。等到第 40 轮用户问
 * "订单号几位"，纯靠摘要就答不出来 —— 模型会开始瞎编。
 *
 * <p>所以已经离开窗口的轮次<b>原文保留</b>在一个有界的归档区里，
 * 每轮按当前问题去召回最相关的几条塞回上下文。注意它是"按需召回"而不是"常驻"：
 * 归档可能有几百条，全塞回去等于预算爆炸，也就不可能有长会话。
 *
 * <h2>为什么默认实现是关键词重叠而不是向量检索</h2>
 * 真实的第三级应该走向量召回（把每轮消息也做 embedding）。但那需要向量库，
 * 而这一级本身是纯逻辑编排 —— 用什么方式算相关度，不该影响"归档怎么进、怎么出、
 * 超量怎么淘汰"这套策略。所以召回抽成接口，默认给一个确定性的关键词实现，
 * 生产环境换成向量实现即可，{@link ConversationMemory} 一行都不用改。
 */
@FunctionalInterface
public interface Recaller {

    /**
     * 从归档中挑出与当前问题最相关的轮次。
     *
     * @param question 当前用户问题
     * @param archived 归档轮次（按时间正序）
     * @param topK     最多返回几条；{@code <=0} 表示不召回
     * @return 命中的轮次，按相关度降序；无命中返回空列表
     */
    List<Turn> recall(String question, List<Turn> archived, int topK);

    /**
     * 默认召回器：中文按字、拉丁按词做重叠打分。
     *
     * <p>打分公式 {@code overlap / sqrt(querySize)}：分母用平方根而不是 query 词数，
     * 是为了避免"长问题天然占优" —— 用户问得越长，命中一个词就被稀释得越厉害，
     * 那长问题就永远召回不到东西。平方根是常见的折中。
     *
     * <p>排序是确定的：分数降序 → 时间降序（同样相关时优先近的）→ 内容字典序。
     * 最后那层字典序看着多余，但它是"同一个问题在两次调用里返回同一批结果"的保证。
     */
    static Recaller keywordOverlap() {
        return (question, archived, topK) -> {
            if (question == null || archived == null || archived.isEmpty() || topK <= 0) {
                return List.of();
            }
            Set<String> queryTerms = terms(question);
            if (queryTerms.isEmpty()) {
                return List.of();
            }
            double denominator = Math.sqrt(queryTerms.size());

            List<Scored> scored = new ArrayList<>();
            for (Turn turn : archived) {
                Set<String> turnTerms = terms(turn.content());
                int overlap = 0;
                for (String t : queryTerms) {
                    if (turnTerms.contains(t)) {
                        overlap++;
                    }
                }
                if (overlap > 0) {
                    scored.add(new Scored(turn, overlap / denominator));
                }
            }
            scored.sort(Comparator
                    .comparingDouble(Scored::score).reversed()
                    .thenComparing(s -> s.turn().atMillis(), Comparator.reverseOrder())
                    .thenComparing(s -> s.turn().content()));

            List<Turn> out = new ArrayList<>(Math.min(topK, scored.size()));
            for (int i = 0; i < scored.size() && out.size() < topK; i++) {
                out.add(scored.get(i).turn());
            }
            return List.copyOf(out);
        };
    }

    /**
     * 提取词项：CJK 字符逐个成词，拉丁/数字连续段整个成词（小写、长度 ≥ 2）。
     *
     * <p>中文不做分词是刻意的：分词需要词典（几百 KB 起步）且有歧义，
     * 而"按单字重叠"对短查询的召回已经够用 —— 召回阶段宁可多召回，
     * 后面还有 RRF 融合和精排去提精度。拉丁词滤掉长度 1 与停用词，
     * 否则 {@code "a"}、{@code "the"} 会把所有轮次都命中一遍。
     */
    private static Set<String> terms(String text) {
        Set<String> set = new LinkedHashSet<>();
        StringBuilder latin = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (TokenEstimator.isCjk(c)) {
                flush(latin, set);
                set.add(String.valueOf(c));
            } else if (Character.isLetterOrDigit(c)) {
                latin.append(Character.toLowerCase(c));
            } else {
                flush(latin, set);
            }
        }
        flush(latin, set);
        return set;
    }

    private static void flush(StringBuilder latin, Set<String> set) {
        if (latin.length() >= 2) {
            String word = latin.toString();
            if (!STOP_WORDS.contains(word)) {
                set.add(word);
            }
        }
        latin.setLength(0);
    }

    /** 极短的停用词表。只为挡住最高频、区分度为 0 的词，不追求覆盖。 */
    Set<String> STOP_WORDS = Set.of(
            "the", "and", "for", "are", "was", "with", "that", "this", "you", "your",
            "what", "how", "why", "when", "where", "which", "can", "could", "would",
            "please", "from", "have", "has", "does", "did", "not", "but", "all", "any");

    /** 内部打分载体。 */
    record Scored(Turn turn, double score) {
    }
}
