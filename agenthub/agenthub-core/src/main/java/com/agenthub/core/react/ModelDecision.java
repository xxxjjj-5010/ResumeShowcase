package com.agenthub.core.react;

import java.util.List;

/**
 * 模型在一步推理中的产出 —— ReAct 里的 {@code Thought + Action}。
 *
 * <h2>为什么要求模型同时给出 thought 和 action</h2>
 * 只产出 action 的模型（纯 function calling）在多步任务里很容易"闷头乱调工具"，
 * 而且线上出问题时你完全看不出它的判断依据。把 thought 显式留在协议里有两个好处：
 * <ol>
 *   <li>它会被写回下一步的上下文，等价于让模型"把自己的思路写下来再继续"，
 *       多步任务的稳定性明显更好；</li>
 *   <li>排查问题时能看到「它以为自己在干什么」，而不只是「它调了什么工具」。</li>
 * </ol>
 *
 * <h2>终止条件用"有没有 finalAnswer"判断，而不是"有没有 toolCalls"</h2>
 * 两者都不给是常见的模型异常（只输出了一段思考然后停了）。把它当成
 * "没有 action" 会让循环空转；当成"这就是答案"又会给出半成品。
 * 所以 {@link ReActOrchestrator} 把它单独识别为
 * {@link AgentRun.TerminationReason#MODEL_STALLED} 并把 thought 作为兜底答案返回。
 *
 * @param thought      推理过程，可为空
 * @param toolCalls    本步要执行的动作，可以为空（空表示不调工具）
 * @param finalAnswer  最终答案；非空即代表本轮任务结束，剩余 toolCalls 会被忽略
 */
public record ModelDecision(String thought, List<ToolCall> toolCalls, String finalAnswer) {

    public ModelDecision {
        toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
    }

    /** 便捷构造：只要最终答案。 */
    public static ModelDecision answer(String thought, String finalAnswer) {
        return new ModelDecision(thought, List.of(), finalAnswer);
    }

    /** 便捷构造：只要一个动作。 */
    public static ModelDecision act(String thought, ToolCall call) {
        return new ModelDecision(thought, List.of(call), null);
    }

    /** 是否给出了最终答案。 */
    public boolean hasAnswer() {
        return finalAnswer != null && !finalAnswer.isBlank();
    }

    /** 是否给出了工具动作。 */
    public boolean hasAction() {
        return !toolCalls.isEmpty();
    }

    /**
     * 一个工具调用。
     *
     * <p>注意这里填的是 <b>capability（能力）</b>而不是工具名 ——
     * 模型说"我要联网搜一下"，由 {@code ToolInvoker} 决定用哪个实现、要不要降级。
     * 让模型直接选实现名会把"哪个实现现在可用"这件事泄漏进 prompt，
     * 而这个信息每时每刻都在变。
     *
     * @param capability 能力标识，例如 {@code web.search}
     * @param argsJson   参数 JSON。用字符串而不是 {@code Map} 是为了在编排层
     *                   <b>完全不解析它</b> —— 校验交给工具自己的 schema，编排层不做二次转译。
     * @param reason     为什么调它。写回上下文能让后续步骤的判断更有据可依
     */
    public record ToolCall(String capability, String argsJson, String reason) {

        public ToolCall {
            if (capability == null || capability.isBlank()) {
                throw new IllegalArgumentException("capability must not be blank");
            }
            if (argsJson == null) {
                argsJson = "{}";
            }
        }

        /**
         * 用于重复调用检测的指纹。
         *
         * <p>参数里的空白差异不影响指纹 —— 模型经常把同一组参数
         * 写成 {@code {"a": 1}} 和 <code>{"a":1}</code> 两种样子，
         * 不归一化的话重复调用检测会直接失效。
         */
        public String fingerprint() {
            return capability + "|" + argsJson.replaceAll("\\s+", "");
        }
    }
}
