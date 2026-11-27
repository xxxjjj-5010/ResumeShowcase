package com.agenthub.mcp.server;

/**
 * 服务端自述信息，握手时回给客户端。
 *
 * @param name    服务标识，客户端会用它给工具名加前缀（{@code mcp__<name>__<tool>}），
 *                所以它同时是"命名空间"，改它等于改所有工具的对外名字
 * @param version 服务版本，用于排障时判断对端跑的是哪一版
 */
public record McpServerInfo(String name, String version) {

    public McpServerInfo {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("MCP server name must not be blank");
        }
        if (version == null || version.isBlank()) {
            throw new IllegalArgumentException("MCP server version must not be blank");
        }
    }
}
