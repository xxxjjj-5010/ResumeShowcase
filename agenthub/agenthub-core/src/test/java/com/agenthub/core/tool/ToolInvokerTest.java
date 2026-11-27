package com.agenthub.core.tool;

import com.agenthub.common.exception.AgentErrorCode;
import com.agenthub.common.exception.AgentException;
import com.agenthub.core.tool.ToolDescriptor.ToolSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("ToolInvoker 能力级降级调用器")
class ToolInvokerTest {

    private static final String CAP = "web.search";

    /** 虚拟线程池：超时用例需要真实并发，虚拟线程的创建成本足够低。 */
    private static final ExecutorService EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();

    @AfterAll
    static void shutdown() {
        EXECUTOR.shutdownNow();
    }

    private static ToolDescriptor desc(String name, int priority, long timeoutMillis) {
        return new ToolDescriptor(name, CAP, "测试能力", "{}", ToolSource.LOCAL, timeoutMillis, priority);
    }

    /** 可拨动的毫秒时钟。 */
    private static final class FakeClock implements java.util.function.LongSupplier {

        private final AtomicLong now = new AtomicLong(1_000_000L);

        @Override
        public long getAsLong() {
            return now.get();
        }

        void advance(long ms) {
            now.addAndGet(ms);
        }
    }

    private static ToolInvoker invoker(ToolRegistry registry) {
        return new ToolInvoker(registry, EXECUTOR, 3, 30_000L, new FakeClock());
    }

    private static ToolInvoker invoker(ToolRegistry registry, FakeClock clock) {
        return new ToolInvoker(registry, EXECUTOR, 3, 30_000L, clock);
    }

    @Nested
    @DisplayName("按 priority 降级")
    class Fallback {

        @Test
        @DisplayName("首选成功时不碰备用实现，且不标记降级")
        void primaryWins() {
            ToolRegistry registry = new ToolRegistry();
            AtomicInteger backupCalls = new AtomicInteger();
            registry.register(desc("primary", 10, 1_000), args -> "primary-ok");
            registry.register(desc("backup", 20, 1_000), args -> {
                backupCalls.incrementAndGet();
                return "backup-ok";
            });

            ToolInvoker.ToolInvocation result = invoker(registry).invoke(CAP, "{}");

            assertThat(result.toolName()).isEqualTo("primary");
            assertThat(result.output()).isEqualTo("primary-ok");
            assertThat(result.attempts()).isEqualTo(1);
            assertThat(result.degraded()).isFalse();
            assertThat(result.failures()).isEmpty();
            assertThat(backupCalls).as("首选成功就不该调用备用实现").hasValue(0);
        }

        @Test
        @DisplayName("首选抛异常时自动降级，并记录失败轨迹")
        void degradeOnException() {
            ToolRegistry registry = new ToolRegistry();
            registry.register(desc("primary", 10, 1_000), args -> {
                throw new IllegalStateException("MCP 服务端 500");
            });
            registry.register(desc("backup", 20, 1_000), args -> "backup-ok");

            ToolInvoker.ToolInvocation result = invoker(registry).invoke(CAP, "{}");

            assertThat(result.toolName()).isEqualTo("backup");
            assertThat(result.attempts()).isEqualTo(2);
            assertThat(result.degraded()).isTrue();
            assertThat(result.failures()).hasSize(1);
            assertThat(result.failures().get(0).toolName()).isEqualTo("primary");
            assertThat(result.failures().get(0).reason()).isEqualTo(ToolInvoker.FailureReason.ERROR);
            assertThat(result.failures().get(0).detail()).contains("MCP 服务端 500");
        }

        @Test
        @DisplayName("降级链按 priority 升序尝试，与注册顺序无关")
        void followsPriorityNotRegistrationOrder() {
            // 注册顺序刻意打乱成 third -> first -> second
            ToolRegistry registry = new ToolRegistry();
            registry.register(desc("third", 30, 1_000), args -> {
                throw new IllegalStateException("third down");
            });
            registry.register(desc("first", 10, 1_000), args -> {
                throw new IllegalStateException("first down");
            });
            registry.register(desc("second", 20, 1_000), args -> {
                throw new IllegalStateException("second down");
            });

            // 三个都让它失败：只有全挂时才能从轨迹里读到完整的尝试顺序。
            // 若让中间某个成功，链就断在那里，后面的顺序压根无从验证。
            assertThatThrownBy(() -> invoker(registry).invoke(CAP, "{}"))
                    .isInstanceOf(AgentException.class)
                    .hasMessageContaining("first[ERROR] -> second[ERROR] -> third[ERROR]");
        }

