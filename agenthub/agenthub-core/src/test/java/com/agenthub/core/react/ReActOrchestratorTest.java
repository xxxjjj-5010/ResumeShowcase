package com.agenthub.core.react;

import com.agenthub.common.exception.AgentErrorCode;
import com.agenthub.common.exception.AgentException;
import com.agenthub.core.react.ModelDecision.ToolCall;
import com.agenthub.core.react.ReActOrchestrator.ContextProvider;
import com.agenthub.core.react.ReActOrchestrator.ToolFilter;
import com.agenthub.core.tool.ToolDescriptor;
import com.agenthub.core.tool.ToolDescriptor.ToolSource;
import com.agenthub.core.tool.ToolInvoker;
import com.agenthub.core.tool.ToolRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

@DisplayName("ReActOrchestrator 编排循环")
class ReActOrchestratorTest {

    private static final String KB = "kb.search";
    private static final String WEB = "web.search";
    private static final AgentRequest REQUEST =
            new AgentRequest("s-1", "tenant-a", "u-1", "订单号为什么用基因法");
    private static final String ANSWER = "因为要避免按订单号查订单时广播全部分片。";

    private static ToolDescriptor tool(String name, String capability, int priority) {
        return new ToolDescriptor(name, capability, "测试工具", "{\"q\":\"string\"}",
                ToolSource.LOCAL, 1_000L, priority);
    }

    /** 脚本化模型：按预设顺序吐决策，并记下每一轮实际看到的上下文。 */
    private static final class ScriptedModel implements AgentModelClient {

        private final Deque<ModelDecision> script;
        private final List<ModelContext> contexts = new ArrayList<>();

        ScriptedModel(ModelDecision... decisions) {
            this.script = new ArrayDeque<>(Arrays.asList(decisions));
        }

        @Override
        public ModelDecision decide(ModelContext context) {
            contexts.add(context);
            if (script.isEmpty()) {
                throw new IllegalStateException("模型脚本已用尽");
            }
            return script.poll();
        }
    }

    /** 固定时钟：让非时间相关的用例完全确定。 */
    private static LongSupplier fixedClock() {
        return () -> 0L;
    }

    /** 每次读取都前进 step 毫秒的时钟，用来精确触发耗时上限分支。 */
    private static final class SteppingClock implements LongSupplier {

        private final AtomicLong now;
        private final long step;

        SteppingClock(long start, long step) {
            this.now = new AtomicLong(start);
            this.step = step;
        }

        @Override
        public long getAsLong() {
            return now.getAndAdd(step);
        }
    }

    private static ReActOrchestrator orchestrator(ToolRegistry registry, ReActOptions options) {
        return new ReActOrchestrator(registry, new ToolInvoker(registry), null, null, options, fixedClock());
    }

    private static ReActOrchestrator orchestrator(ToolRegistry registry) {
        return orchestrator(registry, ReActOptions.defaults());
    }

    @Nested
    @DisplayName("正常路径")
    class HappyPath {

        @Test
        @DisplayName("不需要工具时一轮就给出答案")
        void answersInOneRound() {
            ScriptedModel model = new ScriptedModel(ModelDecision.answer("问题很直接", ANSWER));
            AgentRun run = orchestrator(new ToolRegistry()).run(REQUEST, model);

            assertThat(run.reason()).isEqualTo(AgentRun.TerminationReason.FINAL_ANSWER);
            assertThat(run.answer()).isEqualTo(ANSWER);
            assertThat(run.rounds()).isEqualTo(1);
            assertThat(run.steps()).isEmpty();
            assertThat(run.succeeded()).isTrue();
        }

