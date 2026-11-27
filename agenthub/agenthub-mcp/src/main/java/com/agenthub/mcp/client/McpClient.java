package com.agenthub.mcp.client;

import com.agenthub.common.exception.AgentErrorCode;
import com.agenthub.common.exception.AgentException;
import com.agenthub.mcp.protocol.McpJsonRpc;
import com.agenthub.mcp.protocol.McpMethod;
import com.agenthub.mcp.protocol.McpProtocolVersion;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * MCP 客户端：完成握手、发现远端工具、调用它们。
 *
 * <h2>握手不是"打个招呼"，是一条硬门禁</h2>
 * {@link #initialize()} 会发 {@code initialize} 请求，<b>并且补发
 * {@code notifications/initialized} 通知</b>。后者常被漏掉，而漏掉的后果取决于对端有多严格：
 * 严格实现（包括本平台的 {@code McpServerSession}）会拒绝之后所有的 {@code tools/list}，
 * 报一句"还没收到 initialized"。所以这里把两件事绑在同一个方法里，
 * 让调用方没有机会只做一半。
 *
 * <h2>为什么要把"跳过的行"计数</h2>
 * 协议要求 stdout 只能出 JSON-RPC，但现实里大量自研服务端会把日志打到 stdout。
 * 这种情况下"跳过非响应行"是必要的容错 —— 可如果跳过了却不计数，
 * "我的协议通道被日志污染了"这件事就永远不会被发现，只会在某天变成一个
 * 谁也解释不清的偶发超时。所以计数器是给监控用的，不是给调试用的。
 */
public final class McpClient implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(McpClient.class.getName());
    private static final ObjectMapper MAPPER = McpJsonRpc.mapper();

    public static final String DEFAULT_CLIENT_NAME = "agenthub";
    public static final String DEFAULT_CLIENT_VERSION = "1.0.0";

    /** 单条非响应行的日志截断长度。 */
    private static final int MAX_LOG_CHARS = 120;

    private final McpChannel channel;
    private final String clientName;
    private final long requestTimeoutMillis;

    private final AtomicLong idSequence = new AtomicLong(1);
    private final AtomicInteger skippedLines = new AtomicInteger();

    private volatile McpInitializeResult handshake;

    public McpClient(McpChannel channel) {
        this(channel, DEFAULT_CLIENT_NAME, 10_000L);
    }

    /**
     * @param channel              消息通道
     * @param clientName           报给对端的客户端标识
     * @param requestTimeoutMillis 单次请求的等待上限
     */
    public McpClient(McpChannel channel, String clientName, long requestTimeoutMillis) {
        if (channel == null) {
            throw new IllegalArgumentException("channel must not be null");
        }
        if (requestTimeoutMillis <= 0) {
            throw new IllegalArgumentException("requestTimeoutMillis must be positive");
        }
        this.channel = channel;
        this.clientName = clientName == null || clientName.isBlank() ? DEFAULT_CLIENT_NAME : clientName;
        this.requestTimeoutMillis = requestTimeoutMillis;
    }

    /**
     * 完成初始化握手。幂等：重复调用返回同一个结果，不会重复发消息。
     */
    public McpInitializeResult initialize() {
        McpInitializeResult existing = handshake;
        if (existing != null) {
            return existing;
        }

        ObjectNode params = MAPPER.createObjectNode();
        params.put("protocolVersion", McpProtocolVersion.LATEST);
        // 本客户端不提供 roots / sampling（那需要反向请求能力），如实声明空能力，
        // 而不是跟着示例代码抄一堆自己实现不了的字段
        params.putObject("capabilities");
        params.putObject("clientInfo").put("name", clientName).put("version", DEFAULT_CLIENT_VERSION);

        ObjectNode result = call(McpMethod.INITIALIZE, params);

        String version = result.path("protocolVersion").asText(McpProtocolVersion.LATEST);
        JsonNode serverInfo = result.path("serverInfo");
        McpInitializeResult negotiated = new McpInitializeResult(
                version,
                serverInfo.path("name").asText("unknown"),
                serverInfo.path("version").asText(""));

        // 补发 initialized 通知。缺了它，严格的服务端会拒绝后续所有业务方法。
        write(McpJsonRpc.notification(McpMethod.NOTIFICATION_INITIALIZED, null));

        this.handshake = negotiated;
        LOG.log(System.Logger.Level.INFO, "MCP 握手完成: server=" + negotiated.serverName()
                + " serverVersion=" + negotiated.serverVersion()
                + " protocol=" + negotiated.protocolVersion());
        return negotiated;
    }

    /** 已完成的握手结果；未握手时为 {@code null}。 */
    public McpInitializeResult handshake() {
        return handshake;
    }

    /** 发现远端工具。 */
    public List<McpToolSpec> listTools() {
        requireHandshake(McpMethod.TOOLS_LIST);
        ObjectNode result = call(McpMethod.TOOLS_LIST, MAPPER.createObjectNode());

        List<McpToolSpec> tools = new ArrayList<>();
        for (JsonNode node : result.path("tools")) {
            String name = node.path("name").asText("");
            if (name.isBlank()) {
                // 没有名字的工具无法被调用，收进来只会变成一个永远失败的注册项
                LOG.log(System.Logger.Level.WARNING, "跳过对端返回的无名工具: " + clip(node.toString()));
                continue;
            }
            tools.add(new McpToolSpec(name, node.path("description").asText(""), node.path("inputSchema")));
        }
        return List.copyOf(tools);
    }

    /**
     * 调用远端工具。
     *
     * @param toolName  远端工具名
     * @param arguments 模型生成的参数
     * @param meta      走 {@code params._meta} 的元信息（本平台用它传租户身份）。
     *                  <b>不能</b>把权限信息放进 {@code arguments} —— 那是模型的可写区
     */
    public McpToolResult callTool(String toolName, ObjectNode arguments, ObjectNode meta) {
        requireHandshake(McpMethod.TOOLS_CALL);
        ObjectNode params = MAPPER.createObjectNode();
        params.put("name", toolName);
        params.set("arguments", arguments == null ? MAPPER.createObjectNode() : arguments);
        if (meta != null && !meta.isEmpty()) {
            params.set("_meta", meta);
        }
        ObjectNode result = call(McpMethod.TOOLS_CALL, params);
        return new McpToolResult(joinText(result.path("content")), result.path("isError").asBoolean(false));
    }

    /** 被跳过的"非本请求响应"的行数。非零意味着对端把日志混进了 stdout。 */
    public int skippedLines() {
        return skippedLines.get();
    }

    @Override
    public void close() {
        channel.close();
    }

    // ------------------------------------------------------------------
    // 请求 / 响应
    // ------------------------------------------------------------------

    private ObjectNode call(String method, ObjectNode params) {
        JsonNode id = McpJsonRpc.idNode(idSequence.getAndIncrement());
        write(McpJsonRpc.request(id, method, params));

        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(requestTimeoutMillis);
        while (true) {
            long remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (remainingMillis <= 0) {
                throw timeout(method, null);
            }
            String line = readLine(method, remainingMillis);
            if (line == null) {
                throw AgentException.retryable(AgentErrorCode.MCP_SERVER_UNREACHABLE,
                        "MCP 服务端已关闭连接（method=" + method + "）", null);
            }

            JsonNode message = tryParse(line);
            if (message == null
                    || !McpJsonRpc.isResponse(message)
                    || !McpJsonRpc.idEquals(McpJsonRpc.idOf(message), id)) {
                // 宽容跳过，但必须计数：这是"协议通道被污染"的唯一证据
                int total = skippedLines.incrementAndGet();
                LOG.log(System.Logger.Level.WARNING,
                        "跳过一条非本请求响应的行（累计 " + total + "）: " + clip(line));
                continue;
            }

            if (message.has("error")) {
                throw mapError(message.get("error"), method);
            }
            JsonNode result = message.get("result");
            return result != null && result.isObject() ? (ObjectNode) result : MAPPER.createObjectNode();
        }
    }

    private String readLine(String method, long remainingMillis) {
        try {
            return channel.readLine(remainingMillis);
        } catch (TimeoutException e) {
            throw timeout(method, e);
        } catch (IOException e) {
            throw AgentException.retryable(AgentErrorCode.MCP_SERVER_UNREACHABLE,
                    "读取 MCP 响应失败（method=" + method + "）: " + e.getMessage(), e);
        }
    }

    private void write(JsonNode message) {
        try {
            channel.writeLine(message.toString());
        } catch (IOException e) {
            throw AgentException.retryable(AgentErrorCode.MCP_SERVER_UNREACHABLE,
                    "写入 MCP 请求失败: " + e.getMessage(), e);
        }
    }

    private AgentException timeout(String method, Throwable cause) {
        return AgentException.retryable(AgentErrorCode.MCP_SERVER_UNREACHABLE,
                "等待 MCP 响应超时（上限 " + requestTimeoutMillis + "ms，method=" + method + "）", cause);
    }

    private void requireHandshake(String method) {
        if (handshake == null) {
            // 这是客户端自身的调用顺序错误（我们自己的装配问题），不是对端的问题。
            // 用 IllegalStateException 让它响亮地暴露，而不是伪装成一次"服务端不可达"。
            throw new IllegalStateException("调用 " + method + " 之前必须先完成 initialize 握手");
        }
    }

    /**
     * 把 JSON-RPC 错误映射成带责任方的平台异常。
     *
     * <p>优先看对端有没有显式给 {@code data.agentCode} —— 平台之间约定好了就照它办，
     * 因为只有对端知道这次失败到底是谁的问题。对端没给时才按协议层错误码兜底。
     */
    private static AgentException mapError(JsonNode error, String method) {
        int code = error.path("code").asInt(McpJsonRpc.INTERNAL_ERROR);
        String message = error.path("message").asText("MCP 服务端返回错误");
        String agentCode = error.path("data").path(McpJsonRpc.DATA_AGENT_CODE).asText("");

        if (!agentCode.isBlank()) {
            return AgentErrorCode.fromCode(agentCode)
                    .map(mapped -> AgentException.of(mapped, "[MCP/" + method + "] " + message))
                    .orElseGet(() -> AgentException.retryable(AgentErrorCode.MCP_SERVER_UNREACHABLE,
                            "[MCP/" + method + "] 对端返回了未知错误码 " + agentCode + ": " + message, null));
        }

        // 协议层错误。在"对端是标准实现、客户端是我们自己写的"这个前提下，
        // -32600/-32601/-32602 几乎总是我们发错了请求（方法名拼错、清单过期、漏了必填参数）。
        // 归到 A 段（调用方责任）有两个直接好处：
        //   1. ToolInvoker 会原样上抛而不去尝试备用实现 —— 换实现修不好一个构造错误；
        //   2. 不计入熔断 —— 否则我们的一次请求构造错误就能把一个健康的 MCP 实现打成冷却。
        if (code == McpJsonRpc.INVALID_REQUEST
                || code == McpJsonRpc.METHOD_NOT_FOUND
                || code == McpJsonRpc.INVALID_PARAMS) {
            return AgentException.of(AgentErrorCode.PARAM_INVALID,
                    "[MCP/" + method + "] 协议层错误 " + code + ": " + message);
        }
        return AgentException.retryable(AgentErrorCode.MCP_SERVER_UNREACHABLE,
                "[MCP/" + method + "] 服务端错误 " + code + ": " + message, null);
    }

    private static JsonNode tryParse(String line) {
        try {
            return MAPPER.readTree(line);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 拼接 content 数组里的文本块。
     *
     * <p>非文本块（image / resource）在这里被<b>如实丢弃</b>：工具的输出最终要作为一段文字
     * 进入模型上下文，把图片 base64 塞进去只会白白吃掉预算。丢之前记一条日志，
     * 免得"工具明明返回了内容却什么都没有"变成一个无解的问题。
     */
    private static String joinText(JsonNode content) {
        if (content == null || !content.isArray()) {
            return "";
        }
        StringBuilder builder = new StringBuilder();
        for (JsonNode block : content) {
            String type = block.path("type").asText("");
            if (!"text".equals(type)) {
                LOG.log(System.Logger.Level.INFO, "忽略非文本内容块: type=" + type);
                continue;
            }
            if (builder.length() > 0) {
                builder.append('\n');
            }
            builder.append(block.path("text").asText(""));
        }
        return builder.toString();
    }

    private static String clip(String text) {
        if (text == null) {
            return "";
        }
        return text.length() <= MAX_LOG_CHARS ? text : text.substring(0, MAX_LOG_CHARS) + "…";
    }
}
