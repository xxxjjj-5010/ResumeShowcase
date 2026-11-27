package com.agenthub.mcp.client;

import com.agenthub.common.exception.AgentErrorCode;
import com.agenthub.common.exception.AgentException;
import com.agenthub.core.tool.ToolDescriptor;
import com.agenthub.core.tool.ToolInvoker;
import com.agenthub.core.tool.ToolRegistry;
import com.agenthub.mcp.server.McpServerInfo;
import com.agenthub.mcp.server.McpServerSession;
import com.agenthub.mcp.support.FakeCatalog;
import com.agenthub.mcp.support.InMemoryDuplexChannel;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.Executors;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 接入远端工具时，注册中心里的形状对不对，以及最关键的一条：
 * <b>同一个能力下的本地实现与远端实现，是否真的组成了能走通的降级链。</b>
 *
 * <p>这条链路是"双向工具治理"的全部意义所在。它在纸面上很容易讲，
 * 但接不上的方式有很多：能力标识没映射、优先级写反、名字撞了被拒、
 * 租户没传过去在远端被拒……每一种都表现为"接进来了但从来不用"，
 * 没有任何报错。所以这里用一个端到端的断言把它钉死。
 */
class McpToolRegistrarTest {

    private static final String SCHEMA = """
            {"type":"object","properties":{"q":{"type":"string"}},"required":["q"]}
            """;

    private static final String CAPABILITY = "kb.search";

    /** 远端工具名 → 平台能力。不认识的返回 null = 不接入。 */
    private static final Function<String, String> MAPPER =
            name -> "kb_search".equals(name) ? CAPABILITY : null;

    private static McpClient client(FakeCatalog catalog) {
        McpClient client = new McpClient(new InMemoryDuplexChannel(
                new McpServerSession(new McpServerInfo("agenthub-kb", "1.0.0"), catalog)));
        client.initialize();
        return client;
    }

    private static FakeCatalog kbCatalog(String output) {
        return new FakeCatalog().add("kb_search", CAPABILITY, SCHEMA, output);
    }

    private static ToolInvoker invoker(ToolRegistry registry) {
        return new ToolInvoker(registry, Executors.newVirtualThreadPerTaskExecutor(), 3, 30_000L,
                System::currentTimeMillis);
    }

    @Test
    @DisplayName("接入后的名字带命名空间前缀、能力按映射表、优先级排在本地之后")
    void registrationShapeIsCorrect() {
        ToolRegistry registry = new ToolRegistry();
        McpToolRegistrar.register(registry, client(kbCatalog("{\"total\":1}")), "agenthub-kb",
                MAPPER, () -> "tenant-a", List.of());

        ToolDescriptor descriptor = registry.byName("mcp__agenthub-kb__kb_search").orElseThrow().descriptor();
        assertThat(descriptor.capability()).isEqualTo(CAPABILITY);
        assertThat(descriptor.source()).isEqualTo(ToolDescriptor.ToolSource.MCP);
        assertThat(descriptor.source().isRemote()).isTrue();
        // 优先级必须大于本地实现的 100，否则远端会被优先选中 —— 本来是备用的东西变成了首选
        assertThat(descriptor.priority()).isGreaterThan(100);
        assertThat(descriptor.timeoutMillis()).isGreaterThanOrEqualTo(3_000L);
        assertThat(descriptor.inputSchema()).contains("\"required\"");
    }

    @Test
    @DisplayName("能力映射表里没有的远端工具：不接入，避免污染能力清单")
    void unmappedRemoteToolsAreSkipped() {
        FakeCatalog catalog = kbCatalog("{}").add("internal_debug", "internal.debug", "{}");
        ToolRegistry registry = new ToolRegistry();

        List<McpToolRegistrar.Registration> registered = McpToolRegistrar.register(
                registry, client(catalog), "agenthub-kb", MAPPER, () -> "tenant-a", List.of());

        assertThat(registered).hasSize(1);
        assertThat(registry.byName("mcp__agenthub-kb__internal_debug")).isEmpty();
    }

    @Test
    @DisplayName("allowList 只放行指定工具")
    void allowListIsHonoured() {
        FakeCatalog catalog = kbCatalog("{}").add("other", "kb.search", "{}");
        ToolRegistry registry = new ToolRegistry();

        List<McpToolRegistrar.Registration> registered = McpToolRegistrar.register(
                registry, client(catalog), "agenthub-kb",
                name -> CAPABILITY, () -> "tenant-a", List.of("kb_search"));

        assertThat(registered).hasSize(1);
        assertThat(registered.get(0).remoteToolName()).isEqualTo("kb_search");
    }

    @Test
    @DisplayName("重复接入是幂等的，而不是启动即炸")
    void reRegistrationIsIdempotent() {
        ToolRegistry registry = new ToolRegistry();
        McpClient client = client(kbCatalog("{}"));

        List<McpToolRegistrar.Registration> first = McpToolRegistrar.register(
                registry, client, "agenthub-kb", MAPPER, () -> "tenant-a", List.of());
        List<McpToolRegistrar.Registration> second = McpToolRegistrar.register(
                registry, client, "agenthub-kb", MAPPER, () -> "tenant-a", List.of());

        assertThat(first).hasSize(1);
        // 注册中心对重名是拒绝而非覆盖，所以这里必须自己判重；重连/重启都会走到这条路径
        assertThat(second).isEmpty();
        assertThat(registry.size()).isEqualTo(1);
    }

