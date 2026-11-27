package com.agenthub.mcp.server;

import com.agenthub.common.exception.AgentErrorCode;
import com.agenthub.common.exception.AgentException;
import com.agenthub.mcp.protocol.McpJsonRpc;
import com.agenthub.mcp.protocol.McpMethod;
import com.agenthub.mcp.protocol.McpProtocolVersion;
import com.agenthub.mcp.support.FakeCatalog;
import com.agenthub.mcp.support.McpTestSupport;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 服务端会话状态机的行为契约。
 *
 * <p>重点全在错误分支上：正常路径（握手 → 列工具 → 调工具）只有一种走法，
 * 而做错的方式有十几种，且每一种在真实联调时的表现都很像"对端有问题"。
 */
class McpServerSessionTest {

    private static final String INIT_PARAMS = "{\"protocolVersion\":\"2025-11-25\","
            + "\"capabilities\":{},\"clientInfo\":{\"name\":\"test-client\",\"version\":\"1.0.0\"}}";

    private static McpServerSession session(FakeCatalog catalog) {
        return new McpServerSession(new McpServerInfo("agenthub-kb", "1.0.0"), catalog);
    }

    /** 建一个已经完成全部握手步骤的会话。 */
    private static McpServerSession readySession(FakeCatalog catalog) {
        McpServerSession session = session(catalog);
        session.handle(McpTestSupport.request(1, McpMethod.INITIALIZE, INIT_PARAMS));
        session.handle(McpTestSupport.notification(McpMethod.NOTIFICATION_INITIALIZED, null));
        return session;
    }

    // ------------------------------------------------------------------

    @Nested
    @DisplayName("初始化门禁")
    class InitializationGate {

        @Test
        @DisplayName("未初始化就调 tools/call：返回 -32600，且 id 原样回显")
        void toolsCallBeforeInitializeIsRejected() {
            Optional<ObjectNode> response = session(new FakeCatalog())
                    .handle(McpTestSupport.request(7, McpMethod.TOOLS_CALL, "{\"name\":\"kb_search\"}"));

            assertThat(response).isPresent();
            assertThat(response.get().path("error").path("code").asInt())
                    .isEqualTo(McpJsonRpc.INVALID_REQUEST);
            assertThat(response.get().path("id").asLong()).isEqualTo(7L);
            assertThat(response.get().path("error").path("message").asText())
                    .contains("必须先发送 initialize");
        }

        @Test
        @DisplayName("收到 initialize 但没收到 initialized 通知：提示缺的是哪一步")
        void missingInitializedNotificationIsReportedPrecisely() {
            McpServerSession session = session(new FakeCatalog());
            session.handle(McpTestSupport.request(1, McpMethod.INITIALIZE, INIT_PARAMS));

            ObjectNode denied = session.handle(McpTestSupport.request(2, McpMethod.TOOLS_LIST, null)).orElseThrow();
            // 这条 message 的价值在于排障方向：它把"没握手"和"握了一半"区分开了
            assertThat(denied.path("error").path("message").asText())
                    .contains("notifications/initialized");
            assertThat(session.ready()).isFalse();

            assertThat(session.handle(McpTestSupport.notification(McpMethod.NOTIFICATION_INITIALIZED, null)))
                    .isEmpty();
            assertThat(session.ready()).isTrue();
            assertThat(session.handle(McpTestSupport.request(3, McpMethod.TOOLS_LIST, null)))
                    .isPresent();
        }

        @Test
        @DisplayName("ping 允许在初始化之前调用")
        void pingIsAllowedBeforeInitialize() {
            ObjectNode response = session(new FakeCatalog())
                    .handle(McpTestSupport.request(1, McpMethod.PING, null)).orElseThrow();
            assertThat(response.has("result")).isTrue();
        }

        @Test
        @DisplayName("通知一律不产生响应 —— 包括没实现的通知方法")
        void notificationsNeverProduceResponse() {
            McpServerSession session = session(new FakeCatalog());
            assertThat(session.handle(McpTestSupport.notification("notifications/whatever", null))).isEmpty();
            assertThat(session.handle(McpTestSupport.notification(McpMethod.NOTIFICATION_CANCELLED, null))).isEmpty();
        }

