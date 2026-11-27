package com.agenthub.core.memory;

import java.util.List;

/**
 * 滚动摘要器 —— 把"已经离开窗口的旧轮次"压缩成一段持续累积的摘要。
 *
 * <h2>为什么摘要是"滚动累加"而不是"每次重算"</h2>
 * 会话到第 50 轮时，前 40 轮已经被摘要过了。如果不把 {@code previousSummary} 传进来，
 * 每一轮都要把 40 轮原文重新过一遍模型 —— 这不仅是重复计费，
 * 还会让摘要内容随每次调用的采样差异而漂移：同一个会话刷两次，历史摘要不一样。
 * 传 {@code previousSummary} 进来，模型只需要做"旧摘要 + 新轮次 → 新摘要"的增量合并，
 * 成本恒定，结果也稳定得多。
 *
 * <p>做成接口是为了让核心逻辑不依赖具体模型：生产环境接 LLM，
 * 单测里接一个确定性的假实现，就能把"什么时候触发摘要、摘要失败怎么办"这些
 * 真正容易出错的编排逻辑独立验证。
 */
@FunctionalInterface
public interface Summarizer {

    /**
     * 生成新的摘要。
     *
     * @param previousSummary 此前的摘要，首次调用为 {@code null}
     * @param turnsToFold     本次要折叠进去的轮次（按时间正序），非空
     * @return 新摘要。返回 {@code null} 或空白视为失败，调用方会保留原摘要与待折叠轮次
     */
    String summarize(String previousSummary, List<Turn> turnsToFold);
}
