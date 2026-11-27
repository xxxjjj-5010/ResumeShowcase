package com.agenthub.app.config;

import com.agenthub.app.mcp.McpServerLauncher;
import com.agenthub.mcp.client.McpClient;
import com.agenthub.mcp.client.McpInitializeResult;
import com.agenthub.mcp.client.StdioMcpChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

/**
 * MCP 客户端装配：拉起一个外部 MCP 服务端，并把它接进平台。
 *
 * <p>整个配置只在 {@code agenthub.mcp.client.enabled=true} 时生效，
 * 默认关闭。这个默认值是有意的：平台的核心功能不该依赖一个外部进程能不能起来。
 * 打开它才意味着"我确实要接这个外部服务"。
 *
 * <h2>握手失败为什么让启动直接失败</h2>
 * 而不是"记条日志、继续只用本地工具"。因为打开这个开关本身就是一次明确的意图表达：
 * 运维说了"我要接 MCP"。此时如果静默降级，得到的结果是 —— 平台看起来一切正常，
 * 但那个 MCP 工具永远不生效，而且没有任何地方会说"它没接上"。
 * 这类"配置生效了但功能没生效"的问题最快也要排查半天。宁可启动就失败，
 * 并且错误信息里直接给出对端 stderr 的落盘位置。
 */
@Configuration
@ConditionalOnProperty(prefix = "agenthub.mcp.client", name = "enabled", havingValue = "true")
public class McpClientConfiguration {

    private static final Logger log = LoggerFactory.getLogger(McpClientConfiguration.class);

    @Bean(destroyMethod = "close")
    public McpClient mcpClient(
            @Value("${agenthub.mcp.client.command:}") String commandOverride,
            @Value("${agenthub.mcp.client.timeout-millis:10000}") long timeoutMillis,
            @Value("${agenthub.mcp.client.stderr-log:}") String stderrLogPath) throws IOException {

        List<String> command = commandOverride.isBlank()
                ? McpServerLauncher.selfCommand()
                : splitCommand(commandOverride);
        Path stderrLog = stderrLogPath.isBlank() ? null : Path.of(stderrLogPath);

        log.info("启动 MCP 客户端，命令={}，服务端 stderr -> {}", command,
                stderrLog == null ? "(继承本进程)" : stderrLog);

        StdioMcpChannel channel = new StdioMcpChannel(command, stderrLog);
        McpClient client = new McpClient(channel, "agenthub", timeoutMillis);
        try {
            McpInitializeResult handshake = client.initialize();
            log.info("MCP 已握手：server={} serverVersion={} protocol={}",
                    handshake.serverName(), handshake.serverVersion(), handshake.protocolVersion());
        } catch (RuntimeException e) {
            // 起了一半的进程必须收走，否则会留一个孤儿 JVM 占着端口和内存
            client.close();
            throw new IllegalStateException(
                    "MCP 客户端初始化失败：命令=" + command
                            + "；对端 stderr 见 " + (stderrLog == null ? "本进程控制台" : stderrLog)
                            + "；原因=" + e.getMessage(), e);
        }
        return client;
    }

    /**
     * 按逗号切分启动命令。
     *
     * <p>不用空格切分：空格会让"路径里带空格的命令"（Windows 上很常见）没法表达，
     * 而要把引号解析做对又得引入一套 shell 语法。逗号分隔是个够用且不会误解的约定。
     */
    private static List<String> splitCommand(String raw) {
        List<String> parts = Arrays.stream(raw.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
        if (parts.isEmpty()) {
            throw new IllegalArgumentException("agenthub.mcp.client.command 不能只由空白组成");
        }
        return parts;
    }
}