        @Test
        @DisplayName("客户端主动发来的响应被忽略，不报错也不产生响应")
        void strayClientResponseIsIgnored() {
            ObjectNode response = McpJsonRpc.result(McpJsonRpc.idNode(99), McpJsonRpc.mapper().createObjectNode());
            assertThat(session(new FakeCatalog()).handle(response)).isEmpty();
        }

        @Test
        @DisplayName("jsonrpc 字段不是 2.0：拒绝")
        void wrongJsonRpcVersionIsRejected() {
            ObjectNode bogus = McpJsonRpc.mapper().createObjectNode();
            bogus.put("jsonrpc", "1.0");
            bogus.put("id", 1);
            bogus.put("method", McpMethod.TOOLS_LIST);

            ObjectNode response = session(new FakeCatalog()).handle(bogus).orElseThrow();
            assertThat(response.path("error").path("code").asInt()).isEqualTo(McpJsonRpc.INVALID_REQUEST);
        }
    }

    @Nested
    @DisplayName("版本协商")
    class VersionNegotiation {

        @Test
        @DisplayName("客户端版本受支持时原样回显")
        void echoesSupportedVersion() {
            ObjectNode response = session(new FakeCatalog()).handle(McpTestSupport.request(1, McpMethod.INITIALIZE,
                    "{\"protocolVersion\":\"2025-06-18\"}")).orElseThrow();
            assertThat(response.path("result").path("protocolVersion").asText()).isEqualTo("2025-06-18");
        }

        @Test
        @DisplayName("客户端版本不认识时回落到自己最新的一个，而不是装作认识")
        void fallsBackToLatestForUnknownVersion() {
            McpServerSession session = session(new FakeCatalog());
            ObjectNode response = session.handle(McpTestSupport.request(1, McpMethod.INITIALIZE,
                    "{\"protocolVersion\":\"1999-01-01\"}")).orElseThrow();

            assertThat(response.path("result").path("protocolVersion").asText())
                    .isEqualTo(McpProtocolVersion.LATEST);
            assertThat(session.negotiatedVersion()).isEqualTo(McpProtocolVersion.LATEST);
        }

        @Test
        @DisplayName("完全不提 protocolVersion 时也得给一个确定的值")
        void defaultsWhenClientOmitsVersion() {
            ObjectNode response = session(new FakeCatalog())
                    .handle(McpTestSupport.request(1, McpMethod.INITIALIZE, "{}")).orElseThrow();
            assertThat(response.path("result").path("protocolVersion").asText())
                    .isEqualTo(McpProtocolVersion.LATEST);
        }
    }

    @Nested
    @DisplayName("tools/list")
    class ToolsList {

        @Test
        @DisplayName("inputSchema 必须是 JSON 对象，不能是 JSON 字符串")
        void inputSchemaIsReturnedAsObject() {
            FakeCatalog catalog = new FakeCatalog().add("kb_search", "kb.search", "{\"total\":0}");
            JsonNode tools = readySession(catalog)
                    .handle(McpTestSupport.request(2, McpMethod.TOOLS_LIST, null))
                    .orElseThrow().path("result").path("tools");

            assertThat(tools.size()).isEqualTo(1);
            assertThat(tools.get(0).path("name").asText()).isEqualTo("kb_search");
            // 内部存的是字符串，出去的必须是对象 —— 这是最容易被漏掉的一处类型转换
            assertThat(tools.get(0).path("inputSchema").isObject()).isTrue();
            assertThat(tools.get(0).path("inputSchema").path("required").get(0).asText()).isEqualTo("q");
        }

        @Test
        @DisplayName("某个工具的 schema 写坏了，不影响同一份清单里的其他工具")
        void brokenSchemaDoesNotKillTheWholeList() {
            FakeCatalog catalog = new FakeCatalog()
                    .add("broken", "kb.broken", "{ 这不是 JSON", "x")
                    .add("kb_search", "kb.search", "{\"total\":0}");
            JsonNode tools = readySession(catalog)
                    .handle(McpTestSupport.request(2, McpMethod.TOOLS_LIST, null))
                    .orElseThrow().path("result").path("tools");

            assertThat(tools.size()).isEqualTo(2);
            assertThat(tools.get(0).path("inputSchema").path("type").asText()).isEqualTo("object");
        }

