package com.agenthub.mcp.client;

/**
 * 一次 {@code tools/call} 的结果。
 *
 * @param text    文本内容块拼接后的结果；若对端只回了非文本块，则为空串
 * @param isError 对端明确标记的"工具执行失败"。
 *                <b>注意</b>：这是"请求成功、操作失败"，与 JSON-RPC 协议错误是两回事。
 *                前者说明工具本身还在正常工作，后者说明双方说的不是一回事。
 */
public record McpToolResult(String text, boolean isError) {
}