        @Test
        @DisplayName("调一次工具后基于观察给出答案，工具结果会写回下一轮上下文")
        void singleToolThenAnswer() {
            ToolRegistry registry = new ToolRegistry();
            registry.register(tool("kb-local", KB, 10), args -> "订单号采用基因法：分片序号写进订单号。");

            ScriptedModel model = new ScriptedModel(
                    ModelDecision.act("先查知识库", new ToolCall(KB, "{\"q\":\"订单号\"}", "查规则")),
                    ModelDecision.answer("信息够了", ANSWER));

            AgentRun run = orchestrator(registry).run(REQUEST, model);

            assertThat(run.reason()).isEqualTo(AgentRun.TerminationReason.FINAL_ANSWER);
            assertThat(run.rounds()).isEqualTo(2);
            assertThat(run.steps()).hasSize(1);
            assertThat(run.toolCallCount()).isEqualTo(1);

            StepRecord step = run.steps().get(0);
            assertThat(step.succeeded()).isTrue();
            assertThat(step.toolName()).isEqualTo("kb-local");
            assertThat(step.observation()).contains("基因法");

            // 第二轮必须能看到第一轮的观察，否则 ReAct 就退化成单轮问答了
            assertThat(model.contexts.get(1).history()).hasSize(1);
            assertThat(model.contexts.get(1).render()).contains("订单号采用基因法");
        }

        @Test
        @DisplayName("多步推理：两次工具调用 + 最终答案")
        void multiStep() {
            ToolRegistry registry = new ToolRegistry();
            registry.register(tool("kb-local", KB, 10), args -> "知识库结果");
            registry.register(tool("web-local", WEB, 10), args -> "联网结果");

            ScriptedModel model = new ScriptedModel(
                    ModelDecision.act("先查库", new ToolCall(KB, "{\"q\":\"a\"}", null)),
                    ModelDecision.act("再联网", new ToolCall(WEB, "{\"q\":\"b\"}", null)),
                    ModelDecision.answer("汇总", ANSWER));

            AgentRun run = orchestrator(registry).run(REQUEST, model);

            assertThat(run.rounds()).isEqualTo(3);
            assertThat(run.steps()).hasSize(2);
            assertThat(run.steps()).extracting(StepRecord::capability).containsExactly(KB, WEB);
        }

        @Test
        @DisplayName("没有注册任何工具时也要能正常回答")
        void noToolsRegistered() {
            ScriptedModel model = new ScriptedModel(ModelDecision.answer("无工具可用", ANSWER));
            AgentRun run = orchestrator(new ToolRegistry()).run(REQUEST, model);

            assertThat(run.answer()).isEqualTo(ANSWER);
            assertThat(model.contexts.get(0).tools()).isEmpty();
        }
    }

    @Nested
    @DisplayName("工具失败处置")
    class ToolFailureHandling {

        @Test
        @DisplayName("工具失败不中断循环：失败原因写回上下文，模型可以换路")
        void failureIsFedBackNotThrown() {
            ToolRegistry registry = new ToolRegistry();
            registry.register(tool("kb-local", KB, 10), args -> {
                throw new IllegalStateException("知识库连接超时");
            });

            ScriptedModel model = new ScriptedModel(
                    ModelDecision.act("先查库", new ToolCall(KB, "{\"q\":\"a\"}", null)),
                    ModelDecision.answer("查到失败，改用常识回答", ANSWER));

            AgentRun run = orchestrator(registry).run(REQUEST, model);

            assertThat(run.reason()).isEqualTo(AgentRun.TerminationReason.FINAL_ANSWER);
            assertThat(run.succeeded()).isTrue();

            StepRecord failed = run.steps().get(0);
            assertThat(failed.succeeded()).isFalse();
            assertThat(failed.failure()).contains("知识库连接超时");
            assertThat(failed.toolName()).as("全部降级失败时没有实现被成功执行").isNull();
            assertThat(failed.render()).contains("该工具调用失败");
        }

