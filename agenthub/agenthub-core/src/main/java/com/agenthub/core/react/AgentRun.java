package com.agenthub.core.react;

import java.util.List;

/**
 * 一次 Agent 运行的完整结果。
 *
 * <p>刻意<b>不把"失败"做成抛异常</b>（模型调用失败除外，那个会在途中断掉）：
 * Agent 跑了 5 步、调了 3 个工具之后模型挂了，这中间的工具调用是有价值的 ——
 * 上层可能想用它们拼一个降级回答，或者带着这份"已经做到哪一步"的上下文重试。
 * 把这些信息塞进异常对象里，最后一定会演变成"从异常的 message 里正则抠数据"。
 *
 * @param sessionId 会话 ID
 * @param tenantId  租户 ID
 * @param answer    最终答案；{@code null} 表示没有产出答案（见 {@link #reason()})
 * @param steps     全部工具调用记录，按发生顺序
 * @param rounds    实际发生的模型推理轮数
 * @param reason    终止原因
 * @param truncated 运行中是否发生过观察结果截断
 * @param elapsedMillis 总耗时
 */
public record AgentRun(String sessionId,
                       String tenantId,
                       String answer,
                       List<StepRecord> steps,
                       int rounds,
                       TerminationReason reason,
                       boolean truncated,
                       long elapsedMillis) {

    public AgentRun {
        steps = steps == null ? List.of() : List.copyOf(steps);
    }

    /** 是否拿到了可用的答案。 */
    public boolean succeeded() {
        return answer != null && !answer.isBlank();
    }

    /** 实际执行的工具调用次数（不含被重复检测拦下的）。 */
    public int toolCallCount() {
        int n = 0;
        for (StepRecord s : steps) {
            if (!s.repeatDetected()) {
                n++;
            }
        }
        return n;
    }

    /** 降级次数。这个数长期偏高说明某些工具实现不稳定。 */
    public int degradedCount() {
        int n = 0;
        for (StepRecord s : steps) {
            if (s.degraded()) {
                n++;
            }
        }
        return n;
    }

    /**
     * 终止原因。
     *
     * <p>把"为什么停下"做成枚举而不是布尔值，是因为这几种情况对上游意味着完全不同的动作：
     * {@code MAX_ROUNDS} 要调大上限，{@code LOOP_DETECTED} 要改 prompt 或工具描述，
     * {@code MODEL_ERROR} 要重试，{@code FINAL_ANSWER} 才是正常结束。
     */
    public enum TerminationReason {

        /** 模型给出了最终答案 —— 唯一的正常终止。 */
        FINAL_ANSWER,

        /** 模型既没给答案也没给动作（只输出了一段思考）。thought 会被作为兜底答案。 */
        MODEL_STALLED,

        /** 达到模型推理轮数上限。 */
        MAX_ROUNDS,

        /** 达到工具调用总次数上限。 */
        MAX_TOOL_CALLS,

        /** 超过整轮耗时预算。 */
        DEADLINE,

        /** 检测到模型在同一能力同一参数上反复调用，主动熔断。 */
        LOOP_DETECTED,

        /** 模型调用本身失败（超时、限流、返回不可解析）。 */
        MODEL_ERROR
    }
}
