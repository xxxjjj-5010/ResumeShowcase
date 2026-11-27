package com.agenthub.app.config;

import com.agenthub.app.ai.HttpAgentModelClient;
import com.agenthub.app.ai.HttpEmbeddingModel;
import com.agenthub.app.ai.HttpModelTransport;
import com.agenthub.app.ai.RemoteModelOptions;
import com.agenthub.core.rag.EmbeddingModel;
import com.agenthub.core.react.AgentModelClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

/**
 * 真实模型（OpenAI 兼容远端）的装配。
 *
 * <h2>为什么默认实现不在这里，而远端实现在这里</h2>
 * 这条分工是被测试基础设施逼出来的，不是审美：
 * 评测跑分器（{@code QaEvalRunner} / {@code RetrievalRecallEvalTest}）用一个
 * "<b>只注册 {@code AgentCoreConfiguration} + {@code MemoryConfiguration}</b>" 的
 * {@code AnnotationConfigApplicationContext} 来建真实的对话入口。
 * 如果默认实现（哈希向量、离线规则模型）被搬到本类，评测上下文里就没有
 * {@code EmbeddingModel} / {@code AgentModelClient} 这两个 Bean，评测会以
 * "缺少入参"的形式失败 —— 而那个错误看起来跟"少注册了一个配置类"毫无关系。
 *
 * <p>所以分工是：<b>默认实现留在 {@code AgentCoreConfiguration}（评测也加载它），
 * 远端实现放在本类（只有生产上下文加载）</b>。两边的 {@code @ConditionalOnProperty}
 * 恰好反向，任一时刻恰好一个实现生效：
 * <ul>
 *   <li>默认：{@code havingValue="false", matchIfMissing=true}（不写配置就是它）</li>
 *   <li>远端：{@code havingValue="true"}</li>
 * </ul>
 * 与 {@code MybatisCorpusConfiguration} / {@code knowledgeCorpusIndex} 那套写法完全一致。
 *
 * <h2>一个开关，不是两个</h2>
 * 对话与向量共用 {@code agenthub.model.remote.enabled}。理论上可以拆成两个
 * （"真向量 + 离线对话"之类），但那样会产生四种组合，其中三种没有任何实际场景，
 * 而每一种都要单独解释"为什么是这种组合"。更要紧的是：拆开之后
 * "缓存阈值必须用同一批向量重标定"这件事会变得容易被忽略 ——
 * 而阈值与向量模型是绑死的（见 {@code SemanticCacheCalibration} 的类注释）。
 */
@Configuration
public class ModelConfiguration {

    private static final Logger log = LoggerFactory.getLogger(ModelConfiguration.class);

    /**
     * 远端模型连接参数。
     *
     * <p>参数用 {@code @Value} 取、显式传给 record，而不是 {@code @ConfigurationProperties}
     * —— 理由见 {@link RemoteModelOptions} 的类注释（与本工程 {@code PgVectorOptions} 同一套）。
     *
     * @param embeddingDimension 向量维度。<b>它同时决定 pgvector 的列宽</b>，
     *                           所以没有"猜一个"的余地：换模型必须同时改这一项
     * @param verifyOnStartup    是否在启动期真调一次向量端点做连通性与维度校验。
     *                           默认 false —— 与"启动不依赖外部服务"的一贯约束一致；
     *                           打开它可以在部署当场暴露"模型名写错/维度写错"，
     *                           代价是端点不可用时启动会失败
     */
    @Bean
    @ConditionalOnProperty(name = "agenthub.model.remote.enabled", havingValue = "true")
    public RemoteModelOptions remoteModelOptions(
            @Value("${agenthub.model.remote.base-url:https://api.openai.com/v1}") String baseUrl,
            @Value("${agenthub.model.remote.api-key:}") String apiKey,
            @Value("${agenthub.model.remote.chat-model:gpt-4o-mini}") String chatModel,
            @Value("${agenthub.model.remote.embedding-model:text-embedding-3-small}") String embeddingModel,
            @Value("${agenthub.model.remote.embedding-dimension:1536}") int embeddingDimension,
            @Value("${agenthub.model.remote.timeout:20s}") Duration timeout,
            @Value("${agenthub.model.remote.max-attempts:2}") int maxAttempts,
            @Value("${agenthub.model.remote.verify-on-startup:false}") boolean verifyOnStartup) {
        RemoteModelOptions options = new RemoteModelOptions(
                baseUrl, apiKey, chatModel, embeddingModel, embeddingDimension, timeout, maxAttempts);
        log.info("模型实现：远端 {} —— 对话 [{}]，向量 [{}]",
                options.describe(), options.chatModel(), options.embeddingModel());
        if (!options.hasApiKey()) {
            log.warn("agenthub.model.remote.api-key 为空 —— 将不带鉴权头调用远端端点。"
                    + "本机部署（llama.cpp / vLLM / Ollama 的 OpenAI 兼容层）不需要 Key；"
                    + "云端端点则会因未授权而失败，日志里会看到 401。");
        }
        if (verifyOnStartup) {
            verifyRemoteEmbedding(options);
        }
        return options;
    }

    @Bean
    @ConditionalOnProperty(name = "agenthub.model.remote.enabled", havingValue = "true")
    public HttpModelTransport httpModelTransport(RemoteModelOptions options) {
        return new HttpModelTransport(options);
    }

    @Bean
    @ConditionalOnProperty(name = "agenthub.model.remote.enabled", havingValue = "true")
    public EmbeddingModel remoteEmbeddingModel(RemoteModelOptions options, HttpModelTransport transport) {
        return new HttpEmbeddingModel(options, transport);
    }

    @Bean
    @ConditionalOnProperty(name = "agenthub.model.remote.enabled", havingValue = "true")
    public AgentModelClient remoteAgentModelClient(RemoteModelOptions options, HttpModelTransport transport) {
        return new HttpAgentModelClient(options, transport);
    }

    /**
     * 启动期连通性与维度校验。
     *
     * <h2>为什么只对"维度不符"致命，网络问题只告警</h2>
     * 两类失败的修复方式完全不同：
     * <ul>
     *   <li><b>维度不符</b>：配置写错了，是<b>确定的</b>错误。它必须让启动失败 ——
     *       否则这个错误会在写库时以 {@code expected 1536 dimensions} 的形式出现，
     *       或者更糟：维度对得上但列宽不同源，相似度悄悄变成噪声。</li>
     *   <li><b>连不上</b>：可能只是端点暂时不可用。此时让启动失败等于把
     *       "模型服务抖动"升级成"整个应用起不来"，与"可用性优先"的取舍相反。</li>
     * </ul>
     * 判据是异常类型：我们自己抛的维度错误是 {@code IllegalStateException}，
     * 传输层失败是 {@code HttpModelTransport.Failure}。
     */
    private void verifyRemoteEmbedding(RemoteModelOptions options) {
        HttpEmbeddingModel probe = new HttpEmbeddingModel(options, new HttpModelTransport(options));
        try {
            float[] vector = probe.embed("dimension probe");
            log.info("远端向量模型启动校验通过: {} -> {} 维", options.embeddingModel(), vector.length);
        } catch (HttpModelTransport.Failure e) {
            log.warn("远端向量模型启动校验失败（端点不可用，应用继续启动，调用时将失败）：{}", e.getMessage());
        } catch (IllegalStateException e) {
            throw new IllegalStateException(
                    "远端向量模型启动校验失败，且属于配置错误（不会自愈），因此拒绝启动：" + e.getMessage(), e);
        }
    }
}