        @Test
        @DisplayName("暴露的工具名重复时构造即失败，而不是静默覆盖")
        void duplicateExposedToolNamesAreRejectedAtConstruction() {
            FakeCatalog catalog = new FakeCatalog()
                    .add("kb_search", "kb.search", "a")
                    .add("kb_search", "kb.search", "b");
            assertThatThrownBy(() -> session(catalog))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("重复");
        }
    }

    @Nested
    @DisplayName("tools/call")
    class ToolsCall {

        @Test
        @DisplayName("调用成功：content 是 text 块数组，isError 为 false")
        void successfulCallReturnsTextContent() {
            FakeCatalog catalog = new FakeCatalog().add("kb_search", "kb.search", "{\"total\":1}");
            JsonNode result = readySession(catalog)
                    .handle(McpTestSupport.request(2, McpMethod.TOOLS_CALL,
                            McpTestSupport.callParams("kb_search", "{\"q\":\"报销\"}", "tenant-a")))
                    .orElseThrow().path("result");

            assertThat(result.path("isError").asBoolean()).isFalse();
            assertThat(result.path("content").get(0).path("type").asText()).isEqualTo("text");
            assertThat(result.path("content").get(0).path("text").asText()).isEqualTo("{\"total\":1}");
            // 租户来自 _meta，原样传给 catalog
            assertThat(catalog.calls).containsExactly("kb_search|{\"q\":\"报销\"}|tenant-a");
        }

        @Test
        @DisplayName("工具执行失败必须是 isError:true 的成功响应，不能是 JSON-RPC error")
        void toolFailureIsAnErrorResultNotAProtocolError() {
            FakeCatalog catalog = new FakeCatalog()
                    .add("kb_search", "kb.search", "x")
                    .failWith("kb_search", new IllegalStateException("底层数据库连接被重置"));

            ObjectNode response = readySession(catalog)
                    .handle(McpTestSupport.request(2, McpMethod.TOOLS_CALL,
                            McpTestSupport.callParams("kb_search", "{}", "tenant-a")))
                    .orElseThrow();

            // 这条断言是整份测试里最要紧的一条：
            // 工具"跑了但失败"如果被写成协议错误，模型就永远看不到失败原因，自纠能力归零
            assertThat(response.has("error")).isFalse();
            assertThat(response.path("result").path("isError").asBoolean()).isTrue();
            assertThat(response.path("result").path("content").get(0).path("text").asText())
                    .contains("底层数据库连接被重置");
        }

        @Test
        @DisplayName("调用方责任的失败要跨进程透传责任方，不能退化成 isError")
        void callerFaultIsPropagatedWithAgentCode() {
            FakeCatalog catalog = new FakeCatalog()
                    .add("kb_search", "kb.search", "x")
                    .failWith("kb_search", AgentException.of(AgentErrorCode.AUTH_FORBIDDEN, "无权访问该租户的数据"));

            JsonNode error = readySession(catalog)
                    .handle(McpTestSupport.request(2, McpMethod.TOOLS_CALL,
                            McpTestSupport.callParams("kb_search", "{}", "tenant-a")))
                    .orElseThrow().path("error");

            assertThat(error.path("code").asInt()).isEqualTo(McpJsonRpc.INVALID_PARAMS);
            String agentCode = error.path("data").path(McpJsonRpc.DATA_AGENT_CODE).asText();
            assertThat(agentCode).isEqualTo(AgentErrorCode.AUTH_FORBIDDEN.getCode());
            // 关键：对端据此就能判断"这是调用方的问题"，从而不去降级到别的实现
            assertThat(AgentErrorCode.isCallerFault(agentCode)).isTrue();
        }

        @Test
        @DisplayName("arguments 里出现 tenantId：直接拒绝，且绝不执行")
        void tenantIdInArgumentsIsRefusedAndNeverExecuted() {
            FakeCatalog catalog = new FakeCatalog().add("kb_search", "kb.search", "x");
            JsonNode error = readySession(catalog)
                    .handle(McpTestSupport.request(2, McpMethod.TOOLS_CALL,
                            McpTestSupport.callParams("kb_search", "{\"q\":\"报销\",\"tenantId\":\"tenant-b\"}", "tenant-a")))
                    .orElseThrow().path("error");

            assertThat(error.path("code").asInt()).isEqualTo(McpJsonRpc.INVALID_PARAMS);
            assertThat(error.path("data").path(McpJsonRpc.DATA_AGENT_CODE).asText())
                    .isEqualTo(AgentErrorCode.AUTH_FORBIDDEN.getCode());
            // 只断言返回了错误是不够的：还要证明这次调用根本没落到工具上
            assertThat(catalog.calls).isEmpty();
        }

