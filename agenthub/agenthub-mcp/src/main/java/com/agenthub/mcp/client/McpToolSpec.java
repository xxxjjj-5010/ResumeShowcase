package com.agenthub.mcp.client;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 从 {@code tools/list} 发现的一个远端工具。
 *
 * @param name        远端工具名（在<b>对端</b>的命名空间里唯一）
 * @param description 对端给模型看的描述
 * @param inputSchema 入参 JSON Schema，已是解析好的 JSON <b>对象</b>
 */
public record McpToolSpec(String name, String description, JsonNode inputSchema) {

    public McpToolSpec {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("MCP tool name must not be blank");
        }
    }
}
