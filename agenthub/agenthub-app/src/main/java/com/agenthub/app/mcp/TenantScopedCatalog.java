package com.agenthub.app.mcp;

import com.agenthub.app.tenant.TenantContext;
import com.agenthub.core.tool.ToolDescriptor;
import com.agenthub.core.tool.ToolRegistry;
import com.agenthub.mcp.server.McpToolCatalog;

import java.util.ArrayList;
import java.util.List;

/**
 * 把平台注册中心里的工具暴露给 MCP 客户端，并把调用放进租户上下文里执行。
 *
 * <p>这一层很薄，但它是"协议"和"业务"之间唯一的分界：
 * 协议层（{@code agenthub-mcp}）只负责把消息翻译成一次调用，
 * 而"调用前要装什么上下文、按谁的身份执行"属于这个部署的策略，放在应用层。
 */
public final class TenantScopedCatalog implements McpToolCatalog {

    private final ToolRegistry registry;

    public TenantScopedCatalog(ToolRegistry registry) {
        if (registry == null) {
            throw new IllegalArgumentException("registry must not be null");
        }
        this.registry = registry;
    }

    @Override
    public List<ToolRegistry.RegisteredTool> tools() {
        // 用 descriptors() 的顺序（按 capability -> priority -> name 排好）来保证
        // tools/list 的返回顺序确定 —— 顺序会进模型的 prompt，不确定就是行为不确定
        List<ToolRegistry.RegisteredTool> tools = new ArrayList<>();
        for (ToolDescriptor descriptor : registry.descriptors()) {
            registry.byName(descriptor.name()).ifPresent(tools::add);
        }
        return List.copyOf(tools);
    }

    @Override
    public String invoke(ToolRegistry.RegisteredTool tool, String argsJson, String tenantId) throws Exception {
        // 租户由协议层从受信传输（params._meta）取出后传进来。
        // 用 callWith 而不是裸 set：这个进程是长驻的，且同一连接上会先后处理多个租户，
        // 执行完必须把上下文还原，否则下一个请求会继承上一个租户的身份。
        return TenantContext.callWith(tenantId, () -> tool.handler().handle(argsJson));
    }
}
