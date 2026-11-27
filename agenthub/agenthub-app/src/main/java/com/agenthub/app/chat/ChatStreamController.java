package com.agenthub.app.chat;

import com.agenthub.app.quota.ChatQuotaGate;
import com.agenthub.app.tenant.TenantContext;
import com.agenthub.common.api.R;
import com.agenthub.common.exception.AgentException;
import com.agenthub.core.react.AgentRequest;
import com.agenthub.core.react.AgentRun;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 对话接入层。
 *
 * <h2>线程模型：这是整个工程最需要说清的一处</h2>
 * SSE 是长连接，一次对话可能持续几十秒。如果推理直接在 Tomcat 工作线程上跑，
 * 那个线程就被占住一整个对话周期 —— 默认 200 个线程，也就是最多 200 个并发对话，
 * 而且这些线程 99% 的时间在等模型返回，纯属浪费。
 *
 * <p>这里的做法是：请求线程只做三件事 —— 建 {@link SseEmitter}、
 * 起一个虚拟线程、把 emitter 返回给容器。之后所有推理都跑在虚拟线程上，
 * Tomcat 线程立刻回到池子里接下一个请求。虚拟线程的栈只有几百字节且由 JVM 托管，
 * 所以"每个对话一个线程"这件事在这里才敢做 —— 换成平台线程，
 * 几千并发对话对应的就是几千个 1MB 栈，直接 OOM。
 *
 * <h2>租户上下文显式设置 + finally 清理</h2>
 * {@code TenantContext.set} 必须在虚拟线程<b>内部</b>执行。
 * 如果在请求线程设置再起虚拟线程，工具执行线程拿到的是 {@code null}（见
 * {@code TenantContext} 里的说明）。而 {@code clear()} 放在 {@code finally}
 * 是为了不让上下文泄漏到线程复用场景。
 */
@RestController
@RequestMapping("/api/chat")
public class ChatStreamController {

    /** SSE 超时。必须大于 ReAct 的 deadline，否则会出现"循环还在跑但连接已被容器关掉"。 */
    private static final long SSE_TIMEOUT_MILLIS = 120_000L;

    private final ChatFacade facade;
    private final ChatQuotaGate quotaGate;

    public ChatStreamController(ChatFacade facade, ChatQuotaGate quotaGate) {
        this.facade = facade;
        this.quotaGate = quotaGate;
    }

