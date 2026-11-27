package com.agenthub.core.react;

/**
 * 模型客户端 —— ReAct 循环与具体模型供应商之间的唯一接缝。
 *
 * <p>刻意设计成"输入上下文、输出决策"的同步纯函数：
 * <ul>
 *   <li>编排层的全部复杂度（轮数上限、重复调用熔断、超时、观察截断、降级）都<b>不依赖模型</b>，
 *       所以换模型供应商只改这一个实现类；</li>
 *   <li>单测里换成一个脚本化的假实现，就能把上面那些边界条件一个个精确触发，
 *       不需要任何网络、不需要 mock 框架、结果完全可复现 ——
 *       这一点比"能连上真模型"重要得多，因为真模型的输出不可控，
 *       用真模型测边界条件等于碰运气。</li>
 * </ul>
 *
 * <p>实现方需要注意的约定：
 * <ol>
 *   <li><b>不要在这里吞异常</b>。抛出的异常会被编排层识别为
 *       {@link AgentRun.TerminationReason#MODEL_ERROR}；吞掉并返回 null
 *       会让上层无法区分"模型挂了"和"模型没有输出"。</li>
 *   <li><b>把 JSON 解析失败也当异常抛</b>。模型返回不可解析的 JSON 是常态，
 *       但正确的处理位置在编排层（可以重试一次），而不是在这里返回一个空决策 ——
 *       空决策会被误判成 {@code MODEL_STALLED}，掩盖真实原因。</li>
 * </ol>
 */
@FunctionalInterface
public interface AgentModelClient {

    /**
     * 让模型基于当前上下文给出下一步决策。
     *
     * @param context 本轮上下文
     * @return 模型决策，不应返回 {@code null}
     * @throws RuntimeException 模型不可用、超时或输出不可解析
     */
    ModelDecision decide(ModelContext context);
}
