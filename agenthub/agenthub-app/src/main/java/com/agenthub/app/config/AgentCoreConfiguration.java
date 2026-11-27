package com.agenthub.app.config;

import com.agenthub.app.ai.HashEmbeddingModel;
import com.agenthub.app.ai.OfflineRuleModelClient;
import com.agenthub.app.kb.KbSearchTool;
import com.agenthub.app.kb.KnowledgeCorpusIndex;
import com.agenthub.app.kb.LexicalRerank;
import com.agenthub.app.kb.SeedKnowledge;
import com.agenthub.app.kb.repo.InMemoryKnowledgeCorpusRepository;
import com.agenthub.app.kb.repo.KnowledgeCorpusRepository;
import com.agenthub.app.memory.SessionMemoryManager;
import com.agenthub.app.tenant.TenantContext;
import com.agenthub.core.rag.EmbeddingModel;
import com.agenthub.core.rag.HybridRetriever;
import com.agenthub.core.react.AgentModelClient;
import com.agenthub.core.react.ReActOrchestrator;
import com.agenthub.core.tool.ToolDescriptor;
import com.agenthub.core.tool.ToolInvoker;
import com.agenthub.core.tool.ToolRegistry;
import com.agenthub.mcp.client.McpClient;
import com.agenthub.mcp.client.McpToolRegistrar;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 核心层的装配。
 *
 * <h2>为什么核心组件不直接标 {@code @Component}</h2>
 * {@code agenthub-core} 里一个 Spring 注解都没有。这不是洁癖，是为了保住一条能力：
 * 核心逻辑的单测能在<b>没有 Spring 上下文</b>的情况下跑完（现在 113 个用例 2 秒内跑完）。
 * 一旦给 {@code HybridRetriever} 加上 {@code @Service}，它就得连 spring 依赖一起拉进来，
 * 单测启动成本从"毫秒"变成"秒"，而收益只是省掉这个文件里的几行 {@code new}。
 *
 * <p>代价是装配关系集中在这里，一眼能看完整个对象的依赖图 —— 对排障来说反而是好事。
 */
@Configuration
public class AgentCoreConfiguration {

    private static final Logger log = LoggerFactory.getLogger(AgentCoreConfiguration.class);

    /**
     * 远端工具名 → 本平台能力标识。
     *
     * <p>必须显式映射、不能照抄工具名：capability 是<b>本平台的能力词汇表</b>，
     * 工具名是对端内部的事。若把两者等同，远端叫 {@code kb_search}、本地叫 {@code kb-local}，
     * 明明都是"查知识库"，却因为名字不同落不到同一个能力下 —— 降级链永远接不上，
     * 而这个错误不会有任何报错，只会表现为"MCP 接进来了但从来没被调用过"。
     *
     * <p>不在表里的远端工具一律不接入（映射函数返回 null 即跳过）：
     * 对端通常暴露几十个工具，其中大部分本平台并不打算对模型开放。
     */
    private static final Map<String, String> REMOTE_TO_CAPABILITY = Map.of(
            "kb_search", KbSearchTool.CAPABILITY);

    // ---------------- 知识库：真值源、索引、检索 ----------------

    /**
     * 进程内语料仓储（默认）。
     *
     * <p>语料在这里是"进程的一部分"，播种自内置演示语料 {@link SeedKnowledge}。
     * 这条路保证"没装数据库的机器 checkout 下来照样能起进程、跑测试、跑评测集"。
     *
     * <h2>条件为什么写成 {@code havingValue=false} + {@code matchIfMissing=true}</h2>
     * 它要表达的是"<b>除非显式打开落库，否则就是我</b>"。两种错误的写法都会导致隐蔽故障：
     * <ul>
     *   <li>只写 {@code havingValue="false"}：配置里没这一项时两个实现都不创建，
     *       报错是 {@code knowledgeCorpusIndex} 缺少入参，与"配置缺了一行"看起来毫无关系；</li>
     *   <li>把默认实现做成无条件：打开落库后会同时存在两个同类型 Bean，
     *       启动期抛 {@code NoUniqueBeanDefinitionException} —— 明明开关写对了却起不来。</li>
     * </ul>
     * 与 {@code MybatisCorpusConfiguration} 上的 {@code havingValue="true"} 合起来，
     * 保证任一时刻恰好有一个 {@link KnowledgeCorpusRepository} 实现。
     * 这套写法与 {@code PgVectorConfiguration} / {@code vectorSearchPort} 完全一致。
     */
    @Bean
    @ConditionalOnProperty(name = "agenthub.corpus.mybatis.enabled", havingValue = "false", matchIfMissing = true)
    public KnowledgeCorpusRepository inMemoryKnowledgeCorpusRepository() {
        return new InMemoryKnowledgeCorpusRepository(SeedKnowledge.docs());
    }

