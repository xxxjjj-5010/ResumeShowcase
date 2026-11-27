package com.agenthub.mcp.client;

import com.agenthub.common.exception.AgentErrorCode;
import com.agenthub.common.exception.AgentException;
import com.agenthub.mcp.protocol.McpJsonRpc;
import com.agenthub.mcp.protocol.McpMethod;
import com.agenthub.mcp.server.McpServerInfo;
import com.agenthub.mcp.server.McpServerSession;
import com.agenthub.mcp.support.FakeCatalog;
import com.agenthub.mcp.support.InMemoryDuplexChannel;
import com.agenthub.mcp.support.McpTestSupport;
import com.agenthub.mcp.support.ScriptedMcpChannel;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 客户端协议行为。这些用例全部走真实的服务端会话（见 {@link InMemoryDuplexChannel}），
 * 所以它们同时也在验证"两侧字段名与错误码语义确实对得上"。
 */
class McpClientTest {

    private static McpServerSession server(FakeCatalog catalog) {
        return new McpServerSession(new McpServerInfo("agenthub-kb", "1.0.0"), catalog);
    }

    private static FakeCatalog kbCatalog() {
        return new FakeCatalog().add("kb_search", "kb.search", "{\"total\":0}");
    }

    @Test
    @DisplayName("握手会补发 notifications/initialized —— 少了它严格的服务端不放行")
    void handshakeSendsInitializedNotification() {
        InMemoryDuplexChannel channel = new InMemoryDuplexChannel(server(kbCatalog()));
        McpClient client = new McpClient(channel);

        McpInitializeResult handshake = client.initialize();

        assertThat(handshake.serverName()).isEqualTo("agenthub-kb");
        assertThat(handshake.protocolVersion()).isNotBlank();
        List<String> sent = channel.outbound();
        assertThat(sent).hasSize(2);
        assertThat(sent.get(0)).contains("\"method\":\"initialize\"");
        assertThat(sent.get(1)).contains("\"method\":\"notifications/initialized\"");
        // 通知不能带 id，否则对端会把它当请求、回一条响应，双方就此错位
        assertThat(sent.get(1)).doesNotContain("\"id\"");
    }

    @Test
    @DisplayName("握手是幂等的：重复调用不会再发一轮消息")
    void initializeIsIdempotent() {
        InMemoryDuplexChannel channel = new InMemoryDuplexChannel(server(kbCatalog()));
        McpClient client = new McpClient(channel);
        client.initialize();
        int sentAfterFirst = channel.outbound().size();

        client.initialize();

        assertThat(channel.outbound()).hasSize(sentAfterFirst);
    }

    @Test
    @DisplayName("没握手就调业务方法：这是调用顺序错误，要响亮地抛 IllegalStateException")
    void businessCallBeforeHandshakeIsAProgrammingError() {
        McpClient client = new McpClient(new InMemoryDuplexChannel(server(kbCatalog())));
        assertThatThrownBy(client::listTools)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("initialize");
    }

    @Test
    @DisplayName("tools/list 解析出规范与描述")
    void listToolsParsesSpecs() {
        McpClient client = new McpClient(new InMemoryDuplexChannel(server(kbCatalog())));
        client.initialize();

        List<McpToolSpec> tools = client.listTools();

        assertThat(tools).hasSize(1);
        assertThat(tools.get(0).name()).isEqualTo("kb_search");
        assertThat(tools.get(0).inputSchema().isObject()).isTrue();
        assertThat(tools.get(0).inputSchema().path("required").get(0).asText()).isEqualTo("q");
    }

    @Test
    @DisplayName("tools/call 拼接文本块，并读回 isError")
    void callToolJoinsTextAndReadsIsErrorFlag() {
        McpClient client = new McpClient(new InMemoryDuplexChannel(server(kbCatalog())));
        client.initialize();

        McpToolResult result = client.callTool("kb_search", McpTestSupport.json("{\"q\":\"报销\"}"),
                McpTestSupport.tenantMeta("tenant-a"));

        assertThat(result.isError()).isFalse();
        assertThat(result.text()).isEqualTo("{\"total\":0}");
    }

    @Test
    @DisplayName("对端把日志混进 stdout 时跳过并计数，而不是崩掉")
    void noiseLinesAreSkippedAndCounted() {
        InMemoryDuplexChannel channel = new InMemoryDuplexChannel(server(kbCatalog()));
        McpClient client = new McpClient(channel);
        client.initialize();

        // 模拟一个老实的自研实现：先写一行日志到 stdout，再写真正的响应
        channel.injectLine("[INFO] 正在检索... 这一行不是 JSON-RPC");
        channel.injectLine("{\"jsonrpc\":\"2.0\",\"id\":123456,\"result\":{}}");

        List<McpToolSpec> tools = client.listTools();

        assertThat(tools).hasSize(1);
        // 跳过必须被计数：否则"协议通道被污染"永远不会被发现
        assertThat(client.skippedLines()).isEqualTo(2);
    }

    @Test
    @DisplayName("对端带 agentCode 显式声明责任方时，客户端照它办")
    void agentCodeIsHonoured() {
        // 这里刻意用 AUTH_FORBIDDEN 而不是 AUTH_REQUIRED：后者正是服务端租户门禁自己会返回的码，
        // 用它就分不清"读到了对端的 agentCode"和"请求压根没走到工具就被门禁拦了"。
        // 而且必须带上 _meta.tenantId —— 否则门禁先拒，这个用例会变成一条永远为真的假绿。
        FakeCatalog catalog = kbCatalog().failWith("kb_search",
                AgentException.of(AgentErrorCode.AUTH_FORBIDDEN, "该租户无权访问此知识库"));
        McpClient client = new McpClient(new InMemoryDuplexChannel(server(catalog)));
        client.initialize();

        assertThatThrownBy(() -> client.callTool("kb_search", McpJsonRpc.mapper().createObjectNode(),
                McpTestSupport.tenantMeta("tenant-a")))
                .isInstanceOfSatisfying(AgentException.class, ex -> {
                    assertThat(ex.getCode()).isEqualTo(AgentErrorCode.AUTH_FORBIDDEN.getCode());
                    assertThat(ex.isCallerFault()).isTrue();
                });
        assertThat(catalog.calls).hasSize(1);
    }