        @Test
        @DisplayName("全部实现失败时抛可重试异常，异常里带完整轨迹")
        void allFailedIsRetryable() {
            ToolRegistry registry = new ToolRegistry();
            registry.register(desc("a", 10, 1_000), args -> {
                throw new IllegalStateException("a down");
            });
            registry.register(desc("b", 20, 1_000), args -> {
                throw new IllegalStateException("b down");
            });

            assertThatThrownBy(() -> invoker(registry).invoke(CAP, "{}"))
                    .isInstanceOf(AgentException.class)
                    .satisfies(e -> {
                        AgentException ae = (AgentException) e;
                        assertThat(ae.getCode()).isEqualTo(AgentErrorCode.TOOL_ALL_DEGRADED.getCode());
                        assertThat(ae.isRetryable()).isTrue();
                        assertThat(ae.getMessage()).contains("a[ERROR] -> b[ERROR]");
                        // 轨迹行只给实现名和分类；底层原因必须也在消息里，
                        // 因为这条消息会被 ReAct 原样回喂给模型，是它自纠的唯一依据
                        assertThat(ae.getMessage()).contains("a down").contains("b down");
                        assertThat(ae.getCause()).isInstanceOf(IllegalStateException.class);
                    });
        }

        @Test
        @DisplayName("能力未注册任何实现时立即报参数错误，不静默返回空")
        void unknownCapability() {
            assertThatThrownBy(() -> invoker(new ToolRegistry()).invoke(CAP, "{}"))
                    .isInstanceOf(AgentException.class)
                    .satisfies(e -> assertThat(((AgentException) e).getCode())
                            .isEqualTo(AgentErrorCode.PARAM_INVALID.getCode()));
        }
    }

    @Nested
    @DisplayName("超时硬切")
    class Timeout {

        @Test
        @DisplayName("首选超时后降级，失败原因标记为 TIMEOUT 而不是 ERROR")
        void timeoutDegrades() {
            ToolRegistry registry = new ToolRegistry();
            registry.register(desc("slow", 10, 60L), args -> {
                Thread.sleep(2_000L);
                return "slow-result";
            });
            registry.register(desc("fast", 20, 1_000), args -> "fast-result");

            ToolInvoker.ToolInvocation result = invoker(registry).invoke(CAP, "{}");

            assertThat(result.toolName()).isEqualTo("fast");
            assertThat(result.failures()).hasSize(1);
            assertThat(result.failures().get(0).reason()).isEqualTo(ToolInvoker.FailureReason.TIMEOUT);
            assertThat(result.failures().get(0).detail()).contains("上限 60ms");
        }

        @Test
        @DisplayName("全部超时也走可重试异常，不会挂住调用线程")
        void allTimeout() {
            ToolRegistry registry = new ToolRegistry();
            registry.register(desc("slow1", 10, 40L), args -> {
                Thread.sleep(2_000L);
                return "x";
            });
            registry.register(desc("slow2", 20, 40L), args -> {
                Thread.sleep(2_000L);
                return "y";
            });

            long start = System.nanoTime();
            assertThatThrownBy(() -> invoker(registry).invoke(CAP, "{}"))
                    .isInstanceOf(AgentException.class);
            long costMs = (System.nanoTime() - start) / 1_000_000L;

            // 两个实现各 40ms 上限，总耗时必须远小于 2s —— 证明 Future 真的被取消了
            assertThat(costMs).as("总耗时不应接近被调用的 sleep 时长").isLessThan(1_500L);
        }
    }

    @Nested
    @DisplayName("连续失败熔断")
    class CircuitBreaker {