        @Test
        @DisplayName("降级到备用实现时标记 degraded，并回填提示让模型知道结果可信度下降")
        void degradedIsVisible() {
            ToolRegistry registry = new ToolRegistry();
            registry.register(tool("mcp-primary", KB, 10), args -> {
                throw new IllegalStateException("MCP 不可达");
            });
            registry.register(tool("local-backup", KB, 20), args -> "备用实现的结果");

            ScriptedModel model = new ScriptedModel(
                    ModelDecision.act("查库", new ToolCall(KB, "{\"q\":\"a\"}", null)),
                    ModelDecision.answer("用备用结果", ANSWER));

            AgentRun run = orchestrator(registry).run(REQUEST, model);

            StepRecord step = run.steps().get(0);
            assertThat(step.succeeded()).isTrue();
            assertThat(step.toolName()).isEqualTo("local-backup");
            assertThat(step.degraded()).isTrue();
            assertThat(run.degradedCount()).isEqualTo(1);
            assertThat(step.render()).contains("已自动降级");
        }

        @Test
        @DisplayName("调用方责任的工具失败直接上抛，不喂回模型、不编成答案")
        void callerFaultEscapesInsteadOfBeingAnswered() {
            ToolRegistry registry = new ToolRegistry();
            registry.register(tool("kb-local", KB, 10), args -> {
                throw AgentException.of(AgentErrorCode.AUTH_REQUIRED, "缺少租户上下文");
            });

            // 模型脚本里第二句是"用别的说法作答"。它绝不该被消费到 ——
            // 因为越权不是"答案不对"，而是"这次请求不该被执行"。
            ScriptedModel model = new ScriptedModel(
                    ModelDecision.act("先查库", new ToolCall(KB, "{\"q\":\"a\"}", null)),
                    ModelDecision.answer("把未登录包装成一句自然语言回答", ANSWER));

            assertThatThrownBy(() -> orchestrator(registry).run(REQUEST, model))
                    .isInstanceOf(AgentException.class)
                    .satisfies(e -> assertThat(((AgentException) e).getCode())
                            .as("错误码必须原样保留，否则接口层无法判断该返回 401 还是 5xx")
                            .isEqualTo(AgentErrorCode.AUTH_REQUIRED.getCode()));

            assertThat(model.contexts)
                    .as("上抛意味着循环到此为止，模型不该再被问第二轮")
                    .hasSize(1);
        }

        @Test
        @DisplayName("系统侧失败仍然喂回模型换路 —— 上一条不能把能自愈的失败也一起上抛")
        void systemFaultStillLetsTheModelReroute() {
            ToolRegistry registry = new ToolRegistry();
            registry.register(tool("mcp-primary", KB, 10), args -> {
                // C 段：第三方依赖不可达，模型换工具或换参数是有意义的
                throw AgentException.of(AgentErrorCode.MCP_SERVER_UNREACHABLE, "MCP 服务端不可达");
            });
            registry.register(tool("local-backup", KB, 20), args -> "本地兜底结果");

            ScriptedModel model = new ScriptedModel(
                    ModelDecision.act("先走 MCP", new ToolCall(KB, "{\"q\":\"a\"}", null)),
                    ModelDecision.answer("已用兜底结果作答", ANSWER));

            AgentRun run = orchestrator(registry).run(REQUEST, model);

            assertThat(run.reason()).isEqualTo(AgentRun.TerminationReason.FINAL_ANSWER);
            assertThat(run.steps().get(0).degraded()).isTrue();
        }
    }

    @Nested
    @DisplayName("进度回调（SSE 推送的数据源）")
    class ProgressCallbacks {

        /** 按发生顺序记下回调事件，形如 {@code round:1 / step:kb-local / finish}。 */
        private final class RecordingListener implements ProgressListener {

            private final List<String> events = new ArrayList<>();

            @Override
            public void onRoundStart(int round) {
                events.add("round:" + round);
            }

            @Override
            public void onStep(StepRecord step) {
                events.add("step:" + step.toolName());
            }

            @Override
            public void onFinish(AgentRun run) {
                events.add("finish:" + run.reason());
            }
        }

        private ReActOrchestrator withListener(ToolRegistry registry, ProgressListener listener) {
            return new ReActOrchestrator(registry, new ToolInvoker(registry), null, null,
                    ReActOptions.defaults(), fixedClock(), listener);
        }

