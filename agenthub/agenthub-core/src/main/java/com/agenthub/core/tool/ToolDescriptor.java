package com.agenthub.core.tool;

/**
 * 工具描述符 —— 给模型看的"能力卡片"。
 *
 * <h2>为什么要有 {@code capability} 这一层</h2>
 * 工具名是<b>实现</b>层面的标识（{@code webSearchByBing}、{@code webSearchByMcp}），
 * 而模型真正需要的是<b>能力</b>（"我要联网搜一下"）。如果直接让模型选工具名，会出现两个问题：
 * <ol>
 *   <li>同一个能力注册了多个实现时（本地实现 + 外部 MCP 实现），模型会在它们之间随机摇摆，
 *       行为不可预期；</li>
 *   <li>某个实现挂了，模型不知道该换谁 —— 它甚至不知道还有别的实现存在。</li>
 * </ol>
 * 引入 capability 后，模型只表达"我要联网搜索"，由 {@link ToolInvoker} 按 {@code priority}
 * 依次尝试该能力下的实现。降级逻辑集中在服务端，模型完全不需要理解降级这件事。
 *
 * @param name         工具唯一标识，同一注册中心内不可重复
 * @param capability   能力标识，形如 {@code web.search}；一个能力可挂多个实现
 * @param description  自然语言描述，会被拼进模型 prompt，所以要写清"什么时候用"
 * @param inputSchema  入参的 JSON Schema 字符串，用于约束模型输出与做参数校验
 * @param source       来源：本地 Bean 还是外部 MCP 服务端
 * @param timeoutMillis 单次调用超时，超时即视为该实现失败并降级到下一个
 * @param priority     同一能力内的优先级，数字小的先用
 */
public record ToolDescriptor(
        String name,
        String capability,
        String description,
        String inputSchema,
        ToolSource source,
        long timeoutMillis,
        int priority) {

    public ToolDescriptor {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("tool name must not be blank");
        }
        if (capability == null || capability.isBlank()) {
            throw new IllegalArgumentException("capability must not be blank: tool=" + name);
        }
        if (timeoutMillis <= 0) {
            throw new IllegalArgumentException("timeoutMillis must be positive: tool=" + name);
        }
        if (source == null) {
            throw new IllegalArgumentException("source must not be null: tool=" + name);
        }
    }

    /** 工具来源。MCP 工具与本地工具在注册中心里被一视同仁地治理，差异只体现在这个字段。 */
    public enum ToolSource {

        /** 进程内的 {@code @Tool} Bean。 */
        LOCAL,

        /** 通过 MCP 协议接入的外部工具。 */
        MCP;

        public boolean isRemote() {
            return this == MCP;
        }
    }

    /** 便捷构造：本地工具默认 3 秒超时。 */
    public static ToolDescriptor local(String name, String capability, String description, String inputSchema) {
        return new ToolDescriptor(name, capability, description, inputSchema, ToolSource.LOCAL, 3_000L, 100);
    }

    /** 便捷构造：MCP 工具默认 10 秒超时（跨进程、可能跨网络，给宽一点）。 */
    public static ToolDescriptor mcp(String name, String capability, String description, String inputSchema) {
        return new ToolDescriptor(name, capability, description, inputSchema, ToolSource.MCP, 10_000L, 200);
    }
}
