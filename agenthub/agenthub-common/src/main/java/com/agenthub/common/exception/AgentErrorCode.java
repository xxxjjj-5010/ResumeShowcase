package com.agenthub.common.exception;

/**
 * Agent 平台错误码。
 *
 * <p>分段：
 * <pre>
 *   A0xxx  用户端：参数非法、租户越权、配额超限
 *   B0xxx  系统：模型不可用、工具全部降级失败、向量库超时
 *   C0xxx  第三方：模型供应商返回错误、MCP 服务端不可达
 * </pre>
 */
public enum AgentErrorCode {

    PARAM_INVALID("A0001", "参数校验失败"),
    METHOD_NOT_ALLOWED("A0002", "请求方法不支持"),
    RESOURCE_NOT_FOUND("A0003", "请求的资源不存在"),
    MEDIA_TYPE_UNSUPPORTED("A0004", "请求内容类型不支持"),
    AUTH_REQUIRED("A0401", "未登录或登录已过期"),
    AUTH_FORBIDDEN("A0402", "无权访问该资源"),
    TENANT_MISMATCH("A0403", "资源不属于当前租户"),
    REQUEST_CANCELLED("A0404", "请求已被取消"),
    QUOTA_EXCEEDED("A0501", "Token 配额已用尽"),
    /**
     * 限流拒绝。
     *
     * <p>与 {@link #QUOTA_EXCEEDED} 分开是两个不同的事实：配额是"这个周期你已经用完了"，
     * 等到下个周期就好；限流是"你这一刻发得太快"，等几秒就好。
     * 合成一个码的话，前端既不知道该劝用户"明天再来"还是"稍等重试"，
     * 也拿不到正确的 Retry-After。
     */
    RATE_LIMITED("A0502", "请求过于频繁，请稍后重试"),

    MODEL_UNAVAILABLE("B0001", "模型服务暂时不可用"),
    MODEL_TIMEOUT("B0002", "模型响应超时"),
    TOOL_ALL_DEGRADED("B0101", "该能力的全部工具均不可用"),
    TOOL_TIMEOUT("B0102", "工具调用超时"),
    VECTOR_STORE_ERROR("B0201", "向量检索失败"),
    AGENT_STEP_LIMIT("B0301", "智能体推理步数达到上限"),
    SEMANTIC_CACHE_ERROR("B0202", "语义缓存读写失败"),

    MCP_SERVER_UNREACHABLE("C0101", "MCP 服务端不可达"),
    MODEL_PROVIDER_ERROR("C0102", "模型供应商返回错误"),
    /** MCP 服务端回了一个 {@code isError:true} 的<b>成功</b>响应：工具跑起来了但这次没成功。 */
    MCP_TOOL_FAILED("C0103", "MCP 工具执行失败");

    private final String code;
    private final String message;

    AgentErrorCode(String code, String message) {
        this.code = code;
        this.message = message;
    }

    public String getCode() {
        return code;
    }

    public String getMessage() {
        return message;
    }

    /**
     * 责任方是不是调用方。
     *
     * <p>判据就是分段本身：{@code A0xxx} 这一段全是"这次请求不合法 / 越权 / 超配额"，
     * 它的成立与否只取决于请求本身，跟哪个实现在处理它无关。
     *
     * <p>这个区分不只是文案问题。调用方责任的失败<b>既不该计入熔断</b>
     * （否则一批无租户的请求就能把健康的工具打成冷却），
     * <b>也不该被降级链包成 {@code TOOL_ALL_DEGRADED}</b>
     * （否则接口层会把 401 当 5xx 返回，而且换一个备用实现也不可能让越权的请求变合法）。
     * 具体处理见 {@code ToolInvoker#invoke}。
     */
    public boolean isCallerFault() {
        return code.charAt(0) == 'A';
    }

    /**
     * 按错误码字符串判断责任方，供只持有 code 的场景使用。
     *
     * <p>{@code null} 或空串一律返回 {@code false} —— 判不出责任方时按"系统侧问题"处理，
     * 宁可多熔断一次，也不要因为一个空码就把真实的故障当调用方错误放掉。
     */
    public static boolean isCallerFault(String code) {
        return code != null && !code.isEmpty() && code.charAt(0) == 'A';
    }

    /**
     * 按错误码字符串反查枚举。
     *
     * <p>跨进程场景（MCP）下，对端只能传错误码<b>字符串</b>过来 ——
     * 枚举名是 Java 的实现细节，写进协议就绑死了语言。所以这一侧必须能反查回来。
     *
     * @return 认识的码返回枚举；不认识的返回 {@link java.util.Optional#empty()}，
     *         由调用方决定兜底成什么（通常是"第三方不可达"），
     *         而不是硬塞一个默认值 —— 把未知码谎报成已知码会让排障方向彻底跑偏
     */
    public static java.util.Optional<AgentErrorCode> fromCode(String code) {
        if (code == null) {
            return java.util.Optional.empty();
        }
        for (AgentErrorCode candidate : values()) {
            if (candidate.code.equals(code)) {
                return java.util.Optional.of(candidate);
            }
        }
        return java.util.Optional.empty();
    }
}