        @Test
        @DisplayName("每一轮开始与每一步都推给监听器，最后推 finish —— 顺序不能错")
        void roundStepFinishAreAllFired() {
            ToolRegistry registry = new ToolRegistry();
            registry.register(tool("kb-local", KB, 10), args -> "结果");

            ScriptedModel model = new ScriptedModel(
                    ModelDecision.act("查库", new ToolCall(KB, "{\"q\":\"a\"}", null)),
                    ModelDecision.answer("作答", ANSWER));

            RecordingListener listener = new RecordingListener();
            withListener(registry, listener).run(REQUEST, model);

            // 这条断言盯的是一个很容易漏的 bug：循环里直接 steps.add(...) 绕过了 record()，
            // 于是 /api/chat/stream 只推 finish 和 done —— 前端在整段推理期间看不到任何进展，
            // 与"边推理边推"的设计完全相反。而所有既有测试都是绿的，因为监听器当时零覆盖。
            assertThat(listener.events).containsExactly(
                    "round:1", "step:kb-local",
                    "round:2",
                    "finish:FINAL_ANSWER");
        }

        @Test
        @DisplayName("被拒权、重复调用这类不执行工具的分支也要推进度")
        void nonExecutionBranchesAlsoNotify() {
            ToolRegistry registry = new ToolRegistry();
            registry.register(tool("kb-local", KB, 10), args -> "结果");

            ToolCall call = new ToolCall(KB, "{\"q\":\"a\"}", null);
            ScriptedModel model = new ScriptedModel(
                    ModelDecision.act("第一次", call),
                    ModelDecision.act("重复一次", call),
                    ModelDecision.answer("作答", ANSWER));

            RecordingListener listener = new RecordingListener();
            new ReActOrchestrator(registry, new ToolInvoker(registry), null, null,
                    ReActOptions.defaults(), fixedClock(), listener)
                    .run(REQUEST, model);

            // 重复调用被拦截时 toolName 为 null（没真正执行）—— 关键是要有这条事件，
            // 否则用户会看到"模型明明调了工具，界面上却毫无反应"。
            assertThat(listener.events).contains("step:null");
        }

        @Test
        @DisplayName("监听器抛异常不影响推理 —— 推送通道故障不能升级成推理失败")
        void listenerFailureIsSwallowed() {
            ToolRegistry registry = new ToolRegistry();
            registry.register(tool("kb-local", KB, 10), args -> "结果");

            ScriptedModel model = new ScriptedModel(
                    ModelDecision.act("查库", new ToolCall(KB, "{\"q\":\"a\"}", null)),
                    ModelDecision.answer("作答", ANSWER));

            ProgressListener exploding = new ProgressListener() {
                @Override
                public void onRoundStart(int round) {
                    throw new IllegalStateException("SSE 连接已断开");
                }

                @Override
                public void onStep(StepRecord step) {
                    throw new IllegalStateException("SSE 连接已断开");
                }

                @Override
                public void onFinish(AgentRun run) {
                    throw new IllegalStateException("SSE 连接已断开");
                }
            };

            AgentRun run = withListener(registry, exploding).run(REQUEST, model);

            assertThat(run.reason()).as("旁路挂了，主流程仍须跑完").isEqualTo(AgentRun.TerminationReason.FINAL_ANSWER);
            assertThat(run.answer()).isEqualTo(ANSWER);
        }

        @Test
        @DisplayName("调用方责任失败上抛时不推 finish —— 否则前端会把一次失败当成功收尾")
        void abortedRunDoesNotFireFinish() {
            ToolRegistry registry = new ToolRegistry();
            registry.register(tool("kb-local", KB, 10), args -> {
                throw AgentException.of(AgentErrorCode.AUTH_REQUIRED, "缺少租户上下文");
            });

            ScriptedModel model = new ScriptedModel(
                    ModelDecision.act("查库", new ToolCall(KB, "{\"q\":\"a\"}", null)));

            RecordingListener listener = new RecordingListener();
            assertThatThrownBy(() -> withListener(registry, listener).run(REQUEST, model))
                    .isInstanceOf(AgentException.class);

            assertThat(listener.events).as("没有 finish：这次运行没有正常结束").doesNotContain("finish:FINAL_ANSWER");
            assertThat(listener.events).contains("round:1");
        }
    }

