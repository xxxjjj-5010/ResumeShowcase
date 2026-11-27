package com.agenthub.app.mcp;

import org.springframework.boot.system.ApplicationHome;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * 构造"把本工程自己再起一个进程、但走 MCP 服务端入口"的启动命令。
 *
 * <h2>为什么不需要多打一个 jar</h2>
 * Spring Boot 的 fat jar 的 {@code Main-Class} 是 {@code JarLauncher}，
 * 它只认 manifest 里的 {@code Start-Class}。但同一个 jar 里还带着
 * {@code PropertiesLauncher}，而它认识 {@code -Dloader.main=...} 这个系统属性，
 * 可以从 {@code BOOT-INF/classes} 载入任意一个类作为入口。
 *
 * <p>于是"HTTP 应用"和"MCP 服务端"可以用<b>同一份产物</b>、两种启动方式：
 * <pre>
 *   HTTP 应用      java -jar agenthub-app.jar
 *   MCP 服务端     java -Dloader.main=com.agenthub.app.mcp.McpServerMain \
 *                       -cp agenthub-app.jar \
 *                       org.springframework.boot.loader.launch.PropertiesLauncher
 * </pre>
 * 少了第二份产物，就少了一整套"两边版本不一致"的可能 ——
 * 而版本不一致在跨进程协议里是最难查的一类问题。
 *
 * <p>顺带记一个反例：{@code java -cp agenthub-app.jar com.agenthub.app.mcp.McpServerMain}
 * 是<b>不行</b>的。fat jar 里的类在 {@code BOOT-INF/classes} 目录下，
 * 而该目录不在 JVM 的类路径上（这正是 {@code JarLauncher} 存在的意义），
 * 直接这么写只会得到一句"找不到或无法加载主类"。
 */
public final class McpServerLauncher {

    /** MCP 服务端入口类。 */
    public static final String SERVER_MAIN_CLASS = "com.agenthub.app.mcp.McpServerMain";

    /** 能识别 {@code -Dloader.main} 的启动器。 */
    private static final String PROPERTIES_LAUNCHER = "org.springframework.boot.loader.launch.PropertiesLauncher";

    private McpServerLauncher() {
    }

    /**
     * 本工程 fat jar 的绝对路径。
     *
     * <p>用 Spring Boot 自带的 {@link ApplicationHome} 而不是自己解析
     * {@code getProtectionDomain().getCodeSource()}：后者在 fat jar 里拿到的是
     * {@code jar:file:...!/BOOT-INF/classes!/} 这种嵌套 URL，{@code Path.of(URI)} 直接抛异常，
     * 而这段"自己解析 classpath 来源"的代码在很多工程里被反复写错。
     */
    public static Path currentJar() {
        java.io.File source = new ApplicationHome(McpServerLauncher.class).getSource();
        if (source == null) {
            throw new IllegalStateException(
                    "无法定位本工程的 jar（当前不是以 fat jar 方式启动？）。"
                            + "请显式配置 agenthub.mcp.client.command 指定 MCP 服务端启动命令。");
        }
        return source.toPath();
    }

    public static Path javaExecutable() {
        String exe = System.getProperty("os.name", "").toLowerCase().contains("win") ? "java.exe" : "java";
        Path candidate = Path.of(System.getProperty("java.home"), "bin", exe);
        return Files.isExecutable(candidate) ? candidate : Path.of(System.getProperty("java.home"), "bin", "java");
    }

    /**
     * 用"同一个 jar、第二个入口"的方式启动本工程的 MCP 服务端。
     *
     * <p>带上 {@code -Dfile.encoding=UTF-8} 是必须的：协议里传的是中文，
     * 而 Windows 上 JVM 的默认编码取决于系统区域设置，不显式指定就会出现
     * "客户端收到一堆乱码、但 JSON 结构完全合法"这种非常费解的现象。
     */
    public static List<String> selfCommand() {
        return List.of(
                javaExecutable().toString(),
                "-Dfile.encoding=UTF-8",
                "-Dloader.main=" + SERVER_MAIN_CLASS,
                "-cp",
                currentJar().toString(),
                PROPERTIES_LAUNCHER);
    }
}
