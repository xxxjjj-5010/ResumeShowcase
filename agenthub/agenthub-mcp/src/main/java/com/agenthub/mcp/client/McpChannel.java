package com.agenthub.mcp.client;

import java.io.IOException;
import java.util.concurrent.TimeoutException;

/**
 * MCP 消息通道：以"一行一条 JSON-RPC 消息"为单位收发。
 *
 * <p>刻意停在"行"这一层，不在这里做 JSON 解析，也不做请求/响应关联。
 * 这样换传输（stdio → Streamable HTTP）时只需要再写一个实现，
 * 而握手、错误码映射、超时这些真正的复杂性一行都不用动。
 *
 * <p>读取带超时是必须的：stdio 通道上对端卡死时 {@code read} 会永久阻塞，
 * 而 Agent 的一次对话有 deadline，不能让一个卡住的服务端把整个请求拖到天荒地老。
 */
public interface McpChannel extends AutoCloseable {

    /** 写一条消息（实现负责补换行并 <b>flush</b>）。 */
    void writeLine(String json) throws IOException;

    /**
     * 读一条消息。
     *
     * @return 一行原文；{@code null} 表示对端已关闭连接（EOF）
     * @throws TimeoutException 在给定时间内没有读到任何一行
     */
    String readLine(long timeoutMillis) throws IOException, TimeoutException;

    @Override
    void close();
}
