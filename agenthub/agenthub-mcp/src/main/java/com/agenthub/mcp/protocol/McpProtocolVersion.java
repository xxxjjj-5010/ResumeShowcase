package com.agenthub.mcp.protocol;

import java.util.List;

/**
 * MCP 协议版本与协商规则。
 *
 * <h2>为什么版本不能写死一个常量</h2>
 * MCP 的版本是<b>按日期</b>命名的（{@code 2025-06-18}、{@code 2025-11-25}），
 * 而协商规则是"客户端提一个版本，服务端如果支持就<b>回显同一个</b>，不支持就回自己最新的一个"。
 * 换句话说：版本文本就是握手结果的一部分，双方必须就此达成一致后才能继续。
 *
 * <p>只写一个常量会带来一个很隐蔽的失败模式：服务端对着不支持的旧客户端
 * 回了自己最新版本，双方都以为握手成功了，但后续字段语义已经变了 ——
 * 这类不一致不会在握手时报错，而是在某个具体字段上炸掉。所以这里显式维护一张支持表，
 * 把"回显"和"回落到最新"这两条分支分开，并且各有一个单测钉住。
 */
public final class McpProtocolVersion {

    /** 本实现默认声称支持的最新协议版本。 */
    public static final String LATEST = "2025-11-25";

    /** 支持的版本，由新到旧。协商时只认这张表里的值。 */
    private static final List<String> SUPPORTED = List.of(
            "2025-11-25",
            "2025-06-18",
            "2025-03-26",
            "2024-11-05");

    private McpProtocolVersion() {
    }

    public static List<String> supported() {
        return SUPPORTED;
    }

    public static boolean supports(String version) {
        return version != null && SUPPORTED.contains(version);
    }

    /**
     * 协商出本次会话使用的协议版本。
     *
     * @param clientVersion 客户端提出的版本，可能为 {@code null} 或空
     * @return 客户端版本受支持时<b>原样回显</b>，否则返回 {@link #LATEST}
     */
    public static String negotiate(String clientVersion) {
        return supports(clientVersion) ? clientVersion : LATEST;
    }
}
