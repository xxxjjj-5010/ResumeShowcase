package com.agenthub.mcp.support;

import com.agenthub.mcp.client.McpChannel;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeoutException;

/**
 * 两种"坏通道"：永不响应、以及立刻断开。
 *
 * <p>它们的价值在于把客户端的超时/断连路径从"靠运气触发"变成"必然触发"。
 * 真实 stdio 通道上这两条路径要靠真的卡住对端或杀进程才能复现，在单测里做不到。
 */
public final class ScriptedMcpChannel implements McpChannel {

    private final boolean eof;
    private final List<String> outbound = new CopyOnWriteArrayList<>();

    private ScriptedMcpChannel(boolean eof) {
        this.eof = eof;
    }

    /** 只收不回：读超时。 */
    public static ScriptedMcpChannel neverResponds() {
        return new ScriptedMcpChannel(false);
    }

    /** 对端已经关掉了 stdout。 */
    public static ScriptedMcpChannel eof() {
        return new ScriptedMcpChannel(true);
    }

    /** 客户端尝试写出去的内容，用于断言"失败前确实发出过请求"。 */
    public List<String> outbound() {
        return List.copyOf(outbound);
    }

    @Override
    public void writeLine(String json) {
        outbound.add(json);
    }

    @Override
    public String readLine(long timeoutMillis) throws TimeoutException {
        if (eof) {
            return null;
        }
        throw new TimeoutException("测试替身：永不响应");
    }

    @Override
    public void close() {
    }
}
