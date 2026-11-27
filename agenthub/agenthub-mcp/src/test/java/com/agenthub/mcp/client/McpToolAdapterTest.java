package com.agenthub.mcp.client;

import com.agenthub.common.exception.AgentErrorCode;
import com.agenthub.common.exception.AgentException;
import com.agenthub.mcp.protocol.McpJsonRpc;
import com.agenthub.mcp.server.McpServerInfo;
import com.agenthub.mcp.server.McpServerSession;
import com.agenthub.mcp.support.FakeCatalog;
import com.agenthub.mcp.support.InMemoryDuplexChannel;
import com.agenthub.mcp.support.McpTestSupport;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 把远端 MCP 工具包成平台工具执行体时，权限上下文到底怎么走。
 *
 * <p>这些用例共同守护一条硬约束：<b>谁能看什么，其输入不能来自模型。</b>
 */
class McpToolAdapterTest {

    private static final String TENANT = "tenant-a";

    private static McpServerSession server(FakeCatalog catalog) {
        return new McpServerSession(new McpServerInfo("agenthub-kb", "1.0.0"), catalog);
    }

    private static FakeCatalog kbCatalog() {
        return new FakeCatalog().add("kb_search", "kb.search", "{\"total\":2}");
    }

    private static McpClient handshaken(FakeCatalog catalog) {
        McpClient client = new McpClient(new InMemoryDuplexChannel(server(catalog)));
        client.initialize();
        return client;
    }

    @Test
    @DisplayName("正常路径：租户进 _meta，参数只带模型给的内容")
    void tenantGoesToMetaArgumentsStayClean() throws Exception {
        FakeCatalog catalog = kbCatalog();
        McpToolAdapter adapter = new McpToolAdapter(handshaken(catalog), "kb_search", () -> TENANT);

        String output = adapter.handle("{\"q\":\"住宿费上限\"}");

        assertThat(output).isEqualTo("{\"total\":2}");
        assertThat(catalog.calls).containsExactly("kb_search|{\"q\":\"住宿费上限\"}|" + TENANT);
    }

    @Test
    @DisplayName("没有租户上下文：本地就 fail-closed，一个字节都不发出去")
    void missingTenantFailsClosedWithoutTouchingTheRemote() {
        FakeCatalog catalog = kbCatalog();
        McpToolAdapter adapter = new McpToolAdapter(handshaken(catalog), "kb_search", () -> null);

        assertThatThrownBy(() -> adapter.handle("{\"q\":\"报销\"}"))
                .isInstanceOfSatisfying(AgentException.class, ex -> {
                    assertThat(ex.getCode()).isEqualTo(AgentErrorCode.AUTH_REQUIRED.getCode());
                    // 必须算调用方责任：否则一批没有租户的请求就能把健康的远端工具打成冷却
                    assertThat(ex.isCallerFault()).isTrue();
                });
        assertThat(catalog.calls).as("没有租户时不得触碰远端工具").isEmpty();
    }

    @Test
    @DisplayName("模型把 tenantId 塞进参数：明确拒绝，不是静默剥掉")
    void tenantIdInsideArgumentsIsRefusedRatherThanStripped() {
        FakeCatalog catalog = kbCatalog();
        AtomicReference<String> tenant = new AtomicReference<>(TENANT);
        McpToolAdapter adapter = new McpToolAdapter(handshaken(catalog), "kb_search", tenant::get);

        assertThatThrownBy(() -> adapter.handle("{\"q\":\"报销\",\"tenantId\":\"tenant-b\"}"))
                .isInstanceOfSatisfying(AgentException.class, ex -> {
                    assertThat(ex.getCode()).isEqualTo(AgentErrorCode.AUTH_FORBIDDEN.getCode());
                    assertThat(ex.isCallerFault()).isTrue();
                });
        // 静默剥掉会让一次提示注入尝试消失在一行正常的调用日志里
        assertThat(catalog.calls).isEmpty();
    }

