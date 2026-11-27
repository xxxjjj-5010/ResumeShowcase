package com.agenthub.app.chat;

import com.agenthub.core.react.AgentRun;
import com.agenthub.core.react.StepRecord;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 把 ReAct 的进度回调转成 SSE 事件推给前端。
 *
 * <h2>为什么要"边推理边推"</h2>
 * 一次多步任务可能跑十几秒。如果只推最终答案，前端那十几秒里唯一的变化就是一个转圈图标，
 * 用户分不清"在思考"和"已经卡死"。把
 * <b>第几轮 → 模型在想什么 → 调了哪个能力 → 拿回了什么</b> 逐步推出去之后：
 * 用户能看见它在查什么（可信度上升），能在它跑偏时提前关掉（而不是白等一分钟），
 * 出问题时前端手里直接有完整的执行轨迹（不用再去翻服务端日志）。
 *
 * <h2>三条自我约束</h2>
 * <ol>
 *   <li><b>绝不抛异常出去。</b> 客户端断开时 {@code send} 会抛 {@code IOException}。
 *       这个异常若是往上冒，就会从"推送通道坏了"升级成"推理失败"。所以这里自己兜住，
 *       并置位 {@code clientGone} 后续不再尝试发送。</li>
 *   <li><b>观察结果要截断再推。</b> 工具返回可能很长，原样推进浏览器既浪费带宽，
 *       也让进度流变成一条"能读到完整文档"的旁路。这里限制在 600 字。</li>
 *   <li><b>失败也推。</b> 工具失败、被降级、被拒权都要推 —— 这些恰恰是用户最需要看到的，
 *       藏起来只会让"答得不对"变成"不知道为什么不对"。</li>
 * </ol>
 */
public class SseProgressListener implements com.agenthub.core.react.ProgressListener {

    /** 单条观察结果推给前端的字符上限。 */
    private static final int OBSERVATION_PREVIEW_CHARS = 600;

    private final SseEmitter emitter;
    private final AtomicBoolean clientGone = new AtomicBoolean(false);

    public SseProgressListener(SseEmitter emitter) {
        this.emitter = emitter;
    }

    @Override
    public void onRoundStart(int round) {
        send("round", Map.of("round", round));
    }

    @Override
    public void onStep(StepRecord step) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("round", step.round());
        payload.put("thought", step.thought());
        payload.put("capability", step.capability());
        payload.put("toolName", step.toolName());
        payload.put("args", step.argsJson());
        payload.put("succeeded", step.succeeded());
        payload.put("degraded", step.degraded());
        payload.put("repeatDetected", step.repeatDetected());
        payload.put("observationTruncated", step.observationTruncated());
        payload.put("latencyMillis", step.latencyMillis());
        payload.put("failure", step.failure());
        payload.put("observation", preview(step.observation()));
        send("step", payload);
    }

    @Override
    public void onFinish(AgentRun run) {
        // 这里只推"循环结束了"这件事本身，完整答案由控制器的 done 事件统一推，
        // 避免同一个答案在两条事件里各推一遍
        send("finish", Map.of("reason", String.valueOf(run.reason()), "rounds", run.rounds()));
    }

    /** 客户端是否已经断开。控制器据此决定还要不要尝试收尾事件。 */
    public boolean clientGone() {
        return clientGone.get();
    }

    /**
     * 发一个事件。
     *
     * @return 是否发送成功
     */
    public boolean send(String eventName, Object payload) {
        if (clientGone.get()) {
            return false;
        }
        try {
            emitter.send(SseEmitter.event().name(eventName).data(payload));
            return true;
        } catch (IOException | IllegalStateException e) {
            // 断开或 emitter 已结束：记住这个事实，后续静默跳过，绝不上抛
            clientGone.set(true);
            return false;
        }
    }

    private static String preview(String observation) {
        if (observation == null) {
            return null;
        }
        return observation.length() <= OBSERVATION_PREVIEW_CHARS
                ? observation
                : observation.substring(0, OBSERVATION_PREVIEW_CHARS) + "…(已截断)";
    }
}
