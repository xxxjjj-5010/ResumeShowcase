package com.agenthub.mcp.protocol;

/**
 * MCP 方法名常量。
 *
 * <p>写成常量而不是散落的字符串字面量，是因为方法名是<b>跨进程契约</b>：
 * 拼错一个字母不会编译报错，只会在运行期以一个 {@code -32601 Method not found} 的形式出现，
 * 而那个错误里根本不会提示"你拼错了"。集中在一处至少让比对变得容易。
 */
public final class McpMethod {

    /** 生命周期第一步。唯一的"可以在未初始化状态下调用"的业务方法。 */
    public static final String INITIALIZE = "initialize";

    /** 初始化完成通知。注意它是 <b>通知</b>：规范明确要求服务端不要回复它。 */
    public static final String NOTIFICATION_INITIALIZED = "notifications/initialized";

    /** 取消某个进行中的请求。同样是通知，不回复。 */
    public static final String NOTIFICATION_CANCELLED = "notifications/cancelled";

    /** 工具清单发生变化。同样是通知，不回复。 */
    public static final String NOTIFICATION_TOOLS_CHANGED = "notifications/tools/list_changed";

    /** 探活。允许在初始化之前调用。 */
    public static final String PING = "ping";

    /** 列工具。 */
    public static final String TOOLS_LIST = "tools/list";

    /** 调工具。 */
    public static final String TOOLS_CALL = "tools/call";

    private McpMethod() {
    }
}
