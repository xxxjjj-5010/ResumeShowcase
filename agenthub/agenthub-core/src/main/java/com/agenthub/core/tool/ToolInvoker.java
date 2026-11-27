package com.agenthub.core.tool;

import com.agenthub.common.exception.AgentErrorCode;
import com.agenthub.common.exception.AgentException;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;

/**
 * 能力级工具调用器 —— "同一个能力注册多个实现，坏了自动换下一个"。
 *
 * <h2>它解决的问题</h2>
 * 一个企业 Agent 平台里，{@code web.search} 这个能力通常有两个实现：进程内的本地实现
 * （快、但可能被组织网络策略限制）和外部 MCP 服务端实现（能力全、但跨进程甚至跨公网）。
 * 现实中最难受的场景不是"两个都挂"，而是<b>其中一个在慢速失败</b>：
 * 每次调用都卡满 10 秒超时，用户侧看到的是一个永远转圈的对话框。
 *
 * <h2>三道防线</h2>
 * <ol>
 *   <li><b>按 priority 依次尝试</b>：首个成功即返回，并把"用了哪个实现、是否降级"记录下来。
 *       模型不需要知道降级发生过，但运维必须知道。</li>
 *   <li><b>超时硬切</b>：用虚拟线程承载调用，{@code Future.get(timeout)} 到点就取消。
 *       虚拟线程让"每次调用开一个线程等待"的成本从 1MB 栈降到几百字节，
 *       Agent 场景下"一次对话内并发几十次工具调用"才敢这么做。</li>
 *   <li><b>连续失败熔断</b>：某个实现在冷却窗口内被跳过，不再消耗超时时间。
 *       这一点最容易被忽略 —— 没有熔断的降级只是把连续 10 秒的卡顿，变成每次请求都叠加 10 秒。</li>
 * </ol>
 *
 * <p>本类不依赖任何框架：{@code Executor} 与 {@code 时钟} 都可注入，所以超时与熔断窗口
 * 能在单测里被精确驱动，而不是靠 {@code Thread.sleep} 撞运气。
 */
public class ToolInvoker {

    /** 连续失败达到该次数后打开熔断。默认 3 次：1 次可能是抖动，3 次基本可以判定实现已死。 */
    private static final int DEFAULT_OPEN_AFTER_FAILURES = 3;

    /** 熔断打开后的冷却时长。默认 30 秒，到点放一个请求去试探（半开）。 */
    private static final long DEFAULT_COOLDOWN_MILLIS = 30_000L;

    /**
     * 单条失败详情写进异常消息的上限。
     *
     * <p>这条消息最终会被 {@code ReActOrchestrator} 塞进 observation 回喂给模型，
     * 而底层异常的消息长度不可控（见过把整个响应体拼进去的），必须截断。
     */
    private static final int MAX_DETAIL_CHARS = 200;

    private final ToolRegistry registry;
    private final ExecutorService executor;
    private final int openAfterFailures;
    private final long cooldownMillis;
    private final LongSupplier clock;

    /** 每个工具名一份健康状态。key 是工具名而非能力 —— 熔断必须精确到实现。 */
    private final Map<String, Health> healthMap = new ConcurrentHashMap<>();

    public ToolInvoker(ToolRegistry registry) {
        this(registry, Executors.newVirtualThreadPerTaskExecutor(),
                DEFAULT_OPEN_AFTER_FAILURES, DEFAULT_COOLDOWN_MILLIS, System::currentTimeMillis);
    }

    /**
     * 全参构造，供测试注入。
     *
     * @param registry          工具注册中心
     * @param executor          承载工具调用的线程池（生产用虚拟线程池）
     * @param openAfterFailures 连续失败几次后打开熔断
     * @param cooldownMillis    熔断冷却时长（毫秒）
     * @param clock             毫秒时钟，测试可拨动
     */
    public ToolInvoker(ToolRegistry registry,
                       ExecutorService executor,
                       int openAfterFailures,
                       long cooldownMillis,
                       LongSupplier clock) {
        if (registry == null) {
            throw new IllegalArgumentException("registry must not be null");
        }
        if (executor == null) {
            throw new IllegalArgumentException("executor must not be null");
        }
        if (openAfterFailures <= 0) {
            throw new IllegalArgumentException("openAfterFailures must be positive");
        }
        if (cooldownMillis <= 0) {
            throw new IllegalArgumentException("cooldownMillis must be positive");
        }
        this.registry = registry;
        this.executor = executor;
        this.openAfterFailures = openAfterFailures;
        this.cooldownMillis = cooldownMillis;
        this.clock = clock;
    }

