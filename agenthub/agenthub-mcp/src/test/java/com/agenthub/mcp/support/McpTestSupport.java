package com.agenthub.mcp.support;

import com.agenthub.mcp.protocol.McpJsonRpc;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * 测试里构造 JSON-RPC 消息的便捷方法，避免每个用例都写一遍 Jackson 的异常包装。
 */
public final class McpTestSupport {

    private McpTestSupport() {
    }

    /** 把一段 JSON 文本解析成 {@link ObjectNode}，解析失败即视为测试自身写错。 */
    public static ObjectNode json(String raw) {
        try {
            return (ObjectNode) McpJsonRpc.mapper().readTree(raw);
        } catch (Exception e) {
            throw new IllegalStateException("测试里的 JSON 写错了: " + raw, e);
        }
    }

    /** 构造一个请求。{@code paramsRaw} 为 {@code null} 时不带 params 字段。 */
    public static ObjectNode request(long id, String method, String paramsRaw) {
        return (ObjectNode) McpJsonRpc.request(
                McpJsonRpc.idNode(id), method, paramsRaw == null ? null : json(paramsRaw));
    }

    /** 构造一个通知（无 id）。 */
    public static ObjectNode notification(String method, String paramsRaw) {
        return McpJsonRpc.notification(method, paramsRaw == null ? null : json(paramsRaw));
    }

    /** 构造请求的原始文本行，供 stdio 层测试喂输入。 */
    public static String requestLine(long id, String method, String paramsRaw) {
        return request(id, method, paramsRaw).toString();
    }

    /** 构造通知的原始文本行。 */
    public static String notificationLine(String method, String paramsRaw) {
        return notification(method, paramsRaw).toString();
    }

    /** {@code tools/call} 的 params，带租户元信息。 */
    public static String callParams(String toolName, String argumentsRaw, String tenantId) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"name\":\"").append(toolName).append("\"");
        sb.append(",\"arguments\":").append(argumentsRaw == null ? "{}" : argumentsRaw);
        if (tenantId != null) {
            sb.append(",\"_meta\":{\"tenantId\":\"").append(tenantId).append("\"}");
        }
        sb.append('}');
        return sb.toString();
    }

    /**
     * 客户端侧要传的 {@code params._meta}。
     *
     * <p>注意它<b>不是</b>可有可无的装饰：服务端对缺租户的调用是 fail-closed，
     * 所以任何一个想走到"正常路径"的客户端用例都必须带上它。
     * 这一点由 {@code McpServerSessionTest.missingTenantInMetaFailsClosed} 从另一侧钉住。
     */
    public static ObjectNode tenantMeta(String tenantId) {
        return McpJsonRpc.mapper().createObjectNode().put("tenantId", tenantId);
    }
}