    /**
     * 流式对话（POST）。推荐的正式入口。
     *
     * <p>事件序列：{@code round} → {@code step}(可能多个) → … → {@code finish} → {@code done}；
     * 出错时推 {@code error}。
     */
    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@Valid @RequestBody ChatRequest request, HttpServletRequest httpRequest) {
        return start(request, traceIdOf(httpRequest));
    }

    /**
     * 流式对话（GET）。
     *
     * <p>专门留这个入口是因为浏览器的 {@code EventSource} 只能发 GET ——
     * 想用一行 URL 直接验证链路时，没有它就只能靠 curl。
     */
    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamByGet(@RequestParam String tenantId,
                                  @RequestParam String question,
                                  @RequestParam(required = false) String sessionId,
                                  @RequestParam(required = false) String userId,
                                  HttpServletRequest httpRequest) {
        return start(new ChatRequest(tenantId, sessionId, userId, question), traceIdOf(httpRequest));
    }

    /** 非流式对话。给批处理、脚本或不需要过程的客户端用。 */
    @PostMapping("/ask")
    public R<Map<String, Object>> ask(@Valid @RequestBody ChatRequest request) {
        String sessionId = resolveSessionId(request.sessionId());
        AgentRequest agentRequest = toAgentRequest(request, sessionId);
        ChatFacade.Outcome outcome;
        TenantContext.set(request.tenantId());
        try {
            // 这个入口可以做"真正的 429"：它没有 produces=text/event-stream 的约束，
            // 所以 AgentException 能被 GlobalExceptionHandler 正常写成 JSON 响应。
            // 流式入口做不到这一点，原因见 start() 里的说明。
            quotaGate.enforce(agentRequest);
            outcome = facade.run(agentRequest, null);
            // 缓存命中仍然记账：用户拿到的是一个完整答案，而配额记的是"用量"，
            // 不是"我们的成本"。真要按成本记，应当在 TokenQuota 里加一档折扣系数，
            // 而不是在这里少记一笔 —— 少记会让"这个租户用了多少"这个数字失真。
            quotaGate.recordUsage(agentRequest, outcome.run().answer());
        } finally {
            TenantContext.clear();
        }
        return R.ok(toPayload(outcome, null));
    }

    // ------------------------------------------------------------------

    private SseEmitter start(ChatRequest request, String traceId) {
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MILLIS);
        SseProgressListener listener = new SseProgressListener(emitter);
        String sessionId = resolveSessionId(request.sessionId());

        Thread.ofVirtual().name("chat-" + sessionId).start(() -> {
            TenantContext.set(request.tenantId());
            try {
                AgentRequest agentRequest = toAgentRequest(request, sessionId);

                // 限流与配额校验为什么放在虚拟线程里，而不是在返回 emitter 之前：
                // 本方法的 produces 是 text/event-stream，一旦在方法体内抛异常，
                // Spring 会把响应内容类型限制在 text/event-stream 上，
                // 于是 @ExceptionHandler 想写 JSON 时会撞上"没有可用的转换器"，
                // 429 被降级成 406 —— 一个比原始错误更难理解的结果。
                // 放进线程后，错误走既有的 error 事件通道，与 A0401/A0403 的处理方式一致。
                quotaGate.enforce(agentRequest);

                ChatFacade.Outcome outcome = facade.run(agentRequest, listener);
                quotaGate.recordUsage(agentRequest, outcome.run().answer());
                if (!listener.clientGone()) {
                    listener.send("done", toPayload(outcome, traceId));
                    emitter.complete();
                }
            } catch (Exception e) {
                // 走到这里主要有两类：编排层之外的意外（例如序列化失败），
                // 以及编排层<b>刻意上抛</b>的调用方责任失败（A 段错误码：未登录/越权/参数非法）。
                // 两者都要把原因推给前端：连接挂在那里没有任何信息量。
                //
                // code 必须带上。前端要靠它区分"跳登录页"和"提示稍后重试"——
                // 只给一句 message，前端就只能把所有失败都渲染成同一个弹窗。
                //
                // 收尾用 complete() 而不是 completeWithError()：错误原因已经通过
                // error 事件交给了客户端，再用 completeWithError 会触发一次异步错误派发，
                // 让框架去处理一个"已经通知过"的错误，只会多出一堆无意义的告警日志。
                if (!listener.clientGone()) {
                    Map<String, Object> error = new LinkedHashMap<>();
                    error.put("message", String.valueOf(e.getMessage()));
                    error.put("type", e.getClass().getSimpleName());
                    error.put("traceId", String.valueOf(traceId));
                    if (e instanceof AgentException ae) {
                        error.put("code", ae.getCode());
                        error.put("callerFault", ae.isCallerFault());
                    }
                    listener.send("error", error);
                }
                emitter.complete();
            } finally {
                TenantContext.clear();
            }
        });
        return emitter;
    }

    private static AgentRequest toAgentRequest(ChatRequest request, String sessionId) {
        return new AgentRequest(sessionId, request.tenantId(), request.userId(), request.question());
    }

    private static Map<String, Object> toPayload(ChatFacade.Outcome outcome, String traceId) {
        AgentRun run = outcome.run();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("sessionId", run.sessionId());
        payload.put("answer", run.answer());
        payload.put("reason", String.valueOf(run.reason()));
        payload.put("rounds", run.rounds());
        payload.put("steps", run.steps().size());
        payload.put("observationTruncated", run.truncated());
        payload.put("elapsedMillis", run.elapsedMillis());
        // 缓存命中必须让前端知道：命中时的 rounds/steps 都是 0 和空，
        // 若不带这个标记，前端只能把它渲染成"一条没有任何推理过程的答案"——
        // 看起来像 bug，而实际是唯一想省掉开销的那条路径。
        payload.put("cacheHit", outcome.cacheHit());
        payload.put("cacheSimilarity", outcome.cacheHit()
                ? Math.round(outcome.similarity() * 10_000d) / 10_000d
                : 0d);
        payload.put("traceId", traceId);
        return payload;
    }

    private static String resolveSessionId(String sessionId) {
        return (sessionId == null || sessionId.isBlank())
                ? "anon-" + UUID.randomUUID()
                : sessionId;
    }

    private static String traceIdOf(HttpServletRequest request) {
        String header = request.getHeader("X-Trace-Id");
        return (header == null || header.isBlank()) ? UUID.randomUUID().toString() : header;
    }
}
