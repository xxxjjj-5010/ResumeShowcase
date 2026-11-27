package com.agenthub.mcp.client;

/**
 * 握手结果。
 *
 * @param protocolVersion 双方协商一致的协议版本（服务端可能回落到它自己支持的版本）
 * @param serverName      服务端标识，同时被用作远端工具的命名空间
 * @param serverVersion   服务端版本
 */
public record McpInitializeResult(String protocolVersion, String serverName, String serverVersion) {
}
