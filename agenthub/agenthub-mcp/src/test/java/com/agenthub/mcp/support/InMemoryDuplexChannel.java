package com.agenthub.mcp.support;

import com.agenthub.mcp.client.McpChannel;
import com.agenthub.mcp.protocol.McpJsonRpc;
import com.agenthub.mcp.server.McpServerSession;
import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 把客户端与真实的服务端会话在<b>同一个进程内</b>对接起来的双向通道。
 *
 * <h2>为什么不直接 mock 掉 client.callTool</h2>
 * 因为那样测不到真正值得测的东西：客户端发出去的字段名对不对、
 * 服务端认不认这个 {@code _meta}、错误码在两侧的语义是否一致 ——
 * 这些恰恰是"两个进程各自都通过单测、连起来却不通"的全部原因。
 * 这里让 {@link com.agenthub.mcp.client.McpClient} 真的走一遍
 * {@link McpServerSession#handle}，等于在零成本的前提下做了一次真集成。
 *
 * <p>唯一的差别是序列化边界被跨过了（对象直接传，没经过字节流）。
 * 所以字节层面的问题（编码、flush、换行）留给 stdio 层的用例去覆盖。
 */
public final class InMemoryDuplexChannel implements McpChannel {

    private final McpServerSession server;
    private final BlockingQueue<String> inbound = new LinkedBlockingQueue<>();
    private final List<String> outbound = new CopyOnWriteArrayList<>();
    private volatile boolean closed;

    public InMemoryDuplexChannel(McpServerSession server) {
        this.server = server;
    }

    /** 客户端写出去的所有原始行，按顺序。 */
    public List<String> outbound() {
        return List.copyOf(outbound);
    }

    /** 手工往客户端的方向塞一行原文，用来模拟"对端混进了非协议内容"。 */
    public void injectLine(String raw) {
        inbound.offer(raw);
    }

    @Override
    public void writeLine(String json) throws IOException {
        if (closed) {
            throw new IOException("通道已关闭");
        }
        outbound.add(json);
        JsonNode message;
        try {
            message = McpJsonRpc.mapper().readTree(json);
        } catch (Exception e) {
            throw new IOException("测试通道无法解析客户端消息: " + json, e);
        }
        server.handle(message).ifPresent(response -> inbound.offer(response.toString()));
    }

    @Override
    public String readLine(long timeoutMillis) throws IOException, TimeoutException {
        try {
            String line = inbound.poll(timeoutMillis, TimeUnit.MILLISECONDS);
            if (line == null) {
                throw new TimeoutException("在 " + timeoutMillis + "ms 内没有收到响应");
            }
            return line;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("等待响应时被中断", e);
        }
    }

    @Override
    public void close() {
        closed = true;
    }
}
