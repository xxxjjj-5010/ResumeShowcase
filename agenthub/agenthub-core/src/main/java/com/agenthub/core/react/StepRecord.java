package com.agenthub.core.react;

import com.agenthub.core.tool.ToolDescriptor;

/**
 * 一步工具调用的执行记录。
 *
 * <p>这是 Agent 运行时的"黑匣子"。一次对话可能调用七八次工具，
 * 用户侧只看到一句回答，出问题时能拿到的就只有这份记录 ——
 * 所以它必须带上 thought（模型的意图）、实际选中的 toolName（可能和模型想的不一样，
 * 因为发生了降级）、以及失败原因。
 *
 * @param round               第几轮模型推理（1-based），一轮里可以有多个工具调用
 * @param thought             该轮模型的推理，便于还原它的判断链条
 * @param capability          模型请求的能力
 * @param toolName            实际执行的实现名；{@code null} 表示全部降级失败、没有实现被成功执行
 * @param source              实际执行者的来源（LOCAL / MCP）；{@code null} 表示没有实现被成功执行。
 *                            刻意做成显式字段而不是从 toolName 的前缀推断：
 *                            "名字里带 mcp__ 就是跨进程"是一条靠约定的隐式规则，
 *                            一旦命名规则变了，日志里的来源就会静默变成错的
 * @param argsJson            实际传入的参数 JSON
 * @param observation         回填给模型的观察结果；失败时是错误信息
 * @param failure             失败原因描述；{@code null} 表示成功
 * @param degraded            是否发生了降级（用了非首选实现）
 * @param observationTruncated 观察结果是否被截断（工具返回过长）
 * @param latencyMillis       本次调用耗时
 * @param repeatDetected      是否因"重复调用同一能力同一参数"被拦下而未执行
 */
public record StepRecord(int round,
                         String thought,
                         String capability,
                         String toolName,
                         ToolDescriptor.ToolSource source,
                         String argsJson,
                         String observation,
                         String failure,
                         boolean degraded,
                         boolean observationTruncated,
                         long latencyMillis,
                         boolean repeatDetected) {

    /** 是否成功拿到工具输出。 */
    public boolean succeeded() {
        return failure == null && !repeatDetected;
    }

    /**
     * 渲染成回填给模型的一行记录。
     *
     * <p>失败也要回填，而且要说清"失败"这个事实 —— 否则模型会把
     * 一段错误信息当成事实依据，在下一轮基于它继续推理。
     */
    public String render() {
        StringBuilder sb = new StringBuilder();
        sb.append("[第 ").append(round).append("轮] ");
        if (thought != null && !thought.isBlank()) {
            sb.append("思考: ").append(thought).append('\n');
        }
        sb.append("动作: ").append(capability).append(' ').append(argsJson).append('\n');
        sb.append("观察: ").append(observation == null ? "(空)" : observation);
        if (observationTruncated) {
            sb.append("\n(注: 观察结果过长已截断)");
        }
        if (failure != null) {
            sb.append("\n(注: 该工具调用失败，请换一种方式或改用其他工具)");
        }
        if (degraded) {
            sb.append("\n(注: 首选工具不可用，已自动降级到备用实现，结果可信度可能下降)");
        }
        return sb.toString();
    }
}
