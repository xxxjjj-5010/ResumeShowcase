package com.agenthub.core.react;

import com.agenthub.common.exception.AgentException;
import com.agenthub.core.tool.ToolDescriptor;
import com.agenthub.core.tool.ToolInvoker;
import com.agenthub.core.tool.ToolRegistry;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * ReAct 编排循环 —— Agent 的"驾驶舱"。
 *
 * <h2>ReAct 的骨架</h2>
 * <pre>
 *   循环 {
 *     ① 把 (工具清单 + 历史观察 + 记忆 + 检索结果 + 本轮问题) 交给模型
 *     ② 模型输出 thought + 工具动作  或  最终答案
 *     ③ 有动作 → 执行 → 观察结果写回历史 → 回到 ①
 *        有答案 → 结束
 *   }
 * </pre>
 * 骨架本身只有二十行，真正的工作量全在<b>每一步的失败处置</b>上。这个类里绝大部分代码
 * 都在处理"模型不按预期行事"和"工具不按预期返回"，因为那才是线上真实的样子。
 *
 * <h2>六种必须拦下的情况</h2>
 * <ol>
 *   <li><b>模型重复调用同一能力同一参数</b>：拿不到新信息，纯粹烧配额。检测到就直接
 *       拦截执行、回填一条"已调用过"的提示，让模型有机会换路；超过 {@code maxRepeats}
 *       才终止（{@code LOOP_DETECTED}）。先给一次机会再熔断，是因为模型在信息不足时
 *       常常"再试一次"，一刀切会误杀。</li>
 *   <li><b>工具失败</b>：绝不中断循环。把失败原因回填给模型它才能换工具或如实回答；
 *       直接抛出去等于把"工具坏了"变成"整个 Agent 用不了"。</li>
 *   <li><b>工具返回超长</b>：头尾保留式截断到 {@code maxObservationChars}，
 *       并把这个事实写进记录 —— 否则模型会把被截断的文本当成完整信息用。</li>
 *   <li><b>轮数 / 调用次数 / 耗时超限</b>：三种独立的硬上限，任何一条触发即终止。</li>
 *   <li><b>模型既不给答案也不给动作</b>：单独识别为 {@code MODEL_STALLED}，
 *       并把 thought 当兜底答案。当成"没动作就重试"会让循环空转，
 *       当成"有答案"又会掩盖模型的异常。</li>
 *   <li><b>越权能力</b>：prompt 里只暴露该租户可用的能力；执行前再校验一次。
 *       两道都要有 —— 第一道防信息泄漏（工具描述本身就是情报），
 *       第二道防注入（模型可能被诱导输出一个不存在于清单里的能力名）。</li>
 * </ol>
 *
 * <p>最后一条只在有 {@code contextProvider} 时才生效，且它的异常会被吞掉：
 * 记忆或检索服务抖动时，Agent 应该退化成"没有历史/没有知识"的裸问答，
 * 而不是整个不可用。
 */
public class ReActOrchestrator {

    /** 重复调用被拦下时回填给模型的提示。措辞要明确，否则模型会以为自己拿到了空结果。 */
    static final String REPEAT_NOTICE =
            "该能力已用完全相同的参数调用过。重复调用不会产生新信息，请改用其他参数、其他能力，或基于已有观察给出答案。";

    /** 越权调用被拦下时回填的内容。不透露能力是否存在。 */
    static final String DENIED_NOTICE = "当前会话无权调用该能力。";

    private final ToolRegistry registry;
    private final ToolInvoker invoker;
    private final ContextProvider contextProvider;
    private final ToolFilter toolFilter;
    private final ReActOptions options;
    private final LongSupplier clock;
    private final ProgressListener progressListener;

    public ReActOrchestrator(ToolRegistry registry, ToolInvoker invoker, ReActOptions options) {
        this(registry, invoker, null, null, options, System::currentTimeMillis);
    }

    /**
     * 全参构造。
     *
     * @param registry        工具注册中心
     * @param invoker         能力级调用器（负责降级与熔断）
     * @param contextProvider 记忆 + 检索的上下文提供者，可为 {@code null}
     * @param toolFilter      租户级工具白名单，可为 {@code null} 表示不限
     * @param options         运行参数
     * @param clock           毫秒时钟，测试可拨动以精确触发 DEADLINE 分支
     */
    public ReActOrchestrator(ToolRegistry registry,
                             ToolInvoker invoker,
                             ContextProvider contextProvider,
                             ToolFilter toolFilter,
                             ReActOptions options,
                             LongSupplier clock) {
        this(registry, invoker, contextProvider, toolFilter, options, clock, ProgressListener.NOOP);
    }

