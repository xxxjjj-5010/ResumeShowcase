package com.agenthub.core.memory;

import java.util.List;

/**
 * Token 估算器。
 *
 * <h2>为什么不直接调 tiktoken</h2>
 * 精确计数需要把分词器完整加载进来（几十 MB），而且<b>不同模型的分词器不一样</b>：
 * 同一段中文在 GPT 系与国内模型上能差 30% 以上。既然没有一个跨模型都准确的值，
 * 那么"用哪个分词器"这个问题的收益就很低 —— 记忆管理关心的是"大概还剩多少余量"，
 * 而不是"精确到第 8732 个 token 被截断"。
 *
 * <p>所以这里用启发式估算，规则简单但方向正确：
 * <ul>
 *   <li>CJK 字符（含中文标点）：1 字符 ≈ 1 token；</li>
 *   <li>其余字符（ASCII/拉丁）：4 字符 ≈ 1 token，向上取整；</li>
 * </ul>
 * 在中文对话场景下误差通常在 ±15% 以内，足以支撑预算裁剪；
 * 真要精确，把这个接口换成 tiktoken 实现即可，调用方一行都不用改。
 *
 * <p>另外刻意<b>偏保守</b>（宁可高估）：高估只会让上下文留一点余量，
 * 低估则会在拼接历史时把模型的输出窗口挤爆，直接导致请求 400。
 */
@FunctionalInterface
public interface TokenEstimator {

    /** 估算一段文本的 token 数。 */
    int estimate(String text);

    /**
     * 默认估算器（CJK 1 字 ≈ 1 token，拉丁 4 字符 ≈ 1 token）。
     *
     * <p>实现按"连续 Latin 段累计后统一取整"统计，而不是逐字符除以 4 ——
     * 后者会把 {@code "ok"} 这种 2 字符的词算成 1 token，
     * 十几个短词累积下来就会明显高估整段文本。
     */
    static TokenEstimator defaults() {
        return new TokenEstimator() {

            @Override
            public int estimate(String text) {
                if (text == null || text.isEmpty()) {
                    return 0;
                }
                int tokens = 0;
                int latinRun = 0;
                for (int i = 0; i < text.length(); i++) {
                    char c = text.charAt(i);
                    if (isCjk(c)) {
                        tokens += 1;
                        tokens += ceilDiv4(latinRun);
                        latinRun = 0;
                    } else {
                        latinRun++;
                    }
                }
                tokens += ceilDiv4(latinRun);
                return tokens;
            }

            private int ceilDiv4(int latinRun) {
                return (latinRun + 3) / 4;
            }
        };
    }

    /** 估算一组轮次的合计 token。 */
    static int estimateAll(List<Turn> turns, TokenEstimator estimator) {
        if (turns == null || turns.isEmpty()) {
            return 0;
        }
        int sum = 0;
        for (Turn t : turns) {
            sum += t.tokens();
        }
        return sum;
    }

    /**
     * 是否按 CJK 计（1 字符 1 token）。
     *
     * <p>区间来源：
     * <ul>
     *   <li>{@code 0x2E80-0x9FFF}：CJK 部首扩展、假名、注音、CJK 统一汉字；</li>
     *   <li>{@code 0x3000-0x303F}：CJK 标点（、。「」等）；</li>
     *   <li>{@code 0xFF00-0xFFEF}：全角字符与全角标点。</li>
     * </ul>
     */
    static boolean isCjk(char c) {
        return (c >= 0x2E80 && c <= 0x9FFF)
                || (c >= 0x3000 && c <= 0x303F)
                || (c >= 0xF900 && c <= 0xFAFF)
                || (c >= 0xFF00 && c <= 0xFFEF);
    }
}