    @Test
    @DisplayName("远端回 isError:true：包成可重试的第三方失败，交给降级链继续走")
    void remoteIsErrorBecomesRetryableThirdPartyFailure() {
        FakeCatalog catalog = kbCatalog().failWith("kb_search",
                AgentException.retryable(AgentErrorCode.MCP_TOOL_FAILED, "远端检索超时", null));
        McpToolAdapter adapter = new McpToolAdapter(handshaken(catalog), "kb_search", () -> TENANT);

        assertThatThrownBy(() -> adapter.handle("{\"q\":\"报销\"}"))
                .isInstanceOfSatisfying(AgentException.class, ex -> {
                    assertThat(ex.getCode()).isEqualTo(AgentErrorCode.MCP_TOOL_FAILED.getCode());
                    assertThat(ex.isCallerFault()).isFalse();
                    assertThat(ex.isRetryable()).isTrue();
                });
    }

    @Test
    @DisplayName("参数不是合法 JSON：算调用方责任，不让远端背锅")
    void malformedArgumentsAreCallerFault() {
        FakeCatalog catalog = kbCatalog();
        McpToolAdapter adapter = new McpToolAdapter(handshaken(catalog), "kb_search", () -> TENANT);

        assertThatThrownBy(() -> adapter.handle("{这不是 JSON"))
                .isInstanceOfSatisfying(AgentException.class, ex -> {
                    assertThat(ex.getCode()).isEqualTo(AgentErrorCode.PARAM_INVALID.getCode());
                    assertThat(ex.isCallerFault()).isTrue();
                });
        assertThat(catalog.calls).isEmpty();
    }

    @Test
    @DisplayName("参数为空时按空对象发出，不报错")
    void blankArgumentsBecomeEmptyObject() throws Exception {
        FakeCatalog catalog = kbCatalog();
        McpToolAdapter adapter = new McpToolAdapter(handshaken(catalog), "kb_search", () -> TENANT);

        adapter.handle(null);

        assertThat(catalog.calls).containsExactly("kb_search|{}|" + TENANT);
    }

    @Test
    @DisplayName("租户线程本地变量在工具线程上取得到（可继承 + 虚拟线程）")
    void tenantSupplierIsReadAtCallTimeNotAtConstruction() throws Exception {
        FakeCatalog catalog = kbCatalog();
        AtomicReference<String> tenant = new AtomicReference<>("tenant-a");
        McpToolAdapter adapter = new McpToolAdapter(handshaken(catalog), "kb_search", tenant::get);

        adapter.handle("{\"q\":\"甲\"}");
        tenant.set("tenant-b");
        adapter.handle("{\"q\":\"乙\"}");

        // 每次调用都重新读，而不是构造时快照一次 —— 否则一个长驻的工具实例会永远用第一个租户的身份
        assertThat(catalog.calls).containsExactly(
                "kb_search|{\"q\":\"甲\"}|tenant-a",
                "kb_search|{\"q\":\"乙\"}|tenant-b");
    }

    @Test
    @DisplayName("构造参数非法时立即失败")
    void constructorRejectsBadArguments() {
        McpClient client = handshaken(kbCatalog());
        assertThatThrownBy(() -> new McpToolAdapter(null, "kb_search", () -> TENANT))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new McpToolAdapter(client, "  ", () -> TENANT))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("远端工具名原样使用，不加平台侧前缀（前缀是注册中心的事）")
    void remoteToolNameIsPassedThrough() throws Exception {
        FakeCatalog catalog = kbCatalog();
        InMemoryDuplexChannel channel = new InMemoryDuplexChannel(server(catalog));
        McpClient client = new McpClient(channel);
        client.initialize();
        McpToolAdapter adapter = new McpToolAdapter(client, "kb_search", () -> TENANT);

        adapter.handle("{\"q\":\"x\"}");

        ObjectNode lastRequest = McpTestSupport.json(channel.outbound().get(channel.outbound().size() - 1));
        assertThat(lastRequest.path("params").path("name").asText()).isEqualTo("kb_search");
    }

    @Test
    @DisplayName("adapter 的租户字段名与协议层常量一致")
    void tenantFieldNameMatchesProtocol() {
        assertThat(McpToolAdapter.TENANT_META_FIELD)
                .isEqualTo(McpServerSession.TENANT_META_FIELD);
        assertThat(McpJsonRpc.DATA_AGENT_CODE).isEqualTo("agentCode");
    }
}