    /**
     * 检索索引：语料真值源的只读投影。
     *
     * <p>它是本次改动的关键接缝。此前是 `new InMemoryKnowledgeCorpus(SeedKnowledge.docs())` ——
     * 语料直接来自常量，改语料等于改代码。现在语料统一从仓储读，
     * 而仓储有"进程内 / 落库"两种实现，于是"知识库存在哪"变成一个开关，
     * 不再散落在装配代码里。
     *
     * <p>构造即重建索引（不做懒加载），见 {@link KnowledgeCorpusIndex} 的类注释：
     * 语料有问题应当在启动期暴露，而不是等第一个用户踩上。
     */
    @Bean
    public KnowledgeCorpusIndex knowledgeCorpusIndex(KnowledgeCorpusRepository repository,
                                                     EmbeddingModel embeddingModel) {
        return new KnowledgeCorpusIndex(repository, embeddingModel);
    }

    /**
     * 向量检索端口（进程内实现）。
     *
     * <p>这里返回的不是索引本身，而是它的方法引用。看起来绕，但意义有两层：
     * <ol>
     *   <li>{@code HybridRetriever} 只认识 {@code VectorSearchPort} 这个接口，
     *       它不知道底下是内存索引还是 PGvector。接真库时改这一行就够了；</li>
     *   <li>方法引用指向的是 {@link KnowledgeCorpusIndex} 而不是某个索引快照，
     *       所以语料重建之后这个端口会<b>自动</b>看到新语料 ——
     *       如果这里绑的是快照对象，重建索引就会变成"库里改了、检索看不见"。</li>
     * </ol>
     *
     * <h2>条件与落库开关无关（刻意）</h2>
     * 这里的条件只认 {@code agenthub.pgvector.enabled}：
     * "召回这一层走哪个引擎"与"语料存在哪"是两个彼此独立的开关。
     * 语料落库了也仍然可以用进程内索引做召回（数据在库里，索引在内存里），
     * 这是很正常的部署形态。
     */
    @Bean
    @ConditionalOnProperty(name = "agenthub.pgvector.enabled", havingValue = "false", matchIfMissing = true)
    public HybridRetriever.VectorSearchPort vectorSearchPort(KnowledgeCorpusIndex index) {
        return index::vectorSearch;
    }

    /**
     * 全文检索端口（进程内实现）。
     *
     * <p>对应生产环境的 PG 全文索引（tsvector + GIN）；真库实现见
     * {@code PgVectorStore#keywordSearch}。条件同 {@link #vectorSearchPort}。
     */
    @Bean
    @ConditionalOnProperty(name = "agenthub.pgvector.enabled", havingValue = "false", matchIfMissing = true)
    public HybridRetriever.KeywordSearchPort keywordSearchPort(KnowledgeCorpusIndex index) {
        return index::keywordSearch;
    }

    /**
     * 混合检索器。
     *
     * <p>第三个参数是精排端口，之前一直传 {@code null}（"精排属于下一阶段"）。
     * 现在接上了 {@link LexicalRerank}，它承担的不只是重排，还有<b>相关性取舍</b>：
     * 把证据不足的候选整个丢掉。
     *
     * <p>为什么这件事不能拖：RRF 融合只排序、不取舍，而演示语料的向量路是哈希替身，
     * 对无关文本也会给正余弦 —— 于是融合结果永远非空，
     * "知识库外拒答"这条能力在代码里写得很清楚、在运行中<b>一次也不可能触发</b>。
     * 实测 30 条语料外提问，拒答 0 次。精排补上之后这些提问才会返回 {@code total=0}。
     *
     * <p>精排拿的是 {@link KnowledgeCorpusIndex} 而不是某个语料快照：
     * 证据分是"文档独有词当量"，它的分母依赖语料规模，
     * 所以精排必须和召回看到<b>同一版</b>语料。绑快照会得到"召回用新语料、精排用旧统计量"，
     * 症状是阈值表现飘忽且只在语料更新后出现。
     *
     * @param minEvidence 词面证据下限（单位"文档独有词当量"），
     *                    配置项 {@code agenthub.rag.min-evidence}。默认 1.4：
     *                    实测应作答最低 1.74、应拒答最高 1.00，两侧余量都超过 20%。
     *                    它直接决定"多像才算有依据"，是评测集要盯住的参数之一：
     *                    调小会把无关问题的噪音放进来，调大会误拒短语提问。
     */
    @Bean
    public HybridRetriever hybridRetriever(HybridRetriever.VectorSearchPort vector,
                                           HybridRetriever.KeywordSearchPort keyword,
                                           KnowledgeCorpusIndex index,
                                           @Value("${agenthub.rag.min-evidence:1.4}") double minEvidence) {
        return new HybridRetriever(vector, keyword, new LexicalRerank(index, minEvidence),
                HybridRetriever.Options.defaults());
    }

