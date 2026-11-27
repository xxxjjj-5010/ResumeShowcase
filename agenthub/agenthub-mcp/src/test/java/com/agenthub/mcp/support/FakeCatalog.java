package com.agenthub.mcp.support;

import com.agenthub.core.tool.ToolDescriptor;
import com.agenthub.core.tool.ToolRegistry;
import com.agenthub.mcp.server.McpToolCatalog;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * MCP 服务端的工具来源测试替身。
 *
 * <p>记录每次 {@code invoke} 的入参与租户，这样"某个请求根本没被执行"这种断言
 * 才有东西可断言 —— 只断言回来了什么错误，是区分不出
 * "拒绝了"和"执行了但失败了"的。
 */
public final class FakeCatalog implements McpToolCatalog {

    public static final String DEFAULT_SCHEMA = """
            {
              "type": "object",
              "properties": {
                "q": {"type": "string", "description": "查询词"}
              },
              "required": ["q"]
            }
            """;

    private final List<ToolRegistry.RegisteredTool> tools = new ArrayList<>();
    private final Map<String, String> outputs = new HashMap<>();
    private final Map<String, RuntimeException> failures = new HashMap<>();

    /** 每次调用的轨迹，格式 {@code name|args|tenant}。 */
    public final List<String> calls = new CopyOnWriteArrayList<>();

    public FakeCatalog add(String name, String capability, String schemaRaw, String output) {
        tools.add(new ToolRegistry.RegisteredTool(
                new ToolDescriptor(name, capability, "测试工具 " + name, schemaRaw,
                        ToolDescriptor.ToolSource.LOCAL, 1_000L, 100),
                args -> output));
        outputs.put(name, output);
        return this;
    }

    public FakeCatalog add(String name, String capability, String output) {
        return add(name, capability, DEFAULT_SCHEMA, output);
    }

    /** 让指定工具在调用时抛出该异常。 */
    public FakeCatalog failWith(String name, RuntimeException failure) {
        failures.put(name, failure);
        return this;
    }

    @Override
    public List<ToolRegistry.RegisteredTool> tools() {
        return List.copyOf(tools);
    }

    @Override
    public String invoke(ToolRegistry.RegisteredTool tool, String argsJson, String tenantId) {
        String name = tool.descriptor().name();
        calls.add(name + "|" + argsJson + "|" + tenantId);
        RuntimeException failure = failures.get(name);
        if (failure != null) {
            throw failure;
        }
        return outputs.get(name);
    }
}
