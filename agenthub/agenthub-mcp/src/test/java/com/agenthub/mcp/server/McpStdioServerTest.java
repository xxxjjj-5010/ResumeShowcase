package com.agenthub.mcp.server;

import com.agenthub.mcp.protocol.McpJsonRpc;
import com.agenthub.mcp.protocol.McpMethod;
import com.agenthub.mcp.support.FakeCatalog;
import com.agenthub.mcp.support.McpTestSupport;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * stdio 传输层。
 *
 * <p>这一层的价值几乎全在"边界"上：协议消息和日志分别去了哪个流、
 * 每行有没有真的落盘。这些在纯状态机测试里一个都覆盖不到，
 * 但它们恰恰是自研 stdio 服务端最容易翻车的地方。
 */
class McpStdioServerTest {

    private static final String INIT_LINE = McpTestSupport.requestLine(1, McpMethod.INITIALIZE,
            "{\"protocolVersion\":\"2025-11-25\"}");

    private static McpServerSession session(FakeCatalog catalog) {
        return new McpServerSession(new McpServerInfo("agenthub-kb", "1.0.0"), catalog);
    }

    @Test
    @DisplayName("stdout 里只有 JSON-RPC：通知不回复、坏行回 -32700、日志全在 stderr")
    void stdoutCarriesOnlyProtocolMessages() throws Exception {
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        FakeCatalog catalog = new FakeCatalog().add("kb_search", "kb.search", "{\"total\":0}");

        String input = String.join("\n",
                INIT_LINE,
                McpTestSupport.notificationLine(McpMethod.NOTIFICATION_INITIALIZED, null),
                McpTestSupport.requestLine(2, McpMethod.TOOLS_LIST, null),
                "Starting AgentHubApplication ... 这行是故意混进来的日志",
                "") + "\n";

        new McpStdioServer(session(catalog), new PrintStream(stderr, true, StandardCharsets.UTF_8))
                .serve(new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)), stdout);

        List<String> outLines = stdout.toString(StandardCharsets.UTF_8).lines()
                .filter(line -> !line.isBlank())
                .toList();

        // 三行响应：initialize 结果、tools/list 结果、坏行的解析错误。通知不产生响应。
        assertThat(outLines).hasSize(3);
        for (String line : outLines) {
            JsonNode parsed = McpJsonRpc.mapper().readTree(line);
            assertThat(parsed.path("jsonrpc").asText())
                    .as("stdout 里出现了不可解析的内容，协议通道被污染了: %s", line)
                    .isEqualTo("2.0");
        }
        assertThat(outLines.get(2)).contains(String.valueOf(McpJsonRpc.PARSE_ERROR));
        // 协议外的信息必须落到 stderr，否则对端会把日志当 JSON 解析
        assertThat(stderr.toString(StandardCharsets.UTF_8)).contains("[mcp-server]");
    }

    @Test
    @DisplayName("输入流一关就退出，不空转")
    void exitsOnEof() throws Exception {
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        McpServerSession session = session(new FakeCatalog().add("kb_search", "kb.search", "{}"));

        new McpStdioServer(session, new PrintStream(stderr, true, StandardCharsets.UTF_8))
                .serve(new ByteArrayInputStream(new byte[0]), stdout);

        assertThat(stdout.toString(StandardCharsets.UTF_8)).isEmpty();
    }

    @Test
    @DisplayName("空行被跳过，不产生响应也不报错")
    void blankLinesAreSkipped() throws Exception {
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        String input = "\n\n   \n" + INIT_LINE + "\n";

        new McpStdioServer(session(new FakeCatalog().add("kb_search", "kb.search", "{}")),
                new PrintStream(stderr, true, StandardCharsets.UTF_8))
                .serve(new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)), stdout);

        List<String> outLines = stdout.toString(StandardCharsets.UTF_8).lines()
                .filter(line -> !line.isBlank())
                .toList();
        assertThat(outLines).hasSize(1);
    }

    @Test
    @DisplayName("中文往返不丢字：UTF-8 编解码在传输层是配对的")
    void chineseSurvivesTheRoundTrip() throws Exception {
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        FakeCatalog catalog = new FakeCatalog().add("kb_search", "kb.search", "{\"title\":\"差旅报销制度\"}");

        String input = String.join("\n", INIT_LINE,
                McpTestSupport.notificationLine(McpMethod.NOTIFICATION_INITIALIZED, null),
                McpTestSupport.requestLine(2, McpMethod.TOOLS_CALL,
                        McpTestSupport.callParams("kb_search", "{\"q\":\"住宿费上限\"}", "tenant-a")),
                "") + "\n";

        new McpStdioServer(session(catalog), new PrintStream(stderr, true, StandardCharsets.UTF_8))
                .serve(new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)), stdout);

        String output = stdout.toString(StandardCharsets.UTF_8);
        assertThat(output).contains("差旅报销制度");
        // 租户与参数都要原样到达（读回来的是 UTF-8 字节，谁都没做隐式转换）
        assertThat(catalog.calls).containsExactly("kb_search|{\"q\":\"住宿费上限\"}|tenant-a");
    }
}