    /**
     * 带进度回调的构造。
     *
     * <p>回调是<b>实例级</b>而不是 {@code run()} 的参数：编排器是无状态单例，
     * 但监听器绑定的是"某一次会话的推送通道"。如果放进 {@code run()} 的参数里，
     * 每个调用点都得把它透传一遍；放进构造后由 Web 层按会话组装。
     * 单例复用需要注意：并发会话要各自持有独立的编排器实例（见 Web 层装配）。
     *
     * @param progressListener 进度监听器，为 {@code null} 时退化为不回调
     */
    public ReActOrchestrator(ToolRegistry registry,
                             ToolInvoker invoker,
                             ContextProvider contextProvider,
                             ToolFilter toolFilter,
                             ReActOptions options,
                             LongSupplier clock,
                             ProgressListener progressListener) {
        if (registry == null || invoker == null || options == null) {
            throw new IllegalArgumentException("registry/invoker/options 均不可为 null");
        }
        this.registry = registry;
        this.invoker = invoker;
        this.contextProvider = contextProvider;
        this.toolFilter = toolFilter;
        this.options = options;
        this.clock = clock == null ? System::currentTimeMillis : clock;
        this.progressListener = progressListener == null ? ProgressListener.NOOP : progressListener;
    }

    /**
     * 跑一次完整的 ReAct 循环。
     *
     * <p>本方法不抛业务异常 —— 所有失败都会落到 {@link AgentRun#reason()} 上。
     * 只有两种例外：入参本身非法；以及工具返回了<b>调用方责任的失败</b>
     * （错误码 {@code A} 段：未登录 / 越权 / 参数非法 / 超配额），后者原样上抛，
     * 因为"这次请求不合法"不该被模型编成一段话当作回答返回。详见 {@code execute}。
     */
    public AgentRun run(AgentRequest request, AgentModelClient model) {
        if (request == null || model == null) {
            throw new IllegalArgumentException("request/model 均不可为 null");
        }

        long startedAt = clock.getAsLong();
        long deadlineAt = startedAt + options.deadlineMillis();

        ContextProvider.ContextBundle bundle = loadContext(request);
        List<ToolDescriptor> visibleTools = visibleTools(request);

        List<StepRecord> steps = new ArrayList<>();
        Map<String, Integer> fingerprintCounts = new HashMap<>();
        int totalToolCalls = 0;
        int repeats = 0;
        boolean truncated = false;
        String answer = null;
        int rounds = 0;
        AgentRun.TerminationReason reason = AgentRun.TerminationReason.MAX_ROUNDS;

        for (int round = 1; round <= options.maxRounds(); round++) {
            if (clock.getAsLong() >= deadlineAt) {
                reason = AgentRun.TerminationReason.DEADLINE;
                break;
            }
            rounds = round;
            notifyRoundStart(round);

            ModelContext context = new ModelContext(round, request, visibleTools, steps,
                    bundle.memoryContext(), bundle.retrievedSnippets());

            ModelDecision decision;
            try {
                decision = model.decide(context);
            } catch (Exception e) {
                // 模型不可用是唯一"整轮失败"的情况：没有技术手段能在没有模型时继续 ReAct
                reason = AgentRun.TerminationReason.MODEL_ERROR;
                break;
            }
            if (decision == null) {
                reason = AgentRun.TerminationReason.MODEL_ERROR;
                break;
            }

            if (decision.hasAnswer()) {
                answer = decision.finalAnswer();
                reason = AgentRun.TerminationReason.FINAL_ANSWER;
                break;
            }
            if (!decision.hasAction()) {
                // 只思考不行动：把 thought 当兜底答案，同时如实标记原因
                answer = blank(decision.thought()) ? null : decision.thought();
                reason = AgentRun.TerminationReason.MODEL_STALLED;
                break;
            }

            boolean stop = false;
            for (ModelDecision.ToolCall call : decision.toolCalls()) {
                if (clock.getAsLong() >= deadlineAt) {
                    reason = AgentRun.TerminationReason.DEADLINE;
                    stop = true;
                    break;
                }

                String fingerprint = call.fingerprint();
                if (fingerprintCounts.merge(fingerprint, 1, Integer::sum) > 1) {
                    repeats++;
                    record(steps, new StepRecord(round, decision.thought(), call.capability(), null, null,
                            call.argsJson(), REPEAT_NOTICE, "重复调用已被拦截",
                            false, false, 0L, true));
                    if (repeats > options.maxRepeats()) {
                        reason = AgentRun.TerminationReason.LOOP_DETECTED;
                        stop = true;
                        break;
                    }
                    continue;
                }

                if (totalToolCalls >= options.maxToolCalls()) {
                    reason = AgentRun.TerminationReason.MAX_TOOL_CALLS;
                    stop = true;
                    break;
                }
                totalToolCalls++;

                if (toolFilter != null && !toolFilter.allowed(call.capability(), request)) {
                    record(steps, new StepRecord(round, decision.thought(), call.capability(), null, null,
                            call.argsJson(), DENIED_NOTICE, "无权调用该能力",
                            false, false, 0L, false));
                    continue;
                }

                record(steps, execute(round, decision.thought(), call));
                truncated = truncated || steps.get(steps.size() - 1).observationTruncated();
            }
            if (stop) {
                break;
            }
        }

        AgentRun run = new AgentRun(request.sessionId(), request.tenantId(), answer, steps,
                rounds, reason, truncated, clock.getAsLong() - startedAt);
        notifyFinish(run);
        return run;
    }

