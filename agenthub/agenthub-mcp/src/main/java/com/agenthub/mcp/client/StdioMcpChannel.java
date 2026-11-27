package com.agenthub.mcp.client;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * stdio 传输的客户端：把一个外部 MCP 服务端<b>作为子进程</b>拉起来，通过它的 stdin/stdout 通信。
 *
 * <h2>为什么要单独起一个读线程</h2>
 * Java 的阻塞式 {@code read} 没有超时参数。要在 Agent 的 deadline 内放弃等待，
 * 只有两条路：起一个线程专职读、或者用 NIO 选择器。这里选前者 —— 服务端每个进程只有一条连接，
 * 一个守护线程的成本远低于把整个通道改造成非阻塞模型。读到的东西丢进阻塞队列，
 * 调用方用 {@code poll(timeout)} 取，超时就抛，队列里的残留不会影响下一次调用。
 *
 * <p>EOF 用一个哨兵对象而不是 {@code null} 放进队列：{@code LinkedBlockingQueue}
 * 不允许 {@code null} 元素，而"队列空了"（还在等）和"对端关了"（不用等了）
 * 必须区分开 —— 前者该继续等，后者该立刻报错。
 *
 * <p>stderr 刻意<b>不</b>混进通道，而是重定向到一个日志文件（或直接继承父进程）。
 * 服务端的日志、启动异常、JVM 崩溃信息都在那里，是排障时唯一的线索。
 */
public final class StdioMcpChannel implements McpChannel {

    private static final System.Logger LOG = System.getLogger(StdioMcpChannel.class.getName());

    /** 队列里的 EOF 标记。用一个独立对象，避免与任何真实消息行混淆。 */
    private static final Object EOF = new Object();

    private final Process process;
    private final Writer stdin;
    private final BlockingQueue<Object> incoming = new LinkedBlockingQueue<>();
    private final Thread pump;
    private volatile boolean closed;

    /**
     * @param commandStr      命令与参数，例如 {@code [java, -jar, server.jar]}
     * @param stderrLogFile   服务端 stderr 的落盘位置；{@code null} 表示继承父进程的 stderr
     */
    public StdioMcpChannel(List<String> commandStr, Path stderrLogFile) throws IOException {
        if (commandStr == null || commandStr.isEmpty()) {
            throw new IllegalArgumentException("MCP 服务端启动命令不能为空");
        }
        ProcessBuilder builder = new ProcessBuilder(commandStr);
        if (stderrLogFile != null) {
            if (stderrLogFile.getParent() != null) {
                java.nio.file.Files.createDirectories(stderrLogFile.getParent());
            }
            builder.redirectError(ProcessBuilder.Redirect.appendTo(stderrLogFile.toFile()));
        } else {
            builder.redirectError(ProcessBuilder.Redirect.INHERIT);
        }
        this.process = builder.start();
        this.stdin = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));

        this.pump = new Thread(this::pumpStdout, "mcp-stdio-pump");
        // 守护线程：父进程退出时不该被它拖住
        this.pump.setDaemon(true);
        this.pump.start();
    }

    private void pumpStdout() {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                incoming.put(line);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            if (!closed) {
                LOG.log(System.Logger.Level.WARNING, "读取 MCP 服务端输出中断: " + e);
            }
        } finally {
            // 无论是正常 EOF 还是异常退出，都要唤醒正在 poll 的调用方
            incoming.offer(EOF);
        }
    }

    @Override
    public void writeLine(String json) throws IOException {
        if (closed) {
            throw new IOException("MCP 通道已关闭");
        }
        stdin.write(json);
        stdin.write('\n');
        stdin.flush();
    }

    @Override
    public String readLine(long timeoutMillis) throws IOException, TimeoutException {
        Object item;
        try {
            item = incoming.poll(timeoutMillis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("等待 MCP 响应时被中断", e);
        }
        if (item == null) {
            throw new TimeoutException("等待 MCP 服务端响应超时（" + timeoutMillis + "ms）");
        }
        if (item == EOF) {
            return null;
        }
        return (String) item;
    }

    /** 子进程是否还活着。排障用：通道报"不可达"时先看它。 */
    public boolean isAlive() {
        return process.isAlive();
    }

    @Override
    public void close() {
        closed = true;
        try {
            stdin.close();
        } catch (IOException ignored) {
            // 关一条已经断掉的管道不值得上报
        }
        process.destroy();
        try {
            if (!process.waitFor(2, TimeUnit.SECONDS)) {
                process.destroyForcibly();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
        }
        pump.interrupt();
    }
}