    @Nested
    @DisplayName("循环检测")
    class LoopDetection {

        @Test
        @DisplayName("重复调用被拦下且不真的执行工具，但给模型一次改路的机会")
        void repeatIsBlockedButLoopContinues() {
            ToolRegistry registry = new ToolRegistry();
            AtomicInteger calls = new AtomicInteger();
            registry.register(tool("kb-local", KB, 10), args -> {
                calls.incrementAndGet();
                return "结果";
            });

            ToolCall sameCall = new ToolCall(KB, "{\"q\":\"订单号\"}", null);
            ScriptedModel model = new ScriptedModel(
                    ModelDecision.act("查库", sameCall),
                    ModelDecision.act("再查一次", sameCall),
                    ModelDecision.answer("不重复了", ANSWER));

            AgentRun run = orchestrator(registry).run(REQUEST, model);

            assertThat(calls).as("相同参数只应真正执行一次").hasValue(1);
            assertThat(run.reason()).isEqualTo(AgentRun.TerminationReason.FINAL_ANSWER);
            assertThat(run.steps()).hasSize(2);
            assertThat(run.steps().get(1).repeatDetected()).isTrue();
            assertThat(run.steps().get(1).observation()).contains("重复调用");
            assertThat(run.toolCallCount()).as("被拦下的不算有效调用").isEqualTo(1);
        }

        @Test
        @DisplayName("参数里的空白差异不影响重复判定")
        void fingerprintIgnoresWhitespace() {
            ToolRegistry registry = new ToolRegistry();
            AtomicInteger calls = new AtomicInteger();
            registry.register(tool("kb-local", KB, 10), args -> {
                calls.incrementAndGet();
                return "结果";
            });

            ScriptedModel model = new ScriptedModel(
                    ModelDecision.act("查库", new ToolCall(KB, "{\"q\": \"订单号\"}", null)),
                    ModelDecision.act("再查", new ToolCall(KB, "{\"q\":\"订单号\"}", null)),
                    ModelDecision.answer("停", ANSWER));

            orchestrator(registry).run(REQUEST, model);

            assertThat(calls).as("空白不同但语义相同的参数应被识别为重复").hasValue(1);
        }

        @Test
        @DisplayName("超过容忍次数就熔断，避免无限循环烧配额")
        void loopDetectedAfterTolerance() {
            ToolRegistry registry = new ToolRegistry();
            AtomicInteger calls = new AtomicInteger();
            registry.register(tool("kb-local", KB, 10), args -> {
                calls.incrementAndGet();
                return "空结果";
            });

            ToolCall sameCall = new ToolCall(KB, "{\"q\":\"订单号\"}", null);
            ScriptedModel model = new ScriptedModel(
                    ModelDecision.act("查", sameCall),
                    ModelDecision.act("再查", sameCall),
                    ModelDecision.act("还查", sameCall),
                    ModelDecision.act("继续查", sameCall));

            AgentRun run = orchestrator(registry, new ReActOptions(6, 12, 1, 60_000L, 4_000))
                    .run(REQUEST, model);

            assertThat(run.reason()).isEqualTo(AgentRun.TerminationReason.LOOP_DETECTED);
            assertThat(calls).as("熔断后不该再有真实调用").hasValue(1);
            assertThat(model.contexts).as("熔断发生在第 3 轮，不该继续问模型").hasSize(3);
        }
    }

    @Nested
    @DisplayName("硬上限")
    class HardLimits {