    /**
     * 记一步并通知监听器。
     *
     * <p>把"入队"和"通知"绑在一个方法里，是为了杜绝最容易犯的一类错：
     * 新加了一个 {@code steps.add(...)} 分支却忘了回调 —— 那种 bug 不会让任何测试变红，
     * 只会让前端偶尔少显示一步，极难发现。
     */
    private void record(List<StepRecord> steps, StepRecord step) {
        steps.add(step);
        notify(() -> progressListener.onStep(step));
    }

    private void notifyRoundStart(int round) {
        notify(() -> progressListener.onRoundStart(round));
    }

    private void notifyFinish(AgentRun run) {
        notify(() -> progressListener.onFinish(run));
    }

    /**
     * 进度回调的异常一律吞掉。
     *
     * <p>监听器是"旁路"：它挂了最多是前端少看到一段进度，而让它把异常抛进主循环，
     * 就等于"推送通道故障"变成"推理失败"。两者代价完全不对等，所以这里必须兜住。
     * 与 {@code loadContext} 对上下文提供者的处理保持同一原则。
     */
    private void notify(Runnable callback) {
        try {
            callback.run();
        } catch (Exception ignored) {
            // 旁路失败不影响主流程
        }
    }

    // ------------------------------------------------------------------

    /** 执行单个工具调用，把成功与失败统一收敛成一条记录。 */
    private StepRecord execute(int round, String thought, ModelDecision.ToolCall call) {
        try {
            ToolInvoker.ToolInvocation invocation = invoker.invoke(call.capability(), call.argsJson());
            Observation observation = truncate(invocation.output());
            return new StepRecord(round, thought, call.capability(), invocation.toolName(),
                    invocation.source(), call.argsJson(), observation.text(), null, invocation.degraded(),
                    observation.truncated(), invocation.latencyMillis(), false);
        } catch (AgentException e) {
            // 调用方责任的失败（A 段错误码）不喂回模型，原样上抛。
            //
            // 为什么不能像别的失败那样"进历史、让模型换条路"：这类错误的成因在请求本身 ——
            // 没租户、token 过期、参数非法。模型换工具、换参数都修不了它，
            // 唯一的结果是空转到步数上限，把一个本该立刻返回的 401 拖成"三十秒后一段含糊的话"。
            // 更糟的是把错误信息喂给模型后，它很可能把"未登录"顺手包装成一段自然语言答案返回，
            // 错误码就此消失，前端连该跳登录页都判断不出来。
            if (e.isCallerFault()) {
                throw e;
            }
            // 其余失败照样进历史：模型需要知道"这条路不通"才能换路
            return new StepRecord(round, thought, call.capability(), null, null,
                    call.argsJson(), e.getMessage(), e.getMessage(),
                    false, false, 0L, false);
        }
    }

