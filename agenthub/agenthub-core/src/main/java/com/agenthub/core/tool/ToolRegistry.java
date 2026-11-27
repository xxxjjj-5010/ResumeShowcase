package com.agenthub.core.tool;

import com.agenthub.common.exception.AgentErrorCode;
import com.agenthub.common.exception.AgentException;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 工具注册中心。
 *
 * <p>本地 {@code @Tool} Bean 与外部 MCP 协议工具<b>注册进同一个中心</b>，用统一的数据结构治理。
 * 这是"双向工具治理"的一半：对模型而言，本地工具和 MCP 工具没有区别，都是
 * "一个名字 + 一段描述 + 一个 JSON Schema"。
 *
 * <h2>两条刻意的设计</h2>
 * <ol>
 *   <li><b>同名注册直接抛异常，不做"后注册覆盖前注册"。</b>
 *       静默覆盖是线上最难查的一类 bug：本地的 {@code webSearch} 被 MCP 的
 *       {@code webSearch} 悄悄顶掉，行为变了但没有任何日志。宁可启动时炸掉。</li>
 *   <li><b>按能力查询的结果排序是确定的</b>（priority 升序，再按 name 升序）。
 *       降级链的顺序如果依赖 HashMap 遍历顺序，同一个请求在不同 JVM 上会走不同的工具，
 *       压测结论直接作废。</li>
 * </ol>
 */
public class ToolRegistry {

    private final Map<String, RegisteredTool> byName = new ConcurrentHashMap<>();

    /**
     * 注册一个工具。
     *
     * @throws AgentException 工具名重复
     */
    public void register(ToolDescriptor descriptor, ToolHandler handler) {
        if (descriptor == null || handler == null) {
            throw AgentException.of(AgentErrorCode.PARAM_INVALID, "descriptor/handler 不能为空");
        }
        RegisteredTool tool = new RegisteredTool(descriptor, handler);
        RegisteredTool previous = byName.putIfAbsent(descriptor.name(), tool);
        if (previous != null) {
            throw AgentException.of(AgentErrorCode.PARAM_INVALID,
                    "工具名重复注册: " + descriptor.name()
                            + "（已有来源 " + previous.descriptor().source() + "）");
        }
    }

    public void unregister(String name) {
        byName.remove(name);
    }

    public Optional<RegisteredTool> byName(String name) {
        return name == null ? Optional.empty() : Optional.ofNullable(byName.get(name));
    }

    /**
     * 按<b>能力</b>查询全部实现，已按降级顺序排好。
     *
     * <p>返回的是不可变列表，调用方无法通过修改它影响注册中心。
     */
    public List<RegisteredTool> byCapability(String capability) {
        if (capability == null || capability.isBlank()) {
            return List.of();
        }
        List<RegisteredTool> hit = new ArrayList<>();
        for (RegisteredTool t : byName.values()) {
            if (capability.equals(t.descriptor().capability())) {
                hit.add(t);
            }
        }
        // priority 升序 -> name 升序。两段都用字典序之外的自然序，保证跨 JVM 稳定
        hit.sort(Comparator
                .comparingInt((RegisteredTool t) -> t.descriptor().priority())
                .thenComparing(t -> t.descriptor().name()));
        return List.copyOf(hit);
    }

    /** 已注册的全部能力标识（保持插入顺序，便于日志与调试输出可读）。 */
    public Set<String> capabilities() {
        Set<String> caps = new LinkedHashSet<>();
        byName.values().stream()
                .map(t -> t.descriptor().capability())
                .sorted()
                .forEach(caps::add);
        return Collections.unmodifiableSet(caps);
    }

    /** 某个能力下是否至少有 1 个可用实现。 */
    public boolean supports(String capability) {
        return !byCapability(capability).isEmpty();
    }

    public int size() {
        return byName.size();
    }

    /** 供模型 prompt 使用的工具清单：只暴露 name / capability / description / schema。 */
    public List<ToolDescriptor> descriptors() {
        List<ToolDescriptor> all = new ArrayList<>();
        byName.values().forEach(t -> all.add(t.descriptor()));
        all.sort(Comparator
                .comparing(ToolDescriptor::capability)
                .thenComparingInt(ToolDescriptor::priority)
                .thenComparing(ToolDescriptor::name));
        return List.copyOf(all);
    }

    /**
     * 注册后的工具：描述符 + 执行体。
     *
     * @param descriptor 能力卡片
     * @param handler    执行体，入参是模型给出的 JSON 字符串
     */
    public record RegisteredTool(ToolDescriptor descriptor, ToolHandler handler) {
    }

    /**
     * 工具执行体。
     *
     * <p>刻意用 {@code String -> String} 的极简签名：模型的参数是 JSON，工具的结果最终也要
     * 序列化回 JSON 喂给模型。中间加一层 POJO 只会带来两处映射代码和一堆 DTO。
     */
    @FunctionalInterface
    public interface ToolHandler {

        String handle(String argsJson) throws Exception;
    }
}
