package com.agenthub.mcp.server;

import com.agenthub.common.exception.AgentErrorCode;
import com.agenthub.common.exception.AgentException;
import com.agenthub.core.tool.ToolDescriptor;
import com.agenthub.core.tool.ToolRegistry;
import com.agenthub.mcp.protocol.McpJsonRpc;
import com.agenthub.mcp.protocol.McpMethod;
import com.agenthub.mcp.protocol.McpProtocolVersion;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * MCP 服务端会话状态机。
 *
 * <p>输入一条 JSON-RPC 消息，输出一条响应（或 {@code Optional.empty()} 表示"不该回复"）。
 * 没有 IO、没有线程、没有 Spring —— 所以整个协议行为（含各类错误分支）都能用纯单测钉死。
 * 传输层只做"读一行、喂进来、把结果写一行出去"。
 *
 * <h2>三个最容易做错的地方，都在这里被显式处理</h2>
 * <ol>
 *   <li><b>通知不得回复。</b> 收到 {@code notifications/initialized} 时返回
 *       {@link Optional#empty()}。给它回一条 {@code id:null} 的响应，对端会报
 *       "Unexpected response to notification"。</li>
 *   <li><b>"工具执行失败"不是"协议错误"。</b> 工具跑起来了但抛异常，必须返回
 *       {@code result.isError = true} 的<b>成功响应</b>；只有"方法不存在/参数不合法"
 *       这类协议层问题才用 JSON-RPC {@code error}。搞反的后果很实际：
 *       模型能对前者做出反应（换参数、换工具），对后者只能干看着。</li>
 *   <li><b>权限上下文不能来自 {@code arguments}。</b> {@code arguments} 是模型生成的，
 *       而模型可以被用户输入影响。所以租户只从 {@code params._meta}（受信传输侧）读，
 *       且一旦发现 {@code arguments} 里出现 {@code tenantId} 就直接拒绝 —— 不是静默忽略。
 *       静默忽略会把一次"提示注入尝试"变成一条看不见的正常日志。</li>
 * </ol>
 *
 * <h2>一个刻意的严格选择：必须收到 initialized 通知才放行业务方法</h2>
 * 规范要求客户端在收到 {@code initialize} 响应后补发 {@code notifications/initialized}。
 * 这里把它做成硬门禁，且错误信息会区分"压根没发 initialize"和"发了 initialize 但没发通知"
 * 两种情况。原因很实际：半初始化的会话不会当场报错，它会在后面某个字段上以莫名其妙的方式炸掉，
 * 而那时候已经离根因很远了。宁可现在返回一句能直接指明缺哪一步的错误。
 */
public final class McpServerSession {

    private static final System.Logger LOG = System.getLogger(McpServerSession.class.getName());
    private static final ObjectMapper MAPPER = McpJsonRpc.mapper();

    /** 租户字段名。只从 {@code params._meta} 读，绝不从 {@code params.arguments} 读。 */
    public static final String TENANT_META_FIELD = "tenantId";

    private final McpServerInfo serverInfo;
    private final McpToolCatalog catalog;
    /** 暴露的工具，顺序确定 —— tools/list 的返回顺序直接取它。 */
    private final List<ToolRegistry.RegisteredTool> ordered;
    private final Map<String, ToolRegistry.RegisteredTool> byName;

    private boolean initializeRequested;
    private boolean ready;
    private String negotiatedVersion = McpProtocolVersion.LATEST;
    private int callCount;

    public McpServerSession(McpServerInfo serverInfo, McpToolCatalog catalog) {
        if (serverInfo == null) {
            throw new IllegalArgumentException("serverInfo must not be null");
        }
        if (catalog == null) {
            throw new IllegalArgumentException("catalog must not be null");
        }
        this.serverInfo = serverInfo;
        this.catalog = catalog;

        List<ToolRegistry.RegisteredTool> tools = catalog.tools();
        Map<String, ToolRegistry.RegisteredTool> index = new LinkedHashMap<>();
        for (ToolRegistry.RegisteredTool tool : tools) {
            String name = tool.descriptor().name();
            if (index.putIfAbsent(name, tool) != null) {
                throw new IllegalArgumentException("MCP 暴露的工具名重复: " + name);
            }
        }
        this.ordered = List.copyOf(tools);
        this.byName = Map.copyOf(index);
    }

    /**
     * 处理一条 JSON-RPC 消息。
     *
     * @return 需要回给客户端的响应；{@link Optional#empty()} 表示这是一条通知，按规范不得回复
     */
    public Optional<ObjectNode> handle(JsonNode message) {
        if (message == null || !message.isObject()) {
            return Optional.of(McpJsonRpc.error(null, McpJsonRpc.INVALID_REQUEST,
                    "报文必须是 JSON-RPC 对象", null));
        }
        if (!McpJsonRpc.VERSION.equals(message.path("jsonrpc").asText(""))) {
            return Optional.of(McpJsonRpc.error(McpJsonRpc.idOf(message), McpJsonRpc.INVALID_REQUEST,
                    "jsonrpc 字段必须是 \"" + McpJsonRpc.VERSION + "\"", null));
        }
        if (McpJsonRpc.isResponse(message)) {
            // 本服务端不向客户端发起反向请求（不实现 sampling / elicitation），
            // 所以收到响应无法归属。记一笔日志即可，回错误反而会引发对端的错误处理风暴。
            LOG.log(System.Logger.Level.WARNING, "收到客户端主动发来的响应，本会话不发起反向请求，已忽略");
            return Optional.empty();
        }
        if (!McpJsonRpc.hasMethod(message)) {
            return Optional.of(McpJsonRpc.error(McpJsonRpc.idOf(message), McpJsonRpc.INVALID_REQUEST,
                    "缺少 method 字段", null));
        }

        String method = McpJsonRpc.methodOf(message);
        ObjectNode params = asObject(message.path("params"));

        if (McpJsonRpc.isNotification(message)) {
            onNotification(method);
            // 关键：通知不产生响应。这里返回 empty 而不是 null 响应，让"忘记处理"变成编译期可见的事。
            return Optional.empty();
        }

        JsonNode id = McpJsonRpc.idOf(message);

        // initialize 与 ping 是仅有的两个可以在未就绪时调用的方法
        if (McpMethod.INITIALIZE.equals(method)) {
            return Optional.of(onInitialize(id, params));
        }
        if (McpMethod.PING.equals(method)) {
            return Optional.of(McpJsonRpc.result(id, MAPPER.createObjectNode()));
        }
        if (!ready) {
            return Optional.of(McpJsonRpc.error(id, McpJsonRpc.INVALID_REQUEST, notReadyReason(), null));
        }

        return Optional.of(switch (method) {
            case McpMethod.TOOLS_LIST -> onToolsList(id);
            case McpMethod.TOOLS_CALL -> onToolsCall(id, params);
            default -> McpJsonRpc.error(id, McpJsonRpc.METHOD_NOT_FOUND, "未实现的方法: " + method, null);
        });
    }

    // ------------------------------------------------------------------
    // 生命周期
    // ------------------------------------------------------------------

    private ObjectNode onInitialize(JsonNode id, ObjectNode params) {
        String clientVersion = params.path("protocolVersion").asText("");
        negotiatedVersion = McpProtocolVersion.negotiate(clientVersion);
        initializeRequested = true;

        String clientName = params.path("clientInfo").path("name").asText("unknown");
        if (!McpProtocolVersion.supports(clientVersion)) {
            LOG.log(System.Logger.Level.WARNING,
                    "客户端协议版本 [" + clientVersion + "] 不在支持列表内，回落到 " + negotiatedVersion);
        }

        ObjectNode result = MAPPER.createObjectNode();
        result.put("protocolVersion", negotiatedVersion);
        ObjectNode capabilities = result.putObject("capabilities");
        // 只声明 tools。本实现不推送 notifications/tools/list_changed，
        // 所以这里刻意<b>不</b>写 listChanged:true —— 声明一个做不到的能力，
        // 会让客户端一直等一个永远不来的通知。
        capabilities.putObject("tools");
        ObjectNode info = result.putObject("serverInfo");
        info.put("name", serverInfo.name());
        info.put("version", serverInfo.version());

        LOG.log(System.Logger.Level.INFO, "initialize: client=" + clientName
                + " clientVersion=" + clientVersion + " negotiated=" + negotiatedVersion
                + " tools=" + ordered.size());
        return McpJsonRpc.result(id, result);
    }

    private void onNotification(String method) {
        switch (method) {
            case McpMethod.NOTIFICATION_INITIALIZED -> {
                ready = true;
                LOG.log(System.Logger.Level.INFO, "会话就绪（已收到 notifications/initialized）");
            }
            case McpMethod.NOTIFICATION_CANCELLED ->
                    LOG.log(System.Logger.Level.INFO, "客户端取消了一个请求（本实现无长任务，忽略）");
            default -> LOG.log(System.Logger.Level.DEBUG, "忽略未处理的通知: " + method);
        }
    }

    private String notReadyReason() {
        return initializeRequested
                ? "会话尚未就绪：已收到 initialize，但还没收到 notifications/initialized"
                : "服务端尚未初始化：必须先发送 initialize 请求";
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------

    private ObjectNode onToolsList(JsonNode id) {
        ObjectNode result = MAPPER.createObjectNode();
        ArrayNode tools = result.putArray("tools");
        for (ToolRegistry.RegisteredTool tool : ordered) {
            ToolDescriptor descriptor = tool.descriptor();
            ObjectNode node = tools.addObject();
            node.put("name", descriptor.name());
            node.put("description", descriptor.description());
            node.set("inputSchema", schemaNode(descriptor));
        }
        return McpJsonRpc.result(id, result);
    }

    /**
     * 取 {@code inputSchema} 的 JSON 节点。
     *
     * <p>规范要求它是一个 JSON Schema <b>对象</b>，而平台内部的 {@code ToolDescriptor}
     * 把它存成了字符串。这里必须解析成对象再放进去 —— 直接塞字符串的话，
     * 客户端拿到的是 {@code "inputSchema": "{\"type\":\"object\",...}"}，
     * 严格实现会因为类型不对而拒绝整份清单。
     *
     * <p>解析不出来时退化成一个"允许任意字段"的空对象，<b>而不是抛异常</b>：
     * 一个工具的 schema 写坏了，不该连累同一份清单里的其他所有工具一起消失。
     */
    private static JsonNode schemaNode(ToolDescriptor descriptor) {
        JsonNode parsed = parseJson(descriptor.inputSchema());
        // 兼容"schema 本身被当成 JSON 字符串又包了一层"的情况
        if (parsed != null && parsed.isTextual()) {
            parsed = parseJson(parsed.asText());
        }
        if (parsed == null || !parsed.isObject()) {
            ObjectNode fallback = MAPPER.createObjectNode();
            fallback.put("type", "object");
            return fallback;
        }
        return parsed;
    }

    private static JsonNode parseJson(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return MAPPER.readTree(raw);
        } catch (Exception e) {
            return null;
        }
    }

    private ObjectNode onToolsCall(JsonNode id, ObjectNode params) {
        String name = params.path("name").asText("");
        if (name.isBlank()) {
            return McpJsonRpc.error(id, McpJsonRpc.INVALID_PARAMS, "tools/call 缺少 params.name", null);
        }
        ToolRegistry.RegisteredTool tool = byName.get(name);
        if (tool == null) {
            // 规范把"未知工具名"归到 invalid params，而不是"工具执行失败"。
            // 两者的含义完全不同：前者是"你手上的清单过期了"，后者是"工具跑了但没成功"。
            return McpJsonRpc.error(id, McpJsonRpc.INVALID_PARAMS,
                    "未暴露的工具: " + name + "；当前暴露 " + ordered.size() + " 个", null);
        }

        ObjectNode arguments = asObject(params.path("arguments"));
        if (arguments.has(TENANT_META_FIELD)) {
            // 不是静默忽略，而是明确拒绝：静默忽略会让一次提示注入尝试消失在一行正常日志里。
            // 所以拒绝之外还必须留痕 —— 否则"看得见"只做到了对端那一侧，
            // 而运维手上这个长驻进程的日志里，这次注入尝试是不存在的。
            LOG.log(System.Logger.Level.WARNING,
                    "拒绝一次疑似提示注入：arguments 里出现了 " + TENANT_META_FIELD
                            + "（工具 " + name + "）");
            return McpJsonRpc.error(id, McpJsonRpc.INVALID_PARAMS,
                    "arguments 中不允许出现 " + TENANT_META_FIELD
                            + "：权限上下文只能来自受信传输（params._meta），不能来自模型生成的参数",
                    AgentErrorCode.AUTH_FORBIDDEN.getCode());
        }
        String tenantId = params.path("_meta").path(TENANT_META_FIELD).asText("");
        if (tenantId.isBlank()) {
            LOG.log(System.Logger.Level.WARNING,
                    "拒绝无租户身份的调用：缺少 params._meta." + TENANT_META_FIELD + "（工具 " + name + "）");
            return McpJsonRpc.error(id, McpJsonRpc.INVALID_PARAMS,
                    "缺少 params._meta." + TENANT_META_FIELD + "：拒绝在没有租户身份的情况下执行",
                    AgentErrorCode.AUTH_REQUIRED.getCode());
        }

        callCount++;
        long startedAt = System.nanoTime();
        try {
            String output = catalog.invoke(tool, arguments.toString(), tenantId);
            ObjectNode result = MAPPER.createObjectNode();
            result.putArray("content").addObject().put("type", "text").put("text", output == null ? "" : output);
            result.put("isError", false);
            // 每次调用都留一行。这个进程可能连着跑几个月，没有这行日志的话
            // "工具到底有没有被调用过"就只能靠猜 —— 而它恰恰是最常被问的那个问题。
            LOG.log(System.Logger.Level.INFO, callLog("ok", name, tenantId, startedAt, null));
            return McpJsonRpc.result(id, result);
        } catch (AgentException e) {
            if (e.isCallerFault()) {
                // 调用方责任必须跨进程透传，不能退化成 isError:true。
                // 退化的后果很具体：对端的 ToolInvoker 会把"这次请求不合法"
                // 理解成"这个实现不健康"，于是降级到备用实现 ——
                // 而换一个实现不可能让一个越权的请求变合法。
                LOG.log(System.Logger.Level.WARNING,
                        callLog("callerFault", name, tenantId, startedAt, e.getCode() + " " + e.getMessage()));
                return McpJsonRpc.error(id, McpJsonRpc.INVALID_PARAMS, e.getMessage(), e.getCode());
            }
            LOG.log(System.Logger.Level.WARNING,
                    callLog("toolError", name, tenantId, startedAt, describe(e)));
            return toolErrorResult(id, describe(e));
        } catch (Exception e) {
            LOG.log(System.Logger.Level.WARNING,
                    callLog("toolError", name, tenantId, startedAt, describe(e)));
            return toolErrorResult(id, describe(e));
        }
    }

    private String callLog(String outcome, String toolName, String tenantId, long startedAt, String detail) {
        return "tools/call #" + callCount + " tool=" + toolName + " tenant=" + tenantId
                + " " + outcome + " elapsedMs=" + ((System.nanoTime() - startedAt) / 1_000_000L)
                + (detail == null ? "" : " detail=" + detail);
    }

    /**
     * "工具跑起来了但失败了" —— 按规范返回 {@code isError:true} 的成功响应。
     *
     * <p>这条分支和 {@code error} 的区别是 MCP 里最值得记住的一处设计：
     * 协议错误表示"我们俩说话的方式有问题"，模型对此无能为力；
     * 工具错误表示"这次操作没成功"，模型可以据此换参数或换工具。
     * 把工具错误写成协议错误，等于剥夺了 Agent 的自纠能力。
     */
    private static ObjectNode toolErrorResult(JsonNode id, String detail) {
        ObjectNode result = MAPPER.createObjectNode();
        result.putArray("content").addObject().put("type", "text").put("text", detail);
        result.put("isError", true);
        return McpJsonRpc.result(id, result);
    }

    private static ObjectNode asObject(JsonNode node) {
        return node != null && node.isObject() ? (ObjectNode) node : MAPPER.createObjectNode();
    }

    private static String describe(Throwable e) {
        String msg = e.getMessage();
        return e.getClass().getSimpleName() + (msg == null ? "" : ": " + msg);
    }

    // ------------------------------------------------------------------
    // 观测
    // ------------------------------------------------------------------

    /** 本次会话协商出的协议版本。 */
    public String negotiatedVersion() {
        return negotiatedVersion;
    }

    /** 是否已收到 initialized 通知（即业务方法是否已放行）。 */
    public boolean ready() {
        return ready;
    }

    /** 已执行的 tools/call 次数。 */
    public int callCount() {
        return callCount;
    }

    /** 暴露的工具数量。 */
    public int toolCount() {
        return ordered.size();
    }
}
