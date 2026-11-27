package com.agenthub.mcp.protocol;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * JSON-RPC 2.0 信封的构造与判别。
 *
 * <p>MCP 的消息层就是 JSON-RPC 2.0，三种消息靠结构区分，而不是靠字段标记：
 * <pre>
 *   请求       有 method + 有 id     -> 必须回复
 *   通知       有 method + 无 id     -> 必须<b>不</b>回复
 *   响应       无 method + 有 id     -> 回复本身
 * </pre>
 * "无 id"这条尤其容易做错：给通知回一条 {@code id: null} 的响应是最常见的实现 bug，
 * 对端会因为收到一条自己没发过的请求的响应而报 "Unexpected response to notification"。
 * 所以这里把三类判别收成三个方法，让调用方没有机会自己拼条件。
 *
 * <h2>id 的类型必须原样保留</h2>
 * JSON-RPC 允许 id 是数字或字符串。构造响应时必须把请求里的 id 节点<b>原封不动</b>塞回去，
 * 不能 {@code asLong()} 之后再 {@code put}：客户端用字符串 id 发过来、
 * 收到一个数字 id 的响应，就会匹配不上，表现为"请求永远超时"，而两端日志都正常。
 * 这就是本类所有 id 参数都是 {@link JsonNode} 而不是 {@code long} 的原因。
 */
public final class McpJsonRpc {

    public static final String VERSION = "2.0";

    // ---- JSON-RPC 2.0 预留错误码 ----
    /** 报文不是合法 JSON。 */
    public static final int PARSE_ERROR = -32700;
    /** 报文是合法 JSON，但不是合法的 JSON-RPC 请求。含"未初始化就调业务方法"。 */
    public static final int INVALID_REQUEST = -32600;
    /** 方法不存在。 */
    public static final int METHOD_NOT_FOUND = -32601;
    /** 参数不合法。未知工具名、缺少必填字段都归这里。 */
    public static final int INVALID_PARAMS = -32602;
    /** 服务端内部错误。 */
    public static final int INTERNAL_ERROR = -32603;

    /**
     * 平台自定义扩展字段：把"这次失败的责任方"跨进程透传过去。
     *
     * <p>JSON-RPC 的 {@code code} 只说明了"协议层出了什么类型的问题"，
     * 说不出"这个失败该记在调用方头上还是服务端头上"。而后者恰恰是客户端
     * {@code ToolInvoker} 决定"要不要计入熔断、要不要降级到下一个实现"的唯一依据。
     * 不显式传的话，客户端就只能靠猜 —— 猜错的代价是：一次本该被拒的越权请求
     * 会被当成实现故障，从而把降级链推到一个未必校验租户的备用实现上，越权就这么发生了。
     *
     * <p>取值直接复用平台错误码（{@code A/B/C} 段），语义见
     * {@code AgentErrorCode#isCallerFault()}。
     */
    public static final String DATA_AGENT_CODE = "agentCode";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private McpJsonRpc() {
    }

    /** 共享的 ObjectMapper。Jackson 的 ObjectMapper 配置完成后是线程安全的。 */
    public static ObjectMapper mapper() {
        return MAPPER;
    }

    /** 构造一个数字 id 节点，供客户端生成请求 id 用。 */
    public static JsonNode idNode(long value) {
        return MAPPER.getNodeFactory().numberNode(value);
    }

    public static ObjectNode request(JsonNode id, String method, ObjectNode params) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("jsonrpc", VERSION);
        node.set("id", id);
        node.put("method", method);
        if (params != null) {
            node.set("params", params);
        }
        return node;
    }

    public static ObjectNode notification(String method, ObjectNode params) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("jsonrpc", VERSION);
        node.put("method", method);
        if (params != null) {
            node.set("params", params);
        }
        return node;
    }

    /** 构造成功响应。{@code id} 为 {@code null} 时写 JSON null（仅用于无法解析出 id 的场景）。 */
    public static ObjectNode result(JsonNode id, ObjectNode result) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("jsonrpc", VERSION);
        node.set("id", id == null ? MAPPER.nullNode() : id);
        node.set("result", result == null ? MAPPER.createObjectNode() : result);
        return node;
    }

    /**
     * 构造错误响应。
     *
     * @param agentCode 平台责任方错误码；非空时写进 {@code error.data.agentCode}，
     *                  供对端判断这次失败该记在谁头上
     */
    public static ObjectNode error(JsonNode id, int code, String message, String agentCode) {
        ObjectNode err = MAPPER.createObjectNode();
        err.put("code", code);
        err.put("message", message);
        if (agentCode != null && !agentCode.isBlank()) {
            err.putObject("data").put(DATA_AGENT_CODE, agentCode);
        }
        ObjectNode node = MAPPER.createObjectNode();
        node.put("jsonrpc", VERSION);
        node.set("id", id == null ? MAPPER.nullNode() : id);
        node.set("error", err);
        return node;
    }

    // ------------------------------------------------------------------
    // 消息判别
    // ------------------------------------------------------------------

    /** 是否有非空 {@code method} 字段。 */
    public static boolean hasMethod(JsonNode message) {
        return message != null && message.isObject() && message.path("method").isTextual();
    }

    /** 是否带一个"真的存在且非 null"的 id。 */
    public static boolean hasId(JsonNode message) {
        return message != null && message.isObject() && message.has("id") && !message.get("id").isNull();
    }

    /** 请求：有 method，且带 id。 */
    public static boolean isRequest(JsonNode message) {
        return hasMethod(message) && hasId(message);
    }

    /** 通知：有 method，但不带 id。规范要求对通知不得回复。 */
    public static boolean isNotification(JsonNode message) {
        return hasMethod(message) && !hasId(message);
    }

    /** 响应：没有 method，但带 id。 */
    public static boolean isResponse(JsonNode message) {
        return message != null && message.isObject() && !hasMethod(message) && hasId(message);
    }

    public static String methodOf(JsonNode message) {
        return message == null ? "" : message.path("method").asText("");
    }

    public static JsonNode idOf(JsonNode message) {
        return message == null ? null : message.get("id");
    }

    /**
     * 比较响应 id 与请求 id 是否一致。
     *
     * <p>数字之间按数值比较（{@code 1} 与 {@code 1.0} 视为同一个），
     * 其余按文本比较 —— 这样对端无论用数字还是字符串回显都能正确匹配。
     */
    public static boolean idEquals(JsonNode responseId, JsonNode requestId) {
        if (responseId == null || requestId == null) {
            return false;
        }
        if (responseId.isNumber() && requestId.isNumber()) {
            return responseId.asLong() == requestId.asLong();
        }
        return responseId.asText().equals(requestId.asText());
    }
}