    /**
     * 观察结果截断：保留头部 70% + 尾部 30%。
     *
     * <p>留尾部是因为工具返回的结构化结果里，结论/分页标记/报错行往往在末尾，
     * 只留开头会让模型看不到最关键的信息。这与 {@code ConversationMemory} 的截断策略一致 ——
     * 同一套取舍原则用在所有"要限制长度"的地方，行为才可预期。
     */
    private Observation truncate(String output) {
        if (output == null || output.isEmpty()) {
            return new Observation("", false);
        }
        int limit = options.maxObservationChars();
        if (output.length() <= limit) {
            return new Observation(output, false);
        }
        int head = (int) (limit * 0.7d);
        int tail = limit - head;
        String cut = output.substring(0, head)
                + "\n…[已省略 " + (output.length() - limit) + " 字]…\n"
                + output.substring(output.length() - tail);
        return new Observation(cut, true);
    }

    /** 上下文提供者失败不能拖垮 Agent：退化成"没有记忆与知识"的裸问答。 */
    private ContextProvider.ContextBundle loadContext(AgentRequest request) {
        if (contextProvider == null) {
            return ContextProvider.ContextBundle.EMPTY;
        }
        try {
            ContextProvider.ContextBundle bundle = contextProvider.provide(request);
            return bundle == null ? ContextProvider.ContextBundle.EMPTY : bundle;
        } catch (Exception e) {
            return ContextProvider.ContextBundle.EMPTY;
        }
    }

    /**
     * 只把该租户有权使用的能力写进 prompt，<b>且一个能力只出现一次</b>。
     *
     * <p>一个能力在注册中心里可能挂着多个实现（本地索引 + 跨进程的 MCP 实现 + 以后可能的第三方）。
     * 但 prompt 里只能列一个，理由是两条：
     * <ol>
     *   <li><b>模型调用工具的入口是"能力"，不是"实现"。</b>
     *       {@code ToolInvoker.invoke} 按能力查，把备用实现也列出来，等于给模型一个机会
     *       照着实现名去点名调用（{@code mcp__agenthub-kb__kb_search}），
     *       而这个字符串会直接命中"未注册任何工具的能力" —— 一次本不该发生的失败。</li>
     *   <li><b>每接一个 MCP 服务端就多几十个工具条目。</b> 把用不上的备用实现列进 prompt，
     *       既白烧 token，也会把真正的能力清单稀释掉。</li>
     * </ol>
     * 降级是平台内部的事：模型只说"我要查知识库"，由谁服务它不需要知道 ——
     * 这正是 {@code ToolInvoker} 存在的意义。{@code descriptors()} 已按
     * {@code 能力 -> priority -> name} 排好序，所以同能力下第一个就是首选实现。
     */
    private List<ToolDescriptor> visibleTools(AgentRequest request) {
        Map<String, ToolDescriptor> preferred = new LinkedHashMap<>();
        for (ToolDescriptor d : registry.descriptors()) {
            if (toolFilter != null && !toolFilter.allowed(d.capability(), request)) {
                continue;
            }
            preferred.putIfAbsent(d.capability(), d);
        }
        return List.copyOf(preferred.values());
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    /** 截断后的观察结果。 */
    private record Observation(String text, boolean truncated) {
    }

    // ------------------------------------------------------------------
    // 可注入的协作方
    // ------------------------------------------------------------------

    /**
     * 记忆与检索的上下文提供者。
     *
     * <p>把"会话记忆"和"知识检索"合成一个提供者，是因为它们对 ReAct 循环来说
     * 是同一类东西 —— 都是"与本次问题相关、需要塞进 prompt 的额外文本"。
     * 拆成两个接口会让编排层多一个参数，收益为零。
     */
    @FunctionalInterface
    public interface ContextProvider {

        ContextBundle provide(AgentRequest request);

        /** 上下文包。任一部分都可以为空。 */
        record ContextBundle(String memoryContext, List<String> retrievedSnippets) {

            /** 空上下文。没有记忆也没有检索结果时用它，避免到处判 null。 */
            public static final ContextBundle EMPTY = new ContextBundle(null, List.of());

            public ContextBundle {
                retrievedSnippets = retrievedSnippets == null ? List.of() : List.copyOf(retrievedSnippets);
            }
        }
    }

    /**
     * 租户级工具白名单。
     *
     * <p>粒度是 capability 而不是具体实现：租户关心的是"能不能用联网搜索"，
     * 而不是"用的是本地实现还是 MCP 实现" —— 后者是运维决策，不该暴露给业务方。
     */
    @FunctionalInterface
    public interface ToolFilter {

        boolean allowed(String capability, AgentRequest request);
    }
}
