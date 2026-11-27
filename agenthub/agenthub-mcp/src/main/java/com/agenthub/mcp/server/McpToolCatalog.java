package com.agenthub.mcp.server;

import com.agenthub.core.tool.ToolRegistry;

import java.util.List;

/**
 * MCP 服务端要暴露的工具来源。
 *
 * <h2>为什么是接口而不是直接吃一个 ToolRegistry</h2>
 * 协议层只该负责"把消息翻译成一次调用"，不该知道调用前后要做什么。
 * 而真实场景里调用前后几乎总是有事：装租户上下文、开审计、限流。
 * 这些都属于"这个部署怎么用工具"，而不是"协议怎么规定"。
 * 抽成接口以后，协议会话的测试可以塞一个纯内存实现，完全不用碰租户线程本地变量。
 *
 * <p>实现侧可以直接复用 {@code ToolRegistry}：本地工具与 MCP 工具在注册中心里本就是一视同仁的，
 * 所以"把已注册的工具暴露出去"这件事本身就是一次遍历。
 */
public interface McpToolCatalog {

    /**
     * 要暴露的工具，<b>顺序即 tools/list 的返回顺序</b>。
     *
     * <p>顺序必须确定。若实现返回的是一个无序集合的遍历结果，
     * 同一个服务端在不同 JVM 上会给客户端两份不同的工具清单顺序 ——
     * 而顺序会进入模型的 prompt，行为差异会直接体现为"换了台机器回答就变了"。
     */
    List<ToolRegistry.RegisteredTool> tools();

    /**
     * 以指定租户身份执行工具。
     *
     * @param tool     要执行的工具（来自 {@link #tools()}）
     * @param argsJson 模型生成的参数 JSON
     * @param tenantId 调用方身份，<b>来自受信传输</b>（{@code params._meta}），
     *                 不是 {@code arguments} 里的任何字段
     * @return 工具输出，通常已是 JSON 字符串
     */
    String invoke(ToolRegistry.RegisteredTool tool, String argsJson, String tenantId) throws Exception;
}