        @Test
        @DisplayName("连续失败 3 次后熔断，第 4 次不再真正发起调用")
        void opensAfterThreshold() {
            ToolRegistry registry = new ToolRegistry();
            AtomicInteger calls = new AtomicInteger();
            registry.register(desc("flaky", 10, 1_000), args -> {
                calls.incrementAndGet();
                throw new IllegalStateException("down");
            });

            ToolInvoker invoker = invoker(registry);
            for (int i = 0; i < 3; i++) {
                assertThatThrownBy(() -> invoker.invoke(CAP, "{}")).isInstanceOf(AgentException.class);
            }
            assertThat(calls).as("前 3 次是真实调用").hasValue(3);
            assertThat(invoker.consecutiveFailures("flaky")).isEqualTo(3);

            assertThatThrownBy(() -> invoker.invoke(CAP, "{}"))
                    .isInstanceOf(AgentException.class)
                    .hasMessageContaining("尝试 0 次");

            assertThat(calls).as("熔断后不该再发起真实调用").hasValue(3);
        }

        @Test
        @DisplayName("熔断轨迹里记录 CIRCUIT_OPEN，且不消耗耗时")
        void circuitOpenIsRecordedAndFree() {
            ToolRegistry registry = new ToolRegistry();
            registry.register(desc("dead", 10, 5_000L), args -> {
                throw new IllegalStateException("down");
            });
            registry.register(desc("alive", 20, 1_000), args -> "alive-ok");

            ToolInvoker invoker = invoker(registry);
            // 前 3 次：dead 真实失败 3 次把熔断打开。每次都被 alive 兜住，
            // 所以这里 invoke 是<b>成功返回</b>的 —— 兜底成功不等于没失败过，
            // 熔断计数看的正是被兜住的那一侧。
            for (int i = 0; i < 3; i++) {
                ToolInvoker.ToolInvocation warm = invoker.invoke(CAP, "{}");
                assertThat(warm.toolName()).isEqualTo("alive");
                assertThat(warm.degraded()).isTrue();
                assertThat(invoker.consecutiveFailures("dead")).isEqualTo(i + 1);
            }

            ToolInvoker.ToolInvocation result = invoker.invoke(CAP, "{}");

            assertThat(result.toolName()).isEqualTo("alive");
            assertThat(result.attempts()).as("熔断的实现不计入尝试次数").isEqualTo(1);
            assertThat(result.failures()).hasSize(1);
            assertThat(result.failures().get(0).reason()).isEqualTo(ToolInvoker.FailureReason.CIRCUIT_OPEN);
            assertThat(result.failures().get(0).costMillis()).isZero();
        }

        @Test
        @DisplayName("冷却期结束后放行试探（半开），成功则清零计数")
        void halfOpenRecovers() {
            ToolRegistry registry = new ToolRegistry();
            AtomicInteger calls = new AtomicInteger();
            AtomicLong failUntil = new AtomicLong(3);
            registry.register(desc("recovering", 10, 1_000), args -> {
                int n = calls.incrementAndGet();
                if (n <= failUntil.get()) {
                    throw new IllegalStateException("still down");
                }
                return "recovered";
            });

            FakeClock clock = new FakeClock();
            ToolInvoker invoker = invoker(registry, clock);
            for (int i = 0; i < 3; i++) {
                assertThatThrownBy(() -> invoker.invoke(CAP, "{}")).isInstanceOf(AgentException.class);
            }
            assertThat(calls).hasValue(3);

            // 冷却期内：跳过
            assertThatThrownBy(() -> invoker.invoke(CAP, "{}")).isInstanceOf(AgentException.class);
            assertThat(calls).hasValue(3);

            // 冷却期过后：真的去试探，且这次成功
            clock.advance(30_001L);
            ToolInvoker.ToolInvocation result = invoker.invoke(CAP, "{}");

            assertThat(result.toolName()).isEqualTo("recovering");
            assertThat(result.output()).isEqualTo("recovered");
            assertThat(calls).hasValue(4);
            assertThat(invoker.consecutiveFailures("recovering")).as("成功后计数清零").isZero();
        }