    /**
     * 按能力调用工具，返回首个成功实现的结果。
     *
     * @param capability 能力标识，例如 {@code web.search}
     * @param argsJson   模型给出的参数 JSON
     * @return 调用结果，含实际使用的实现与降级轨迹
     * @throws AgentException 该能力下所有实现都失败（或能力未注册任何实现）；
     *                        若某个实现抛出的异常责任方是调用方（{@code A} 段错误码），
     *                        则该异常<b>原样上抛、不计熔断、不再尝试备用实现</b>
     */
    public ToolInvocation invoke(String capability, String argsJson) {
        List<ToolRegistry.RegisteredTool> candidates = registry.byCapability(capability);
        if (candidates.isEmpty()) {
            throw AgentException.of(AgentErrorCode.PARAM_INVALID,
                    "未注册任何工具的能力: " + capability);
        }

        List<Failure> failures = new ArrayList<>();
        int attempts = 0;
        Throwable lastCause = null;

        for (ToolRegistry.RegisteredTool tool : candidates) {
            ToolDescriptor descriptor = tool.descriptor();

            // 熔断打开 -> 直接跳过，连超时都不付
            if (isCircuitOpen(descriptor.name())) {
                failures.add(new Failure(descriptor.name(), FailureReason.CIRCUIT_OPEN,
                        "熔断打开中，冷却剩余 " + remainingCooldown(descriptor.name()) + "ms", 0L));
                continue;
            }

            attempts++;
            long started = clock.getAsLong();
            try {
                String output = runWithTimeout(tool, argsJson);
                long cost = clock.getAsLong() - started;
                markHealthy(descriptor.name());
                return new ToolInvocation(capability, descriptor.name(), output,
                        attempts, attempts > 1, List.copyOf(failures), cost, descriptor.source());
            } catch (TimeoutException e) {
                long cost = clock.getAsLong() - started;
                markFailed(descriptor.name());
                lastCause = e;
                failures.add(new Failure(descriptor.name(), FailureReason.TIMEOUT,
                        "调用超时（上限 " + descriptor.timeoutMillis() + "ms）", cost));
            } catch (InterruptedException e) {
                // 中断意味着"调用方被取消了"，不是这个实现不健康。
                // 倘若把它按失败计进熔断，一批被取消的长尾请求就足以把健康工具打成冷却 ——
                // 这正是线上"工具毫无理由地集体不可用"的典型成因，且极难复现。
                Thread.currentThread().interrupt();
                throw AgentException.retryable(AgentErrorCode.REQUEST_CANCELLED,
                        "工具调用被中断（调用方已取消）: " + descriptor.name(), e);
            } catch (AgentException e) {
                if (e.isCallerFault()) {
                    // 未登录 / 越权 / 参数非法 / 超配额 —— 这类失败说明的不是"这个实现坏了"，
                    // 而是"这次请求本身就不该被执行"。于是两件事都要和普通失败分开：
                    //   1. 不计入熔断。否则任意一个没有租户上下文、或者拿着过期 token 的调用方，
                    //      只要连发三次就能把一个完全健康的工具打成冷却，把所有租户一起拖下水；
                    //   2. 不套 TOOL_ALL_DEGRADED 上抛，而是原样透出。换成备用实现不可能让一个
                    //      越权的请求变合法 —— 更糟的是，备用实现若是跨进程的 MCP 服务，
                    //      它未必做同样的租户校验，降级反而会变成一次越权访问。
                    // 原样上抛还有个直接收益：接口层能据此返回 401/403，而不是把它当 5xx 吞掉。
                    throw e;
                }
                long cost = clock.getAsLong() - started;
                markFailed(descriptor.name());
                lastCause = e;
                failures.add(new Failure(descriptor.name(), FailureReason.ERROR,
                        describe(e), cost));
            } catch (Exception e) {
                long cost = clock.getAsLong() - started;
                markFailed(descriptor.name());
                lastCause = e;
                failures.add(new Failure(descriptor.name(), FailureReason.ERROR,
                        describe(e), cost));
            }
        }

        throw AgentException.retryable(AgentErrorCode.TOOL_ALL_DEGRADED,
                "能力 [" + capability + "] 的全部 " + candidates.size()
                        + " 个实现均不可用；尝试 " + attempts + " 次；轨迹 " + formatTrace(failures)
                        + "；详情 " + formatDetails(failures),
                lastCause);
    }