        @Test
        @DisplayName("达到轮数上限即终止，不给答案")
        void maxRoundsStops() {
            ToolRegistry registry = new ToolRegistry();
            registry.register(tool("kb-local", KB, 10), args -> "结果");

            ScriptedModel model = new ScriptedModel(
                    ModelDecision.act("1", new ToolCall(KB, "{\"q\":\"1\"}", null)),
                    ModelDecision.act("2", new ToolCall(KB, "{\"q\":\"2\"}", null)),
                    ModelDecision.act("3", new ToolCall(KB, "{\"q\":\"3\"}", null)));

            AgentRun run = orchestrator(registry, new ReActOptions(3, 12, 2, 60_000L, 4_000))
                    .run(REQUEST, model);

            assertThat(run.reason()).isEqualTo(AgentRun.TerminationReason.MAX_ROUNDS);
            assertThat(run.rounds()).isEqualTo(3);
            assertThat(run.steps()).hasSize(3);
            assertThat(run.answer()).isNull();
            assertThat(run.succeeded()).isFalse();
        }

        @Test
        @DisplayName("一轮里提交过多工具调用时，超出上限的部分不执行")
        void maxToolCallsStops() {
            ToolRegistry registry = new ToolRegistry();
            AtomicInteger calls = new AtomicInteger();
            registry.register(tool("kb-local", KB, 10), args -> {
                calls.incrementAndGet();
                return "结果";
            });

            ScriptedModel model = new ScriptedModel(new ModelDecision("一次查多个", List.of(
                    new ToolCall(KB, "{\"q\":\"1\"}", null),
                    new ToolCall(KB, "{\"q\":\"2\"}", null),
                    new ToolCall(KB, "{\"q\":\"3\"}", null)), null));

            AgentRun run = orchestrator(registry, new ReActOptions(6, 2, 2, 60_000L, 4_000))
                    .run(REQUEST, model);

            assertThat(run.reason()).isEqualTo(AgentRun.TerminationReason.MAX_TOOL_CALLS);
            assertThat(calls).hasValue(2);
            assertThat(run.steps()).hasSize(2);
        }

        @Test
        @DisplayName("整轮耗时超预算即终止，即使上一轮工具已经产出结果")
        void deadlineStops() {
            ToolRegistry registry = new ToolRegistry();
            registry.register(tool("kb-local", KB, 10), args -> "结果");

            ScriptedModel model = new ScriptedModel(
                    ModelDecision.act("1", new ToolCall(KB, "{\"q\":\"1\"}", null)),
                    ModelDecision.act("2", new ToolCall(KB, "{\"q\":\"2\"}", null)));

            ReActOrchestrator orchestrator = new ReActOrchestrator(
                    registry, new ToolInvoker(registry), null, null,
                    new ReActOptions(6, 12, 2, 2_500L, 4_000),
                    new SteppingClock(0L, 1_000L));

            AgentRun run = orchestrator.run(REQUEST, model);

            assertThat(run.reason()).isEqualTo(AgentRun.TerminationReason.DEADLINE);
            assertThat(run.rounds()).as("超时发生在第 2 轮开始前").isEqualTo(1);
            assertThat(run.steps()).as("已完成的第 1 轮工具记录要保留").hasSize(1);
        }

        @Test
        @DisplayName("观察结果过长被头尾保留式截断，并把这件事标记出来")
        void observationTruncated() {
            ToolRegistry registry = new ToolRegistry();
            registry.register(tool("kb-local", KB, 10), args -> "头".repeat(9_000) + "尾巴结论");

            ScriptedModel model = new ScriptedModel(
                    ModelDecision.act("查库", new ToolCall(KB, "{\"q\":\"a\"}", null)),
                    ModelDecision.answer("读完了", ANSWER));

            AgentRun run = orchestrator(registry, new ReActOptions(6, 12, 2, 60_000L, 1_000))
                    .run(REQUEST, model);

            StepRecord step = run.steps().get(0);
            assertThat(step.observationTruncated()).isTrue();
            assertThat(run.truncated()).isTrue();
            assertThat(step.observation()).contains("已省略").contains("尾巴结论");
            assertThat(step.observation().length()).isLessThan(9_010);
        }
    }