        @Test
        @DisplayName("一次成功会把连续失败计数清零，偶发抖动不会累积成熔断")
        void successResetsCounter() {
            ToolRegistry registry = new ToolRegistry();
            AtomicInteger calls = new AtomicInteger();
            registry.register(desc("jittery", 10, 1_000), args -> {
                if (calls.incrementAndGet() % 2 == 1) {
                    throw new IllegalStateException("偶发失败");
                }
                return "ok";
            });

            ToolInvoker invoker = invoker(registry);
            // 奇数次调用本来就该失败（这是本用例的<b>前提</b>，不是被测行为），
            // 真正要验的是：成功那一次会把计数清零，于是连续失败永远攒不到 3 次。
            int failed = 0;
            for (int i = 0; i < 6; i++) {
                try {
                    assertThat(invoker.invoke(CAP, "{}").output()).isEqualTo("ok");
                } catch (AgentException e) {
                    failed++;
                }
            }

            assertThat(failed).as("只有唯一实现，抖动时没有兜底可用").isEqualTo(3);
            assertThat(calls).as("6 次全部真实执行过，没有一次被熔断短路").hasValue(6);
            assertThat(invoker.consecutiveFailures("jittery")).as("最后一次是成功，计数归零").isZero();
        }
    }

    @Nested
    @DisplayName("按名调用（不做降级）")
    class ByName {

        @Test
        @DisplayName("具名调用失败直接抛，不会偷偷换成别的实现")
        void noSilentFallback() {
            ToolRegistry registry = new ToolRegistry();
            registry.register(desc("only", 10, 1_000), args -> {
                throw new IllegalStateException("down");
            });
            registry.register(desc("other", 20, 1_000), args -> "other-ok");

            assertThatThrownBy(() -> invoker(registry).invokeByName("only", "{}"))
                    .isInstanceOf(AgentException.class);
        }

        @Test
        @DisplayName("具名调用未注册的工具直接报错")
        void unknownName() {
            assertThatThrownBy(() -> invoker(new ToolRegistry()).invokeByName("nope", "{}"))
                    .isInstanceOf(AgentException.class)
                    .hasMessageContaining("工具未注册");
        }
    }

    @Nested
    @DisplayName("调用方取消")
    class Cancellation {

        @Test
        @DisplayName("调用方线程被中断时抛 REQUEST_CANCELLED，且不计入熔断")
        void interruptIsNotAToolFailure() throws Exception {
            ToolRegistry registry = new ToolRegistry();
            CountDownLatch entered = new CountDownLatch(1);
            registry.register(desc("slow", 10, 60_000L), args -> {
                entered.countDown();
                Thread.sleep(60_000L);
                return "never";
            });

            ToolInvoker invoker = invoker(registry);
            AtomicReference<Throwable> caught = new AtomicReference<>();

            Thread caller = Thread.ofVirtual().start(() -> {
                try {
                    invoker.invoke(CAP, "{}");
                } catch (Throwable t) {
                    caught.set(t);
                }
            });

            assertThat(entered.await(5, TimeUnit.SECONDS)).as("工具已开始执行").isTrue();
            caller.interrupt();
            caller.join(5_000);
            assertThat(caught.get()).as("取消必须抛出来，不能被吞成普通失败").isNotNull();

            assertThat(caught.get()).isInstanceOf(AgentException.class);
            assertThat(((AgentException) caught.get()).getCode())
                    .isEqualTo(AgentErrorCode.REQUEST_CANCELLED.getCode());
            assertThat(invoker.consecutiveFailures("slow"))
                    .as("中断源于调用方取消，不该把健康工具打成冷却")
                    .isZero();
        }
    }

    @Nested
    @DisplayName("调用方责任的失败")
    class CallerFault {

