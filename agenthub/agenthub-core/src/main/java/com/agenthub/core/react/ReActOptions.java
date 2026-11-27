package com.agenthub.core.react;

/**
 * ReAct 循环的运行参数。
 *
 * <h2>为什么这几项必须是硬上限，而不能靠 prompt 约束</h2>
 * 提示词只能"建议"模型少调工具。真实线上一定会遇到模型陷在循环里出不来
 * （典型：某个工具一直返回空结果，它就换个参数一直试）。没有硬上限的话，
 * 这类请求会一路烧完 token 配额并占住连接，而且是<b>并发地</b>烧 ——
 * 几十个用户各发起一个卡死的会话，配额在几分钟内就见底。
 *
 * <p>所以这里每一个参数都对应一种必须被硬件级（代码级）拦住的情况：
 * <table border="1">
 *   <tr><th>参数</th><th>拦住的情况</th></tr>
 *   <tr><td>{@code maxRounds}</td><td>模型反复"想一想、调一调"却不给答案</td></tr>
 *   <tr><td>{@code maxToolCalls}</td><td>一轮里并发提一堆工具调用，把下游打穿</td></tr>
 *   <tr><td>{@code maxRepeats}</td><td>同一能力同一参数反复调用（拿不到新信息）</td></tr>
 *   <tr><td>{@code deadlineMillis}</td><td>下游工具整体变慢，单轮累加超过用户能等的时长</td></tr>
 *   <tr><td>{@code maxObservationChars}</td><td>某个工具返回超长文本，挤爆上下文</td></tr>
 * </table>
 *
 * @param maxRounds          模型推理轮数上限
 * @param maxToolCalls       整轮运行的工具调用总次数上限（失败调用也计入）
 * @param maxRepeats         允许的"重复调用"次数，超过即熔断
 * @param deadlineMillis     整轮运行的耗时上限
 * @param maxObservationChars 单条观察结果保留的最大字符数，超出则头尾保留式截断
 */
public record ReActOptions(int maxRounds,
                           int maxToolCalls,
                           int maxRepeats,
                           long deadlineMillis,
                           int maxObservationChars) {

    public ReActOptions {
        if (maxRounds <= 0) {
            throw new IllegalArgumentException("maxRounds must be positive");
        }
        if (maxToolCalls <= 0) {
            throw new IllegalArgumentException("maxToolCalls must be positive");
        }
        if (maxRepeats < 0) {
            throw new IllegalArgumentException("maxRepeats must not be negative");
        }
        if (deadlineMillis <= 0) {
            throw new IllegalArgumentException("deadlineMillis must be positive");
        }
        if (maxObservationChars <= 0) {
            throw new IllegalArgumentException("maxObservationChars must be positive");
        }
    }

    /**
     * 默认参数。取值的依据：
     * <ul>
     *   <li>{@code maxRounds=6}：企业问答类任务实测 2~4 轮足够，留到 6 轮属于给复杂查询的余量；</li>
     *   <li>{@code maxToolCalls=12}：配合 6 轮，意味着平均每轮 2 个工具，符合"知识库检索 + 一个业务查询"的常见组合；</li>
     *   <li>{@code deadlineMillis=60_000}：用户对同步问答的耐心上限大致在这个量级；</li>
     *   <li>{@code maxObservationChars=4_000}：约 2~3k token，单条观察不该比整个检索上下文还大。</li>
     * </ul>
     */
    public static ReActOptions defaults() {
        return new ReActOptions(6, 12, 2, 60_000L, 4_000);
    }
}