        @Test
        @DisplayName("缺少 _meta.tenantId：fail-closed，拒绝执行")
        void missingTenantInMetaFailsClosed() {
            FakeCatalog catalog = new FakeCatalog().add("kb_search", "kb.search", "x");
            JsonNode error = readySession(catalog)
                    .handle(McpTestSupport.request(2, McpMethod.TOOLS_CALL,
                            McpTestSupport.callParams("kb_search", "{\"q\":\"报销\"}", null)))
                    .orElseThrow().path("error");

            assertThat(error.path("data").path(McpJsonRpc.DATA_AGENT_CODE).asText())
                    .isEqualTo(AgentErrorCode.AUTH_REQUIRED.getCode());
            assertThat(catalog.calls).isEmpty();
        }

        @Test
        @DisplayName("未知工具名属于 invalid params，而不是工具执行失败")
        void unknownToolIsInvalidParams() {
            JsonNode error = readySession(new FakeCatalog().add("kb_search", "kb.search", "x"))
                    .handle(McpTestSupport.request(2, McpMethod.TOOLS_CALL,
                            McpTestSupport.callParams("not_exposed", "{}", "tenant-a")))
                    .orElseThrow().path("error");
            assertThat(error.path("code").asInt()).isEqualTo(McpJsonRpc.INVALID_PARAMS);
            assertThat(error.path("message").asText()).contains("未暴露的工具");
        }

        @Test
        @DisplayName("缺少 params.name：invalid params")
        void missingToolNameIsInvalidParams() {
            JsonNode error = readySession(new FakeCatalog().add("kb_search", "kb.search", "x"))
                    .handle(McpTestSupport.request(2, McpMethod.TOOLS_CALL, "{\"arguments\":{}}"))
                    .orElseThrow().path("error");
            assertThat(error.path("code").asInt()).isEqualTo(McpJsonRpc.INVALID_PARAMS);
        }

        @Test
        @DisplayName("arguments 缺失时也当作空对象处理，而不是报错")
        void missingArgumentsTreatedAsEmptyObject() {
            FakeCatalog catalog = new FakeCatalog().add("kb_search", "kb.search", "{}");
            readySession(catalog)
                    .handle(McpTestSupport.request(2, McpMethod.TOOLS_CALL,
                            McpTestSupport.callParams("kb_search", null, "tenant-a")))
                    .orElseThrow();
            assertThat(catalog.calls).containsExactly("kb_search|{}|tenant-a");
        }
    }

    @Nested
    @DisplayName("协议错误")
    class ProtocolErrors {

        @Test
        @DisplayName("未实现的方法：-32601")
        void unknownMethodIsMethodNotFound() {
            JsonNode error = readySession(new FakeCatalog())
                    .handle(McpTestSupport.request(2, "resources/list", null))
                    .orElseThrow().path("error");
            assertThat(error.path("code").asInt()).isEqualTo(McpJsonRpc.METHOD_NOT_FOUND);
        }

        @Test
        @DisplayName("id 是字符串时，响应里的 id 也必须是字符串")
        void stringIdIsEchoedAsString() {
            ObjectNode request = McpJsonRpc.request(
                    McpJsonRpc.mapper().getNodeFactory().textNode("req-abc"),
                    McpMethod.TOOLS_LIST, null);
            ObjectNode response = readySession(new FakeCatalog()).handle(request).orElseThrow();
            assertThat(response.path("id").isTextual()).isTrue();
            assertThat(response.path("id").asText()).isEqualTo("req-abc");
        }

        @Test
        @DisplayName("非对象报文：-32600")
        void nonObjectMessageIsInvalidRequest() {
            ObjectNode response = session(new FakeCatalog())
                    .handle(McpJsonRpc.mapper().getNodeFactory().numberNode(5)).orElseThrow();
            assertThat(response.path("error").path("code").asInt()).isEqualTo(McpJsonRpc.INVALID_REQUEST);
        }
    }
}