    /**
     * 调用单个具名工具（不做降级）。用于"模型明确指定了工具名"的场景，
     * 例如调用一个没有备选的 MCP 工具。
     */
    public ToolInvocation invokeByName(String toolName, String argsJson) {
        ToolRegistry.RegisteredTool tool = registry.byName(toolName)
                .orElseThrow(() -> AgentException.of(AgentErrorCode.PARAM_INVALID, "工具未注册: " + toolName));
        if (isCircuitOpen(toolName)) {
            throw AgentException.retryable(AgentErrorCode.TOOL_ALL_DEGRADED,
                    "工具 [" + toolName + "] 熔断打开中，冷却剩余 " + remainingCooldown(toolName) + "ms", null);
        }
        long started = clock.getAsLong();
        try {
            String output = runWithTimeout(tool, argsJson);
            long cost = clock.getAsLong() - started;
            markHealthy(toolName);
            return new ToolInvocation(tool.descriptor().capability(), toolName, output,
                    1, false, List.of(), cost, tool.descriptor().source());
        } catch (TimeoutException e) {
            long cost = clock.getAsLong() - started;
            markFailed(toolName);
            throw AgentException.retryable(AgentErrorCode.TOOL_TIMEOUT,
                    "工具 [" + toolName + "] 超时（上限 " + tool.descriptor().timeoutMillis() + "ms）", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw AgentException.retryable(AgentErrorCode.REQUEST_CANCELLED,
                    "工具调用被中断（调用方已取消）: " + toolName, e);
        } catch (AgentException e) {
            // 同 invoke：调用方责任的失败不记健康度、也不改写成"依赖不可达"，
            // 否则一个参数写错的调用会被报成 C0101（MCP 服务端不可达），把排障方向直接带偏。
            if (e.isCallerFault()) {
                throw e;
            }
            markFailed(toolName);
            throw AgentException.retryable(AgentErrorCode.MCP_SERVER_UNREACHABLE,
                    "工具 [" + toolName + "] 执行失败: " + describe(e), e);
        } catch (Exception e) {
            markFailed(toolName);
            throw AgentException.retryable(AgentErrorCode.MCP_SERVER_UNREACHABLE,
                    "工具 [" + toolName + "] 执行失败: " + describe(e), e);
        }
    }

    private String runWithTimeout(ToolRegistry.RegisteredTool tool, String argsJson)
            throws TimeoutException, InterruptedException {
        Future<String> future = executor.submit(() -> tool.handler().handle(argsJson));
        try {
            return future.get(tool.descriptor().timeoutMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            // 必须显式取消：否则线程会一直跑到自然结束，虚拟线程池会攒下大量僵尸任务
            future.cancel(true);
            throw e;
        } catch (InterruptedException e) {
            future.cancel(true);
            throw e;
        } catch (ExecutionException e) {
            throw unwrap(e);
        }
    }

    /**
     * 拆掉 {@code Future} 的 {@link ExecutionException} 包装。
     *
     * <p>{@code ExecutionException} 对上层零信息量 —— 真正需要被分类的是它包着的那个异常
     * （限流？网络？参数错？）。不拆会带来两个后果：日志里每条工具失败都长成
     * {@code ExecutionException: java.lang.IllegalStateException: ...}；而任何按异常类型
     * 做错误归类、重试决策的代码，永远命中不到根因。
     */
    private static RuntimeException unwrap(ExecutionException e) {
        Throwable cause = e.getCause() == null ? e : e.getCause();
        if (cause instanceof RuntimeException re) {
            return re;
        }
        if (cause instanceof Error err) {
            throw err;
        }
        // 工具契约允许抛受检异常；这里统一收敛成非受检，但 cause 链完整保留，分类逻辑仍拿得到根因
        return new IllegalStateException(cause.getMessage(), cause);
    }

    // ---------- 熔断状态 ----------

    private boolean isCircuitOpen(String toolName) {
        Health h = healthMap.get(toolName);
        if (h == null) {
            return false;
        }
        synchronized (h) {
            if (h.consecutiveFailures < openAfterFailures) {
                return false;
            }
            // 半开：冷却期过后放行，由这一次调用的成败决定是恢复还是继续熔断
            return clock.getAsLong() < h.openUntil;
        }
    }

    private long remainingCooldown(String toolName) {
        Health h = healthMap.get(toolName);
        if (h == null) {
            return 0L;
        }
        synchronized (h) {
            return Math.max(0L, h.openUntil - clock.getAsLong());
        }
    }

    private void markFailed(String toolName) {
        Health h = healthMap.computeIfAbsent(toolName, k -> new Health());
        synchronized (h) {
            h.consecutiveFailures++;
            if (h.consecutiveFailures >= openAfterFailures) {
                h.openUntil = clock.getAsLong() + cooldownMillis;
            }
        }
    }

    private void markHealthy(String toolName) {
        Health h = healthMap.get(toolName);
        if (h != null) {
            synchronized (h) {
                h.consecutiveFailures = 0;
                h.openUntil = 0L;
            }
        }
    }

    /** 当前某工具的连续失败次数，供监控面板与测试断言使用。 */
    public int consecutiveFailures(String toolName) {
        Health h = healthMap.get(toolName);
        if (h == null) {
            return 0;
        }
        synchronized (h) {
            return h.consecutiveFailures;
        }
    }

    /** 清空全部熔断状态。上线新版本实现后手动复位，避免旧状态压制新实现。 */
    public void resetHealth() {
        healthMap.clear();
    }

    private static String describe(Throwable e) {
        String msg = e.getMessage();
        return e.getClass().getSimpleName() + (msg == null ? "" : ": " + msg);
    }

    /**
     * 紧凑轨迹：只留实现名与失败分类。
     *
     * <p>这一行是给人扫日志用的，所以刻意压到最短 —— 降级链长起来以后，
     * "哪个实现、以什么方式失败"是运维唯一想一眼看到的东西。
     */
    private static String formatTrace(List<Failure> failures) {
        if (failures.isEmpty()) {
            return "-";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < failures.size(); i++) {
            if (i > 0) {
                sb.append(" -> ");
            }
            Failure f = failures.get(i);
            sb.append(f.toolName()).append('[').append(f.reason()).append(']');
        }
        return sb.toString();
    }

    /**
     * 逐条失败详情，含底层异常消息。
     *
     * <p>为什么必须带上：这条异常消息会被 {@code ReActOrchestrator} 原样塞进 observation
     * 回喂给模型。只给"工具失败了"，模型就失去了自纠的唯一依据 —— 它无法区分
     * "参数写错了（换参数再试）"和"这个工具整个不可用（换工具）"，
     * 只能开始瞎猜。轨迹行给人看，这里给模型看，两者都要。
     */
    private static String formatDetails(List<Failure> failures) {
        StringBuilder sb = new StringBuilder();
        for (Failure f : failures) {
            if (sb.length() > 0) {
                sb.append(" | ");
            }
            sb.append(f.toolName()).append(": ").append(clip(f.detail()));
        }
        return sb.length() == 0 ? "-" : sb.toString();
    }

    private static String clip(String text) {
        if (text == null) {
            return "";
        }
        return text.length() <= MAX_DETAIL_CHARS
                ? text
                : text.substring(0, MAX_DETAIL_CHARS) + "…(已截断)";
    }

    /** 单个工具的健康状态。只有连续失败次数与熔断到期时间两个字段，够用了。 */
    private static final class Health {

        private int consecutiveFailures;
        private long openUntil;
    }

    /**
     * 一次能力调用的结果。
     *
     * @param capability 被调用的能力
     * @param toolName   最终成功的实现名
     * @param output     工具输出（原始字符串，通常已是 JSON）
     * @param attempts   实际尝试的实现个数；{@code >1} 即发生了降级
     * @param degraded   是否发生了降级
     * @param failures   降级过程中失败实现的轨迹，按尝试顺序
     * @param latencyMillis 最终成功那次调用的耗时
     * @param source     最终成功实现的来源（LOCAL / MCP）
     */
    public record ToolInvocation(
            String capability,
            String toolName,
            String output,
            int attempts,
            boolean degraded,
            List<Failure> failures,
            long latencyMillis,
            ToolDescriptor.ToolSource source) {
    }

    /**
     * 一次失败的实现尝试。
     *
     * @param toolName 实现名
     * @param reason   失败原因分类
     * @param detail   人类可读细节，会进日志
     * @param costMillis 这次失败浪费掉的耗时 —— 降级链的总代价就是它之和
     */
    public record Failure(String toolName, FailureReason reason, String detail, long costMillis) {
    }

    /** 失败原因。区分 {@code TIMEOUT} 与 {@code CIRCUIT_OPEN} 是为了算清"降级链里有多少时间花在了注定失败的调用上"。 */
    public enum FailureReason {

        /** 调用超过该实现的超时上限。 */
        TIMEOUT,

        /** 实现抛出了异常。 */
        ERROR,

        /** 该实现处于熔断冷却期，未发起调用。 */
        CIRCUIT_OPEN
    }
}
