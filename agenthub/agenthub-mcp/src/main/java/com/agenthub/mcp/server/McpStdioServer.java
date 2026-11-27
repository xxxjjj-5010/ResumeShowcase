package com.agenthub.mcp.server;

import com.agenthub.mcp.protocol.McpJsonRpc;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintStream;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

/**
 * stdio 传输的服务端主循环：每行一条 JSON-RPC 消息。
 *
 * <h2>两条铁律</h2>
 * <ol>
 *   <li><b>stdout 是协议通道，只能出 JSON-RPC。</b> 一个字符的日志混进去，
 *       对端就会拿那行日志去 {@code readTree}，然后报一个与真实问题毫无关系的解析错误。
 *       所以本类所有日志走 {@code stderr}，且把 logStream 做成可注入的，
 *       让"日志到底去了哪"在测试里可以被断言。</li>
 *   <li><b>每行必须 flush。</b> 客户端正阻塞在等这一行。忘了 flush 的表现是
 *       "请求发出去了但永远没有响应"，两端日志都干干净净 —— 这是自研 stdio 服务端
 *       最高频的 bug，没有之一。</li>
 * </ol>
 *
 * <p>协议之外的事（握手门禁、错误码选择）都在 {@link McpServerSession} 里，
 * 本类只负责"读一行 → 处理 → 写一行"。
 */
public final class McpStdioServer {

    private final McpServerSession session;
    private final PrintStream logStream;

    public McpStdioServer(McpServerSession session) {
        this(session, System.err);
    }

    public McpStdioServer(McpServerSession session, PrintStream logStream) {
        if (session == null) {
            throw new IllegalArgumentException("session must not be null");
        }
        if (logStream == null) {
            throw new IllegalArgumentException("logStream must not be null");
        }
        this.session = session;
        this.logStream = logStream;
    }

    /**
     * 阻塞式服务循环，读到 EOF 即返回。
     *
     * <p><b>不关闭</b>传入的 {@code out}：它通常是 {@code System.out}，
     * 关掉会连带影响进程内其他写标准输出的代码。
     */
    public void serve(InputStream in, OutputStream out) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        Writer writer = new BufferedWriter(new OutputStreamWriter(out, StandardCharsets.UTF_8));

        log("stdio 服务端就绪，暴露 " + session.toolCount() + " 个工具，等待客户端消息");

        String line;
        while ((line = reader.readLine()) != null) {
            if (line.isBlank()) {
                continue;
            }

            JsonNode message;
            try {
                message = McpJsonRpc.mapper().readTree(line);
            } catch (Exception e) {
                // 解析失败要回一条 id:null 的 -32700，而不是静默丢掉。
                // 静默丢掉会让客户端一直等到超时，最后报"服务端不可达" —— 排障方向被彻底带偏。
                writeLine(writer, McpJsonRpc.error(null, McpJsonRpc.PARSE_ERROR,
                        "无法解析 JSON-RPC 消息: " + e.getMessage(), null));
                continue;
            }

            Optional<ObjectNode> response;
            try {
                response = session.handle(message);
            } catch (Exception e) {
                log("处理消息时发生未预期异常: " + e);
                writeLine(writer, McpJsonRpc.error(McpJsonRpc.idOf(message), McpJsonRpc.INTERNAL_ERROR,
                        "服务端内部错误: " + describe(e), null));
                continue;
            }
            if (response.isPresent()) {
                writeLine(writer, response.get());
            }
        }

        log("客户端已关闭输入流，服务端退出（累计 tools/call " + session.callCount() + " 次）");
    }

    private static void writeLine(Writer writer, ObjectNode message) throws IOException {
        writer.write(message.toString());
        writer.write('\n');
        writer.flush();
    }

    private void log(String message) {
        logStream.println("[mcp-server] " + message);
        logStream.flush();
    }

    private static String describe(Throwable e) {
        String msg = e.getMessage();
        return e.getClass().getSimpleName() + (msg == null ? "" : ": " + msg);
    }
}
