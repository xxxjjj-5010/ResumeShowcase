package com.agenthub.app.chat;

import com.agenthub.app.memory.SessionMemoryManager;
import com.agenthub.core.react.AgentModelClient;
import com.agenthub.core.react.AgentRequest;
import com.agenthub.core.react.AgentRun;
import com.agenthub.core.react.ProgressListener;
import com.agenthub.core.react.ReActOptions;
import com.agenthub.core.react.ReActOrchestrator;
import com.agenthub.core.react.StepRecord;
import com.agenthub.core.tool.ToolInvoker;
import com.agenthub.core.tool.ToolRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 对话用例的编排入口。
 *
 * <h2>为什么 {@code ReActOrchestrator} 不做成单例 Bean</h2>
 * 编排器本身是无状态的，但它的<b>进度监听器</b>是"这一次请求的推送通道"。
 * 如果把它做成单例、把监听器塞进成员变量，并发会话之间就会互相串台 ——
 * A 用户的思考过程被推给 B 用户的浏览器。这类 bug 在低并发下不会出现，
 * 一旦上线就会变成安全事故，所以这里按请求新建实例，用构造参数把监听器绑死。
 *
 * <p>成本是每次请求多几个对象分配。在 JDK 21 上这个成本是纳秒级，
 * 换来的是"不可能串台"这个可以证明的性质 —— 显然划算。
 *
 * <h2>会话记忆的读写为什么都在这个类里</h2>
 * 一次对话的完整生命周期是"取历史 → 推理 → 记历史"，而"一次对话"这个边界
 * 正是本类的方法边界。把记忆写入放到调用方（门面、控制器）会让它变成可选的：
 * 新增一个入口忘了写，那条路径上的会话就永远不进记忆 ——
 * 而这种遗漏不会报错，只会表现为"从某个入口进来的对话没有上下文"。
 *
 * <p>读（取历史）在 {@code AgentCoreConfiguration.contextProvider} 里，
 * 因为它要和检索结果合成同一个上下文包。这不是"读写分离"，
 * 而是"谁离数据近谁负责"：读取需要的是 {@code AgentRequest}，
 * 而 {@code ContextProvider} 拿到的正是它。
 */
@Service
public class ChatService {

    private static final Logger log = LoggerFactory.getLogger(ChatService.class);

    private final ToolRegistry registry;
    private final ToolInvoker invoker;
    private final ReActOrchestrator.ContextProvider contextProvider;
    private final ReActOrchestrator.ToolFilter toolFilter;
    private final AgentModelClient modelClient;
    private final SessionMemoryManager memory;
    private final ReActOptions options = ReActOptions.defaults();

    public ChatService(ToolRegistry registry,
                       ToolInvoker invoker,
                       ReActOrchestrator.ContextProvider contextProvider,
                       ReActOrchestrator.ToolFilter toolFilter,
                       AgentModelClient modelClient,
                       SessionMemoryManager memory) {
        this.registry = registry;
        this.invoker = invoker;
        this.contextProvider = contextProvider;
        this.toolFilter = toolFilter;
        this.modelClient = modelClient;
        this.memory = memory;
    }

    /**
     * 跑一次完整的对话。
     *
     * <p>本方法不抛业务异常：所有失败（模型报错、工具全挂、死循环拦截、超时）
     * 都会体现在 {@link AgentRun#reason()} 上，由调用方决定怎么呈现给用户。
     * 记忆读写也遵循同一条纪律 —— 它内部把异常吞掉并记日志，
     * 因为"记不住"不该让一次成功的对话变成失败。
     */
    public AgentRun run(AgentRequest request, ProgressListener listener) {
        log.info("开始对话 session={} tenant={} question={}",
                request.sessionId(), request.tenantId(), abbreviate(request.question()));
        ReActOrchestrator orchestrator = new ReActOrchestrator(
                registry, invoker, contextProvider, toolFilter, options,
                System::currentTimeMillis, listener);
        AgentRun run = orchestrator.run(request, modelClient);
        log.info("对话结束 session={} reason={} rounds={} steps={} elapsed={}ms",
                run.sessionId(), run.reason(), run.rounds(), run.steps().size(), run.elapsedMillis());
        // 逐步骤落一行。模型请求的是"能力"，最终由哪个实现服务是平台的事 ——
        // 而恰恰是这件事在出问题时没人知道：出了事故只知道"查了知识库"，
        // 不知道那次查的是本地索引还是跨进程的 MCP 实现。
        for (StepRecord step : run.steps()) {
            log.info("  步骤 round={} 能力={} 实现={} 来源={} 降级={} 成功={} 耗时={}ms",
                    step.round(), step.capability(),
                    step.toolName() == null ? "(无实现可用)" : step.toolName(),
                    step.source() == null ? "unknown" : step.source(),
                    step.degraded(), step.succeeded(), step.latencyMillis());
        }
        // 记忆写入放在最后：它依赖 run 的结果，且它的失败不能影响返回值。
        // 失败的那次也不会在历史里留下记录（SessionMemoryManager 只在有答案时记助手轮）。
        memory.record(request.tenantId(), request.sessionId(), request.question(), run.answer());
        return run;
    }

    private static String abbreviate(String text) {
        if (text == null) {
            return "";
        }
        return text.length() <= 40 ? text : text.substring(0, 40) + "…";
    }
}