    // ---------------- 工具治理 ----------------

    /**
     * 工具注册中心：本地实现 + 已接入的 MCP 实现，注册进<b>同一个</b>中心。
     *
     * <p>{@code kb.search} 这个能力下会挂两个实现：本地的 {@code kb-local}（priority 100，
     * 先用）和从 MCP 接回来的 {@code mcp__agenthub-kb__kb_search}（priority 200，备用）。
     * 谁先谁后由 priority 决定，模型完全不需要知道有降级这回事 —— 它只说"我要查知识库"。
     *
     * @param mcpClientProvider 用 {@link ObjectProvider} 而不是直接注入：
     *                          MCP 客户端是本工程里唯一一个<b>可以被关掉</b>的 Bean，
     *                          {@code ObjectProvider} 让"没这个 Bean"成为一条正常分支，
     *                          而不是一个启动期异常
     * @param kbLocalFail       故障注入开关。置为 true 时本地实现会被换成一个必失败的实现，
     *                          用来观察降级链是否真的落到了 MCP 实现上
     */
    @Bean
    public ToolRegistry toolRegistry(HybridRetriever retriever,
                                     KnowledgeCorpusIndex index,
                                     ObjectProvider<McpClient> mcpClientProvider,
                                     @Value("${agenthub.mcp.server-id:agenthub-kb}") String mcpServerId,
                                     @Value("${agenthub.demo.kb-local-fail:false}") boolean kbLocalFail) {
        ToolRegistry registry = new ToolRegistry();

        registry.register(
                new ToolDescriptor(
                        "kb-local",
                        KbSearchTool.CAPABILITY,
                        "检索企业知识库。问题涉及公司制度、流程规范、合同条款、接口约定时需要先调用它取事实依据，"
                                + "不要凭记忆回答这类问题。",
                        KbSearchTool.INPUT_SCHEMA,
                        ToolDescriptor.ToolSource.LOCAL,
                        3_000L,
                        100),
                kbLocalFail
                        ? args -> {
                            throw new IllegalStateException("故障注入：本地 kb 工具被 agenthub.demo.kb-local-fail 置为必失败");
                        }
                        : new KbSearchTool(retriever, index));

        McpClient mcpClient = mcpClientProvider.getIfAvailable();
        if (mcpClient != null) {
            List<McpToolRegistrar.Registration> registrations = McpToolRegistrar.register(
                    registry,
                    mcpClient,
                    mcpServerId,
                    REMOTE_TO_CAPABILITY::get,
                    TenantContext::current,
                    List.of());
            for (McpToolRegistrar.Registration registration : registrations) {
                log.info("已接入 MCP 工具: {} -> 能力 [{}]（对端工具名 {}）",
                        registration.exposedName(), registration.capability(), registration.remoteToolName());
            }
            if (registrations.isEmpty()) {
                log.warn("MCP 服务端已连接，但没有接入任何工具（能力映射表里没有匹配项）");
            }
        }
        return registry;
    }

    /**
     * 能力级调用器。
     *
     * <p>用无参构造，即"每次调用开一个虚拟线程"的默认实现。
     * 这一点在 Agent 场景下是刚需：一次对话里工具调用是并发且长尾的，
     * 换成固定大小的平台线程池，几个慢工具就能把池子占满，进而把不相关的会话一起拖死。
     */
    @Bean
    public ToolInvoker toolInvoker(ToolRegistry registry) {
        return new ToolInvoker(registry);
    }

    // ---------------- 模型 ----------------

    /**
     * 向量化模型。默认是离线哈希替身。
     *
     * <h2>为什么默认实现必须声明在<b>本类</b>而不是 ModelConfiguration</h2>
     * 评测跑分器（{@code QaEvalRunner}、{@code RetrievalRecallEvalTest}）用
     * "只注册 {@code AgentCoreConfiguration} + {@code MemoryConfiguration}" 的
     * 裸 {@code AnnotationConfigApplicationContext} 建对话入口。默认实现放这里，
     * 评测上下文才能备齐全部入参；搬到 {@code ModelConfiguration} 会让评测
     * 以一个看不出根因的"缺少入参"失败。
     *
     * <p>它与 {@link ModelConfiguration#remoteEmbeddingModel} 的条件恰好反向，
     * 所以任一时刻恰好一个 {@link EmbeddingModel}：开关切的是<b>实现</b>，不是功能。
     *
     * <p>替换掉的是"文本 → 向量"这一步，<b>不</b>包括分词：词面检索
     * （{@code HashEmbedding.tokens}）与向量无关，它是一套词法规则，
     * 换向量模型不应当改变关键词路的召回结果。把两者一起换掉会让
     * "召回率变化"无法归因到具体哪一路。
     */
    @Bean
    @ConditionalOnProperty(name = "agenthub.model.remote.enabled", havingValue = "false", matchIfMissing = true)
    public EmbeddingModel embeddingModel() {
        return HashEmbeddingModel.INSTANCE;
    }