        @Test
        @DisplayName("越权失败原样上抛，不计熔断，也不去试备用实现")
        void callerFaultIsNotAToolFailure() {
            ToolRegistry registry = new ToolRegistry();
            AtomicInteger backupCalls = new AtomicInteger();
            registry.register(desc("needs-tenant", 10, 1_000), args -> {
                throw AgentException.of(AgentErrorCode.AUTH_REQUIRED, "缺少租户上下文");
            });
            registry.register(desc("backup", 20, 1_000), args -> {
                backupCalls.incrementAndGet();
                return "backup-ok";
            });

            ToolInvoker invoker = invoker(registry);

            // 连续 5 次（远超熔断阈值 3）：错误码必须始终是 A0401，而不是被包成 B0101。
            // 这条断言在防的是"接口层把 401 当 5xx 返回" —— 上一版正是这么错的。
            for (int i = 0; i < 5; i++) {
                assertThatThrownBy(() -> invoker.invoke(CAP, "{}"))
                        .isInstanceOf(AgentException.class)
                        .satisfies(e -> {
                            AgentException ae = (AgentException) e;
                            assertThat(ae.getCode()).isEqualTo(AgentErrorCode.AUTH_REQUIRED.getCode());
                            assertThat(ae.isCallerFault()).isTrue();
                            assertThat(ae.getMessage()).contains("缺少租户上下文");
                        });
            }

            assertThat(invoker.consecutiveFailures("needs-tenant"))
                    .as("调用方的错不该记在实现头上，否则几个无租户请求就能把健康工具打成冷却")
                    .isZero();
            assertThat(backupCalls)
                    .as("换实现不能把越权请求变成合法请求；跨进程的备用实现甚至可能不校验租户")
                    .hasValue(0);
        }

        @Test
        @DisplayName("参数非法同样快速失败，且不在熔断阈值处退化成 TOOL_ALL_DEGRADED")
        void paramInvalidStopsTheChain() {
            ToolRegistry registry = new ToolRegistry();
            registry.register(desc("strict", 10, 1_000), args -> {
                throw AgentException.of(AgentErrorCode.PARAM_INVALID, "缺少必填字段 q");
            });
            registry.register(desc("lenient", 20, 1_000), args -> "lenient-ok");

            ToolInvoker invoker = invoker(registry);
            // 先跑满熔断阈值，再验一次：计数不该被这次的调用推上去
            for (int i = 0; i < 4; i++) {
                assertThatThrownBy(() -> invoker.invoke(CAP, "{}"))
                        .isInstanceOf(AgentException.class)
                        .hasMessageContaining("缺少必填字段 q");
            }

            assertThat(invoker.consecutiveFailures("strict")).isZero();
        }

        @Test
        @DisplayName("系统侧异常仍然照常降级 —— 上一条不能把真正的故障也放掉")
        void systemFaultStillDegrades() {
            ToolRegistry registry = new ToolRegistry();
            registry.register(desc("broken", 10, 1_000), args -> {
                // B 段：系统责任，必须降级到备用实现
                throw AgentException.of(AgentErrorCode.VECTOR_STORE_ERROR, "向量库连接超时");
            });
            registry.register(desc("healthy", 20, 1_000), args -> "ok-from-healthy");

            ToolInvoker invoker = invoker(registry);
            ToolInvoker.ToolInvocation result = invoker.invoke(CAP, "{}");

            assertThat(result.toolName()).isEqualTo("healthy");
            assertThat(result.degraded()).isTrue();
            assertThat(invoker.consecutiveFailures("broken")).as("系统侧失败要计入熔断").isEqualTo(1);
        }
    }

    @Nested
    @DisplayName("注册中心自身的约束")
    class RegistryRules {

        @Test
        @DisplayName("同名工具重复注册直接炸，不静默覆盖")
        void duplicateNameRejected() {
            ToolRegistry registry = new ToolRegistry();
            registry.register(desc("dup", 10, 1_000), args -> "a");

            assertThatThrownBy(() -> registry.register(desc("dup", 20, 1_000), args -> "b"))
                    .isInstanceOf(AgentException.class)
                    .hasMessageContaining("工具名重复注册");
        }

        @Test
        @DisplayName("按能力查询返回确定顺序，且外部改动不影响注册中心")
        void capabilityQueryIsStableAndImmutable() {
            ToolRegistry registry = new ToolRegistry();
            registry.register(desc("c", 30, 1_000), args -> "c");
            registry.register(desc("a", 10, 1_000), args -> "a");
            registry.register(desc("b", 20, 1_000), args -> "b");

            List<ToolRegistry.RegisteredTool> first = registry.byCapability(CAP);
            List<ToolRegistry.RegisteredTool> second = registry.byCapability(CAP);

            assertThat(first).extracting(t -> t.descriptor().name()).containsExactly("a", "b", "c");
            assertThat(second).extracting(t -> t.descriptor().name()).containsExactly("a", "b", "c");
            assertThatThrownBy(() -> first.add(null)).isInstanceOf(UnsupportedOperationException.class);
        }
    }
}