    @Test
    @DisplayName("对端没给 agentCode 时，协议层错误按调用方责任处理")
    void protocolLevelErrorFallsBackToCallerFault() {
        InMemoryDuplexChannel channel = new InMemoryDuplexChannel(server(kbCatalog()));
        McpClient client = new McpClient(channel);
        client.initialize();

        // 走到服务端的 "未知工具" 分支：-32602，且不带 agentCode
        assertThatThrownBy(() -> client.callTool("nope", McpJsonRpc.mapper().createObjectNode(),
                McpTestSupport.tenantMeta("tenant-a")))
                .isInstanceOfSatisfying(AgentException.class, ex -> {
                    assertThat(ex.getCode()).isEqualTo(AgentErrorCode.PARAM_INVALID.getCode());
                    assertThat(ex.isCallerFault())
                            .as("协议层错误若按系统侧处理，我们自己的一次请求构造错误就会把健康的 MCP 实现打成冷却")
                            .isTrue();
                });
    }

    @Test
    @DisplayName("internal error 归到第三方不可达，可降级")
    void internalErrorBecomesThirdPartyFailure() {
        InMemoryDuplexChannel channel = new InMemoryDuplexChannel(server(kbCatalog()));
        McpClient client = new McpClient(channel);
        client.initialize();
        // 伪造一条服务端内部错误，直接塞进客户端的方向
        channel.injectLine(McpJsonRpc.error(McpJsonRpc.idNode(2), McpJsonRpc.INTERNAL_ERROR, "内部错误", null).toString());

        assertThatThrownBy(() -> client.callTool("kb_search", McpJsonRpc.mapper().createObjectNode(),
                McpTestSupport.tenantMeta("tenant-a")))
                .isInstanceOfSatisfying(AgentException.class, ex -> {
                    assertThat(ex.getCode()).isEqualTo(AgentErrorCode.MCP_SERVER_UNREACHABLE.getCode());
                    assertThat(ex.isCallerFault()).isFalse();
                });
    }

    @Test
    @DisplayName("对端不响应：映射成 MCP 服务端不可达，而不是卡死")
    void timeoutBecomesUnreachable() {
        McpClient client = new McpClient(ScriptedMcpChannel.neverResponds(), "test", 500L);
        assertThatThrownBy(client::initialize)
                .isInstanceOfSatisfying(AgentException.class, ex -> {
                    assertThat(ex.getCode()).isEqualTo(AgentErrorCode.MCP_SERVER_UNREACHABLE.getCode());
                    assertThat(ex.getMessage()).contains("超时");
                });
    }

    @Test
    @DisplayName("对端关掉 stdout：映射成不可达，且说明是连接已关闭")
    void eofBecomesUnreachable() {
        McpClient client = new McpClient(ScriptedMcpChannel.eof(), "test", 500L);
        assertThatThrownBy(client::initialize)
                .isInstanceOfSatisfying(AgentException.class, ex -> {
                    assertThat(ex.getCode()).isEqualTo(AgentErrorCode.MCP_SERVER_UNREACHABLE.getCode());
                    assertThat(ex.getMessage()).contains("已关闭连接");
                });
    }

    @Test
    @DisplayName("id 用数字递增，且每条请求的 id 不重复")
    void requestIdsAreUniqueAndNumeric() {
        InMemoryDuplexChannel channel = new InMemoryDuplexChannel(server(kbCatalog()));
        McpClient client = new McpClient(channel);
        client.initialize();
        client.listTools();
        client.callTool("kb_search", McpJsonRpc.mapper().createObjectNode(),
                McpTestSupport.tenantMeta("tenant-a"));

        List<Long> ids = channel.outbound().stream()
                .map(McpTestSupport::json)
                .filter(node -> node.has("id"))
                .map(node -> node.path("id").asLong())
                .toList();

        assertThat(ids).hasSize(3);
        assertThat(ids).doesNotHaveDuplicates();
    }

    @Test
    @DisplayName("租户走 _meta，不出现在 arguments 里")
    void tenantTravelsInMeta() {
        InMemoryDuplexChannel channel = new InMemoryDuplexChannel(server(kbCatalog()));
        McpClient client = new McpClient(channel);
        client.initialize();

        client.callTool("kb_search", McpTestSupport.json("{\"q\":\"报销\"}"), McpTestSupport.tenantMeta("tenant-a"));

        String sent = channel.outbound().get(channel.outbound().size() - 1);
        assertThat(sent).contains("\"_meta\":{\"tenantId\":\"tenant-a\"}");
        // arguments 里不能出现租户：那是模型的可写区
        assertThat(sent).contains("\"arguments\":{\"q\":\"报销\"}");
    }

    @Test
    @DisplayName("McpMethod 常量与服务端期望的一致（拼错会变成 -32601 而不是编译错误）")
    void methodNamesMatchTheServer() {
        assertThat(McpMethod.INITIALIZE).isEqualTo("initialize");
        assertThat(McpMethod.NOTIFICATION_INITIALIZED).isEqualTo("notifications/initialized");
        assertThat(McpMethod.TOOLS_LIST).isEqualTo("tools/list");
        assertThat(McpMethod.TOOLS_CALL).isEqualTo("tools/call");
    }
}
