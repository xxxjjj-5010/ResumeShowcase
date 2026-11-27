package com.agenthub.core.react;

/**
 * ReAct 循环的进度回调。
 *
 * <h2>为什么必须有这一层</h2>
 * {@link ReActOrchestrator#run} 是同步的，跑完才返回 {@link AgentRun}。但对着一屏幕
 * 工具调用的用户来说，"等 20 秒再看结果"和"卡死了"是同一种体验 —— 一次 6 轮的
 * 多步任务里，如果只在最后把答案一次性吐出来，前端那个转圈图标就是唯一的反馈。
 *
 * <p>把进度以回调形式暴露出来后，Web 层就能把每一步的
 * <b>思考 → 动作 → 观察</b> 立刻推给前端。这不是装饰性的：Agent 的价值恰恰在于
 * "它查了什么、为什么这么查"，把过程露出来反而更容易让用户建立信任、
 * 也更容易在它走偏时及时打断。
 *
 * <h2>两条使用约束</h2>
 * <ol>
 *   <li>实现<b>必须</b>是非阻塞且不能抛异常（编排层会吞掉这里的异常，
 *       但抛异常意味着一次进度推送能把整轮推理搞乱，代价不对等）。</li>
 *   <li>{@link StepRecord#observation()} 可能包含完整的工具返回，
 *       推给前端前记得按权限裁剪 —— 进度流不该成为越权读数据的旁路。</li>
 * </ol>
 *
 * <p>所有方法都有默认空实现，使用方只覆写自己关心的那几个。
 */
public interface ProgressListener {

    /** 不做任何事的监听器。编排层的默认值，避免到处判 null。 */
    ProgressListener NOOP = new ProgressListener() {
    };

    /**
     * 新的一轮模型推理即将开始。
     *
     * @param round 轮次，1-based
     */
    default void onRoundStart(int round) {
    }

    /**
     * 一步工具调用有了结果（成功、失败、被拦截、被拒权都会回调）。
     *
     * <p>调用时机在观察结果写回上下文之后、下一轮模型推理之前。
     *
     * @param step 这一步的完整记录
     */
    default void onStep(StepRecord step) {
    }

    /**
     * 整个循环结束。
     *
     * <p>注意：正常结束与各种异常终止（死循环拦截、超轮数、模型报错）都会走到这里，
     * 具体原因要看 {@link AgentRun#reason()}。
     *
     * @param run 最终的运行结果
     */
    default void onFinish(AgentRun run) {
    }
}
