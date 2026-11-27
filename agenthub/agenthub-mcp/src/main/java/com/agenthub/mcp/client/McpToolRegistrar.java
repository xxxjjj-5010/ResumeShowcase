package com.agenthub.mcp.client;

import com.agenthub.core.tool.ToolDescriptor;
import com.agenthub.core.tool.ToolRegistry;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 把 MCP 服务端上发现的工具注册进平台工具注册中心。
 *
 * <h2>为什么名字要加重前缀</h2>
 * 注册中心对同名工具是<b>拒绝注册</b>而非覆盖（见 {@code ToolRegistry} 的注释）。
 * 而远端工具名是对端的自由，完全可能叫 {@code kb-local} —— 和本地实现撞上。
 * 所以这里统一加 {@code mcp__<serverId>__<toolName>} 前缀：
 * <ul>
 *   <li>名字天然唯一，不同 MCP 服务端之间也不会互相撞；</li>
 *   <li>日志和指标里一眼能看出"这次调用跑到了外部"；</li>
 *   <li>这也是 MCP 生态里通用的命名约定，模型见过，不会觉得突兀。</li>
 * </ul>
 *
 * <h2>capability 必须由客户端决定，不能照抄工具名</h2>
 * capability 回答的是"这个工具能干什么"，属于<b>本平台的能力词汇表</b>；
 * 而工具名是对端内部的事。把两者等同起来，会得到一个很尴尬的结果：
 * 远端叫 {@code kb_search}、本地叫 {@code kb-local}，两者明明都是"查知识库"，
 * 却因为名字不同落不到同一个能力下，降级链就永远接不上。
 * 所以这里强制走一个映射函数：返回 {@code null} 表示"这个远端工具我们不要"。
 */
public final class McpToolRegistrar {

    public static final String EXPOSED_NAME_PREFIX = "mcp__";

    /** MCP 工具默认超时。跨进程，给得比本地宽。 */
    public static final long DEFAULT_TIMEOUT_MILLIS = 10_000L;

    /** MCP 工具默认优先级：数字大于本地实现的 100，所以只作为<b>备用</b>出现在降级链后段。 */
    public static final int DEFAULT_PRIORITY = 200;

    /** schema 缺失时的兜底，避免把一个 null 传给下游拼 prompt 的地方。 */
    private static final String FALLBACK_SCHEMA = "{\"type\":\"object\"}";

    private McpToolRegistrar() {
    }

    /**
     * 发现并注册远端工具。
     *
     * @param registry         目标注册中心
     * @param client           已握手的客户端
     * @param serverId         服务端标识，用于构成对外工具名的前缀
     * @param capabilityMapper 远端工具名 → 本平台能力标识；返回 {@code null} 表示不接入这个工具
     * @param tenantSupplier   取当前租户，透传给 {@link McpToolAdapter}
     * @param allowList        只接入这些远端工具；为空表示全部接入
     * @return 本次真正注册成功的条目
     */
    public static List<Registration> register(ToolRegistry registry,
                                              McpClient client,
                                              String serverId,
                                              Function<String, String> capabilityMapper,
                                              Supplier<String> tenantSupplier,
                                              List<String> allowList) {
        List<Registration> registered = new ArrayList<>();
        for (McpToolSpec spec : client.listTools()) {
            if (allowList != null && !allowList.isEmpty() && !allowList.contains(spec.name())) {
                continue;
            }
            String capability = capabilityMapper == null ? spec.name() : capabilityMapper.apply(spec.name());
            if (capability == null || capability.isBlank()) {
                // 映射函数返回 null = "这个远端工具我们不用"。这是有意设计的出口：
                // 远端往往暴露几十个工具，其中大部分本平台并不打算对模型开放。
                continue;
            }

            String exposedName = EXPOSED_NAME_PREFIX + sanitize(serverId) + "__" + sanitize(spec.name());
            if (registry.byName(exposedName).isPresent()) {
                // 注册中心对重名是抛异常而不是覆盖，所以必须先判。
                // 重连、重启、多实例共享注册中心时都会走到这条路径 —— 让它幂等，而不是启动即炸。
                continue;
            }

            ToolDescriptor descriptor = new ToolDescriptor(
                    exposedName,
                    capability,
                    spec.description(),
                    spec.inputSchema() == null ? FALLBACK_SCHEMA : spec.inputSchema().toString(),
                    ToolDescriptor.ToolSource.MCP,
                    DEFAULT_TIMEOUT_MILLIS,
                    DEFAULT_PRIORITY);
            registry.register(descriptor, new McpToolAdapter(client, spec.name(), tenantSupplier));
            registered.add(new Registration(exposedName, capability, spec.name()));
        }
        return List.copyOf(registered);
    }

    /**
     * 清洗工具名，只保留 {@code [A-Za-z0-9_.-]}。
     *
     * <p>为什么要管对端的名字：它要进入模型的 prompt、进入日志、还可能被用作指标标签维度的值。
     * 一个带空格或斜杠的名字会在那些地方各自留下一堆麻烦，而在最靠近源头的地方一次性洗掉最省事。
     */
    private static String sanitize(String raw) {
        if (raw == null || raw.isBlank()) {
            return "unknown";
        }
        return raw.replaceAll("[^A-Za-z0-9_.-]", "_");
    }

    /**
     * 一次成功的接入。
     *
     * @param exposedName    注册进平台后的工具全名（含前缀）
     * @param capability     落到平台的能力标识 —— 降级链就是按它组装的
     * @param remoteToolName 对端命名空间里的原始工具名
     */
    public record Registration(String exposedName, String capability, String remoteToolName) {
    }
}