    @Test
    @DisplayName("工具名里的非法字符被清洗，保证能进日志与指标标签")
    void toolNamesAreSanitised() throws Exception {
        // 这里不能复用 MAPPER：它只认 "kb_search" 这一个名字，
        // 而本用例的远端工具名本身就是脏的，会被映射函数判成"不接入"，测不到清洗逻辑。
        FakeCatalog catalog = new FakeCatalog().add("kb search/v2", CAPABILITY, SCHEMA, "{}");
        ToolRegistry registry = new ToolRegistry();

        McpToolRegistrar.register(registry, client(catalog), "agent hub", name -> CAPABILITY,
                () -> "tenant-a", List.of());

        ToolRegistry.RegisteredTool tool = registry.byName("mcp__agent_hub__kb_search_v2").orElseThrow();
        tool.handler().handle("{}");

        // 清洗只作用于"对外展示名"：真正发往对端的必须还是原始名，
        // 否则对端会收到一个它不认识的名字，表现为 -32602「未暴露的工具」，
        // 而且这个错误看起来像是对端的问题，排查方向会完全跑偏。
        assertThat(catalog.calls).containsExactly("kb search/v2|{}|tenant-a");
    }

    @Test
    @DisplayName("★ 降级链真的走通了：本地实现失败后落到 MCP 实现，且租户一路传到了对端")
    void degradationChainFallsThroughFromLocalToMcp() {
        FakeCatalog farSide = kbCatalog("{\"total\":7,\"source\":\"mcp\"}");
        ToolRegistry registry = new ToolRegistry();

        // 本地实现：priority 100，刻意做成必失败
        registry.register(new ToolDescriptor("kb-local", CAPABILITY, "本地实现", SCHEMA,
                        ToolDescriptor.ToolSource.LOCAL, 3_000L, 100),
                args -> {
                    throw new IllegalStateException("本地索引正在重建");
                });
        // 远端实现：priority 200，备用
        McpToolRegistrar.register(registry, client(farSide), "agenthub-kb", MAPPER,
                () -> "tenant-a", List.of());

        ToolInvoker.ToolInvocation invocation = invoker(registry).invoke(CAPABILITY, "{\"q\":\"住宿费上限\"}");

        assertThat(invocation.attempts()).isEqualTo(2);
        assertThat(invocation.degraded()).isTrue();
        assertThat(invocation.toolName()).isEqualTo("mcp__agenthub-kb__kb_search");
        assertThat(invocation.source()).isEqualTo(ToolDescriptor.ToolSource.MCP);
        assertThat(invocation.output()).contains("\"total\":7");
        assertThat(invocation.failures()).hasSize(1);
        assertThat(invocation.failures().get(0).toolName()).isEqualTo("kb-local");
        assertThat(invocation.failures().get(0).reason()).isEqualTo(ToolInvoker.FailureReason.ERROR);

        // 最后一公里：租户必须真的到达了对端，否则上面的"成功"在真实场景里会被远端 fail-closed 拒掉
        assertThat(farSide.calls).containsExactly("kb_search|{\"q\":\"住宿费上限\"}|tenant-a");
    }

    @Test
    @DisplayName("★ 调用方责任失败不试备用实现：降级绝不能变成一次越权访问")
    void callerFaultStopsTheChainInsteadOfDegrading() {
        FakeCatalog farSide = kbCatalog("{\"total\":7}");
        ToolRegistry registry = new ToolRegistry();

        registry.register(new ToolDescriptor("kb-local", CAPABILITY, "本地实现", SCHEMA,
                        ToolDescriptor.ToolSource.LOCAL, 3_000L, 100),
                args -> {
                    throw AgentException.of(AgentErrorCode.AUTH_FORBIDDEN, "该租户无权访问此知识库");
                });
        McpToolRegistrar.register(registry, client(farSide), "agenthub-kb", MAPPER,
                () -> "tenant-a", List.of());

        ToolInvoker toolInvoker = invoker(registry);

        assertThatThrownBy(() -> toolInvoker.invoke(CAPABILITY, "{\"q\":\"x\"}"))
                .isInstanceOfSatisfying(AgentException.class, ex -> {
                    // 原样上抛，而不是被包成 TOOL_ALL_DEGRADED
                    assertThat(ex.getCode()).isEqualTo(AgentErrorCode.AUTH_FORBIDDEN.getCode());
                    assertThat(ex.isCallerFault()).isTrue();
                });

        // 本地实现的健康度不能被这次"不该执行的请求"污染
        assertThat(toolInvoker.consecutiveFailures("kb-local")).isZero();
        // 备用实现一次都不能被调用：换实现不可能让越权请求变合法，
        // 而跨进程的备用实现未必做同样的租户校验 —— 降级反而会变成一次越权访问
        assertThat(farSide.calls).as("越权请求不得触发降级").isEmpty();
    }
}