    @Nested
    @DisplayName("模型异常")
    class ModelAnomalies {

        @Test
        @DisplayName("只思考不给动作：识别为 MODEL_STALLED 并用 thought 兜底")
        void modelStalled() {
            ScriptedModel model = new ScriptedModel(
                    new ModelDecision("我需要更多信息才能回答", List.of(), null));

            AgentRun run = orchestrator(new ToolRegistry()).run(REQUEST, model);

            assertThat(run.reason()).isEqualTo(AgentRun.TerminationReason.MODEL_STALLED);
            assertThat(run.answer()).isEqualTo("我需要更多信息才能回答");
            assertThat(run.rounds()).isEqualTo(1);
        }

        @Test
        @DisplayName("模型调用失败：标记 MODEL_ERROR 并保留此前已完成的工具记录")
        void modelErrorKeepsPartialWork() {
            ToolRegistry registry = new ToolRegistry();
            registry.register(tool("kb-local", KB, 10), args -> "已经拿到的结果");

            ScriptedModel model = new ScriptedModel(
                    ModelDecision.act("先查库", new ToolCall(KB, "{\"q\":\"a\"}", null)));

            AgentRun run = orchestrator(registry).run(REQUEST, model);

            assertThat(run.reason()).isEqualTo(AgentRun.TerminationReason.MODEL_ERROR);
            assertThat(run.answer()).isNull();
            assertThat(run.steps()).as("模型挂了也不该丢掉已经跑完的工具结果").hasSize(1);
            assertThat(run.steps().get(0).observation()).isEqualTo("已经拿到的结果");
        }

        @Test
        @DisplayName("模型返回 null 也按 MODEL_ERROR 处理，不会 NPE")
        void nullDecision() {
            AgentRun run = orchestrator(new ToolRegistry())
                    .run(REQUEST, context -> null);

            assertThat(run.reason()).isEqualTo(AgentRun.TerminationReason.MODEL_ERROR);
        }
    }

    @Nested
    @DisplayName("权限与上下文")
    class IsolationAndContext {

        @Test
        @DisplayName("无权限的能力既不写进 prompt，也会在执行前被拦下")
        void toolFilterHidesAndBlocks() {
            ToolRegistry registry = new ToolRegistry();
            AtomicInteger webCalls = new AtomicInteger();
            registry.register(tool("kb-local", KB, 10), args -> "知识库结果");
            registry.register(tool("web-local", WEB, 10), args -> {
                webCalls.incrementAndGet();
                return "联网结果";
            });

            ToolFilter onlyKb = (capability, request) -> KB.equals(capability);
            ScriptedModel model = new ScriptedModel(
                    ModelDecision.act("想联网", new ToolCall(WEB, "{\"q\":\"a\"}", null)),
                    ModelDecision.answer("好吧不联网了", ANSWER));

            ReActOrchestrator orchestrator = new ReActOrchestrator(
                    registry, new ToolInvoker(registry), null, onlyKb, ReActOptions.defaults(), fixedClock());

            AgentRun run = orchestrator.run(REQUEST, model);

            assertThat(model.contexts.get(0).tools())
                    .as("prompt 里不能出现该租户无权使用的能力")
                    .extracting(ToolDescriptor::capability)
                    .containsExactly(KB);

            assertThat(webCalls).as("越权调用绝不能被真的执行").hasValue(0);
            assertThat(run.steps().get(0).failure()).contains("无权调用");
            assertThat(run.steps().get(0).observation()).doesNotContain("不存在");
        }

