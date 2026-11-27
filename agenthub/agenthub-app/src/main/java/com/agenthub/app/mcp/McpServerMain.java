package com.agenthub.app.mcp;

import com.agenthub.app.kb.InMemoryKnowledgeCorpus;
import com.agenthub.app.kb.KbSearchTool;
import com.agenthub.app.kb.SeedKnowledge;
import com.agenthub.core.rag.HybridRetriever;
import com.agenthub.core.tool.ToolDescriptor;
import com.agenthub.core.tool.ToolRegistry;
import com.agenthub.mcp.server.McpServerInfo;
import com.agenthub.mcp.server.McpServerSession;
import com.agenthub.mcp.server.McpStdioServer;

/**
 * MCP 服务端进程的入口 —— 把平台的 {@code kb.search} 能力按 MCP 协议暴露出去，
 * 供外部 Agent 宿主（Claude Desktop、Cursor、别的平台）调用。
 *
 * <h2>为什么这里刻意不用 Spring</h2>
 * 两个原因，第二个是硬性的：
 * <ol>
 *   <li>stdio 服务端的生命周期是"一个连接、一个循环"，没有容器要管理，
 *       起一个 Spring 上下文只是为了拿两个对象，代价远大于收益；</li>
 *   <li><b>Spring Boot 的启动日志默认写 stdout，而 stdio 传输的 stdout 是协议通道。</b>
 *       一旦日志混进去，对端就会拿 {@code "Starting AgentHubApplication..."} 这一行去解析 JSON，
 *       报一个与真实问题毫无关系的语法错误。要接 Spring 就得先把日志整体改道到 stderr，
 *       而这属于"为了用框架而制造问题再解决问题"。</li>
 * </ol>
 *
 * <h2>装配是显式的，这是有意的</h2>
 * 这里 {@code new} 出来的对象和 Spring 侧 {@code AgentCoreConfiguration} 是同一批类。
 * 看起来重复，但换来的是"服务端进程的行为完全可读"：
 * 它用哪份语料、走哪两路检索、有没有精排，在这个文件里一眼看完，不需要去追注解和条件装配。
 */
public final class McpServerMain {

    /** 服务端标识。它同时是远端工具名的命名空间前缀（{@code mcp__agenthub-kb__kb_search}）。 */
    public static final String SERVER_ID = "agenthub-kb";

    public static final String SERVER_VERSION = "1.0.0";

    /**
     * 对外暴露的工具名。
     *
     * <p>刻意<b>不</b>沿用内部名 {@code kb-local}：内部名描述的是"哪个实现"，
     * 而对外名应当描述"能做什么"。如果这里也叫 {@code kb-local}，
     * 客户端接回来时会得到一个叫 {@code mcp__agenthub-kb__kb-local} 的工具 ——
     * 一个从外部接进来的东西叫自己"本地"，日志里会非常误导人。
     */
    public static final String KB_TOOL_NAME = "kb_search";

    private McpServerMain() {
    }

    public static void main(String[] args) throws Exception {
        ToolRegistry registry = buildRegistry();
        McpServerSession session = new McpServerSession(
                new McpServerInfo(SERVER_ID, SERVER_VERSION),
                new TenantScopedCatalog(registry));

        // 日志一律走 stderr，stdout 只出协议。见类注释里的第 2 条。
        new McpStdioServer(session, System.err).serve(System.in, System.out);
    }

    private static ToolRegistry buildRegistry() {
        InMemoryKnowledgeCorpus corpus = new InMemoryKnowledgeCorpus(SeedKnowledge.docs());
        HybridRetriever retriever = new HybridRetriever(
                corpus::vectorSearch,
                corpus::keywordSearch,
                null,
                HybridRetriever.Options.defaults());

        ToolRegistry registry = new ToolRegistry();
        registry.register(new ToolDescriptor(
                KB_TOOL_NAME,
                KbSearchTool.CAPABILITY,
                "检索企业知识库。涉及公司制度、流程规范、合同条款、接口约定时先调用它取事实依据，不要凭记忆回答。",
                KbSearchTool.INPUT_SCHEMA,
                ToolDescriptor.ToolSource.LOCAL,
                3_000L,
                100), new KbSearchTool(retriever, corpus));
        return registry;
    }
}