    /**
     * 模型客户端。默认是离线规则替身。
     *
     * <p>接真实模型时把 {@code agenthub.model.remote.enabled} 置为 true，
     * 装配换成 {@link ModelConfiguration#remoteAgentModelClient} —— 编排层完全无感。
     * 这正是把模型抽象成 {@link AgentModelClient} 这个单方法接口的收益：
     * 换供应商只改一个装配点，ReAct 循环、工具治理、权限校验一行都不用动。
     *
     * <p>条件写成 {@code havingValue="false", matchIfMissing=true} 而不是无条件：
     * 无条件会让"打开远端"时同时存在两个同类型 Bean，启动期抛
     * {@code NoUniqueBeanDefinitionException} —— 明明开关写对了却起不来。
     */
    @Bean
    @ConditionalOnProperty(name = "agenthub.model.remote.enabled", havingValue = "false", matchIfMissing = true)
    public AgentModelClient agentModelClient() {
        return new OfflineRuleModelClient();
    }

    // ---------------- 租户级策略 ----------------

    /**
     * 租户工具白名单。
     *
     * <p>配置示例：{@code agenthub.security.denied-capabilities=web.search,kb.search}。
     * 默认全放行，但机制先接上 —— 因为 {@code ReActOrchestrator} 对越权调用有<b>两道</b>校验
     * （prompt 不暴露 + 执行前拦截），这两道都需要一个真实的 {@code ToolFilter} 才有意义。
     */
    @Bean
    public ReActOrchestrator.ToolFilter tenantToolFilter(
            @Value("${agenthub.security.denied-capabilities:}") String deniedCsv) {
        Set<String> denied = Arrays.stream(deniedCsv.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
        return (capability, request) -> !denied.contains(capability);
    }

    /**
     * 记忆 + 检索的上下文提供者。
     *
     * <p>两半现在都接上了：检索给"外部知识"，记忆给"这次会话此前说过什么"。
     *
     * <h2>为什么会话记忆的读取在这里，而写入在 ChatService</h2>
     * 读取需要与检索结果合成同一个上下文包（{@code ModelContext} 里它们是相邻的两段），
     * 而提供者拿到的 {@code AgentRequest} 正好有 sessionId 与 question；
     * 写入需要的是<b>运行结果</b>，那只有 {@code ChatService} 拿得到。
     * 两处都不能互换，所以不强行合并。
     *
     * <h2>空记忆是安全的（这一点被单独验证过）</h2>
     * 新会话的 {@code render()} 返回空串，而 {@code ModelContext} 对空白记忆段是
     * {@code isBlank()} 判空后整段丢弃 —— 于是"接上记忆"这个动作
     * 没有改变任何一次首轮提问的 prompt。评测集里每条用例都是独立会话，
     * 因此问答评测的 27/27 不会因为这次接线而变动；反过来，
     * 如果它变动了，说明记忆注入把无关内容带进了 prompt，那是个必须查的问题。
     *
     * <p>这里<b>不写 try/catch</b> 是刻意的：检索失败时应当由编排层的
     * {@code loadContext} 统一兜住并退化为裸问答 —— 降级策略只在一个地方定义，
     * 免得两处各写一套、行为还不一致。记忆侧自带的兜底在
     * {@code SessionMemoryManager} 内部（它自己吞异常并返回空串），
     * 所以它不会把异常带到这里。
     */
    @Bean
    public ReActOrchestrator.ContextProvider contextProvider(HybridRetriever retriever,
                                                             KnowledgeCorpusIndex index,
                                                             SessionMemoryManager memory) {
        return request -> {
            HybridRetriever.Result result = retriever.retrieve(request.tenantId(), request.question());
            List<String> snippets = new ArrayList<>();
            for (HybridRetriever.Hit hit : result.hits()) {
                index.byId(hit.docId()).ifPresent(doc -> snippets.add(doc.describe(200)));
            }
            String memoryContext = memory.contextFor(
                    request.tenantId(), request.sessionId(), request.question());
            return new ReActOrchestrator.ContextProvider.ContextBundle(memoryContext, snippets);
        };
    }
}