        @Test
        @DisplayName("★ 同一能力挂多个实现时，prompt 里只出现首选实现")
        void fallbackImplementationsAreNotExposedToTheModel() {
            ToolRegistry registry = new ToolRegistry();
            registry.register(tool("kb-local", KB, 10), args -> "本地结果");
            // 备用实现：priority 更大，正常情况下永远不会被选中
            registry.register(tool("mcp__agenthub-kb__kb_search", KB, 200), args -> "远端结果");

            ScriptedModel model = new ScriptedModel(ModelDecision.answer("ok", ANSWER));
            orchestrator(registry).run(REQUEST, model);

            // 只列一个：模型按"能力"调用，实现是平台内部的事。
            // 把备用实现也列出来，模型就有机会照抄那个名字当能力用，
            // 而 invoke() 是按能力查的 —— 它会直接命中"未注册任何工具的能力"。
            assertThat(model.contexts.get(0).tools())
                    .as("prompt 里的能力清单必须去重，且保留首选实现")
                    .extracting(ToolDescriptor::capability, ToolDescriptor::name)
                    .containsExactly(tuple(KB, "kb-local"));
        }

        @Test
        @DisplayName("上下文提供者给出的记忆与检索片段会进 prompt")
        void contextProviderSupplied() {
            ContextProvider provider = request -> new ContextProvider.ContextBundle(
                    "【历史摘要】用户在给订单系统做重构", List.of("片段A", "片段B"));

            ScriptedModel model = new ScriptedModel(ModelDecision.answer("收到", ANSWER));

            ReActOrchestrator orchestrator = new ReActOrchestrator(
                    new ToolRegistry(), new ToolInvoker(new ToolRegistry()),
                    provider, null, ReActOptions.defaults(), fixedClock());

            AgentRun run = orchestrator.run(REQUEST, model);

            assertThat(run.reason()).isEqualTo(AgentRun.TerminationReason.FINAL_ANSWER);
            assertThat(model.contexts.get(0).memoryContext()).contains("订单系统做重构");
            assertThat(model.contexts.get(0).retrievedSnippets()).containsExactly("片段A", "片段B");

            String prompt = model.contexts.get(0).render();
            assertThat(prompt).contains("【历史对话】").contains("【检索到的知识】").contains("片段B");
        }

        @Test
        @DisplayName("记忆或检索服务抖动时退化成裸问答，而不是整个 Agent 不可用")
        void contextProviderFailureDegrades() {
            ContextProvider broken = request -> {
                throw new IllegalStateException("向量库超时");
            };

            ScriptedModel model = new ScriptedModel(ModelDecision.answer("没有上下文也能答", ANSWER));

            ReActOrchestrator orchestrator = new ReActOrchestrator(
                    new ToolRegistry(), new ToolInvoker(new ToolRegistry()),
                    broken, null, ReActOptions.defaults(), fixedClock());

            AgentRun run = orchestrator.run(REQUEST, model);

            assertThat(run.succeeded()).isTrue();
            assertThat(model.contexts.get(0).memoryContext()).isNull();
            assertThat(model.contexts.get(0).retrievedSnippets()).isEmpty();
        }

        @Test
        @DisplayName("prompt 骨架包含能力清单、问题原文与输出格式要求")
        void renderedPromptIsSelfContained() {
            ToolRegistry registry = new ToolRegistry();
            registry.register(tool("kb-local", KB, 10), args -> "结果");

            ScriptedModel model = new ScriptedModel(ModelDecision.answer("ok", ANSWER));
            orchestrator(registry).run(REQUEST, model);

            String prompt = model.contexts.get(0).render();

            assertThat(prompt)
                    .contains("【可用能力】")
                    .contains(KB)
                    .contains("kb-local")
                    .contains("【本轮用户问题】")
                    .contains(REQUEST.question())
                    .contains("\"toolCalls\"");
        }

        @Test
        @DisplayName("入参非法直接抛，不做静默兜底")
        void rejectsInvalidArguments() {
            ReActOrchestrator orchestrator = orchestrator(new ToolRegistry());
            ScriptedModel model = new ScriptedModel(ModelDecision.answer("x", ANSWER));

            assertThatThrownBy(() -> orchestrator.run(null, model))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> orchestrator.run(REQUEST, null))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
