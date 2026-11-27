package com.agenthub.app.config;

import com.agenthub.app.kb.pg.PgVectorOptions;
import com.agenthub.app.kb.pg.PgVectorStore;
import com.agenthub.app.kb.repo.KnowledgeCorpusRepository;
import com.agenthub.core.rag.EmbeddingModel;
import com.agenthub.core.rag.HybridRetriever;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 真 PGvector 后端的装配。
 *
 * <h2>为什么单独一个配置类，而不是塞进 {@code AgentCoreConfiguration}</h2>
 * 类上的 {@code @ConditionalOnProperty} 是<b>整类的条件</b>：开关为 false 时，
 * 这个文件里的 {@code @Bean} 方法连解析都不会发生，连接池不会被创建、
 * PostgreSQL 不会被连接一次 —— 于是"没装数据库的机器 checkout 下来照样能起进程、能跑测试"
 * 这条承诺不需要靠任何 try/catch 去维持，它由装配层直接保证。
 *
 * <p>反过来说，如果把 PG 的 Bean 和进程内实现的 Bean 写在同一处、只靠方法级条件区分，
 * 那么每次改动都要确认"两个条件是否仍然互斥"——一旦哪天有人加了个
 * {@code matchIfMissing} 或改了 {@code havingValue}，就会得到两个同类型的 Bean，
 * 症状是启动期 {@code NoUniqueBeanDefinitionException}，而它与本次改动毫无关系。
 *
 * <h2>两个开关的互斥关系</h2>
 * <pre>
 *   agenthub.pgvector.enabled = false（默认）→ 这里整类不生效，召回走 InMemoryKnowledgeCorpus
 *   agenthub.pgvector.enabled = true         → 这里生效，AgentCoreConfiguration 里
 *                                              那两个进程内端口 Bean 因 havingValue=false 不创建
 * </pre>
 * 两条规则合起来保证 {@code VectorSearchPort} 与 {@code KeywordSearchPort}
 * 在任一时刻都<b>恰好有一个实现</b>，{@code AgentCoreConfiguration.hybridRetriever} 的注入
 * 不需要 {@code @Primary}、也不需要 {@code ObjectProvider}。
 */
@Configuration
@ConditionalOnProperty(name = "agenthub.pgvector.enabled", havingValue = "true")
public class PgVectorConfiguration {

    /**
     * PGvector 连接与索引参数。
     *
     * <h2>{@code dimension} 的默认值为什么是"跟随向量模型"</h2>
     * 维度有两个可能的来源：这个配置项，以及当前生效的 {@code EmbeddingModel}。
     * 让配置项自带一个默认数（此前是 256）等于给了一个<b>会过期的</b>答案 ——
     * 一旦换成 1536 维的模型而没人记得改这一项，就出现"配置说 256、模型吐 1536"。
     *
     * <p>所以默认值改成 {@code 0}，语义是"<b>跟随当前向量模型</b>"：
     * 不配置时维度由模型自己申明（单一来源），显式配置时仍会被
     * {@code PgVectorStore} 与模型对账、不一致直接启动失败。
     * 两种情况都不会出现"两个来源悄悄不一致"。
     */
    @Bean
    public PgVectorOptions pgVectorOptions(
            EmbeddingModel embeddingModel,
            @Value("${agenthub.pgvector.jdbc-url:jdbc:postgresql://127.0.0.1:5432/agenthub}") String jdbcUrl,
            @Value("${agenthub.pgvector.username:hub}") String username,
            @Value("${agenthub.pgvector.password:hub123456}") String password,
            @Value("${agenthub.pgvector.dimension:0}") int dimension,
            @Value("${agenthub.pgvector.table:hub_doc_chunk}") String table,
            @Value("${agenthub.pgvector.hnsw-m:16}") int hnswM,
            @Value("${agenthub.pgvector.hnsw-ef-construction:64}") int hnswEfConstruction,
            @Value("${agenthub.pgvector.ef-search:100}") int efSearch,
            @Value("${agenthub.pgvector.pool-size:8}") int poolSize,
            @Value("${agenthub.pgvector.iterative-scan:true}") boolean iterativeScan) {
        int effectiveDimension = dimension > 0 ? dimension : embeddingModel.dimension();
        return new PgVectorOptions(jdbcUrl, username, password, effectiveDimension, table,
                hnswM, hnswEfConstruction, efSearch, poolSize, iterativeScan);
    }

    /**
     * 存储本体。构造完立刻建表 / 建索引 / 灌语料。
     *
     * <p>语料源是<b>仓储</b>（{@link KnowledgeCorpusRepository}），不是硬编码常量：
     * 进程内仓储播种自内置演示语料、落库仓储从 {@code hub_knowledge_doc} 读，
     * 两种来源与"召回走内存还是走真库"<b>各自独立</b>。
     * 灌的是同一批文档、<b>同一个向量模型</b>产出同一批向量，
     * 于是"向量路召回率变化"只可能来自引擎（HNSW 的近似误差与排序），
     * 不可能来自"换了一批数据"。
     *
     * <p>向量模型从装配注入而不是在这里 {@code new}：与
     * {@code AgentCoreConfiguration.embeddingModel()} 是<b>同一个 Bean</b>，
     * 所以库里的向量与进程内索引的向量必然同源同空间 ——
     * 这是"两个召回引擎的结果可以逐条对比"的前提。
     *
     * <p>只在启动期灌一次：向量库是借来的索引载体，语料增删的入口是仓储
     * （见 {@code KnowledgeCorpusController}），不是这里。运行期语料变了要重整向量库时，
     * 需要重启或单独触发一次灌库 —— 这一条是已知边界，不假装它不存在。
     *
     * <p>这里初始化失败会<b>让应用起不来</b>（异常直接抛出），这是刻意的：
     * 管理员显式把 {@code agenthub.pgvector.enabled} 置为 true，
     * 就表示"我确认数据库可用"。此时数据库连不上属于配置错误，
     * 应当启动即失败、而不是静默退回到进程内实现 ——
     * 后者会让"我明明开了向量库"与"实际走的是内存替身"同时成立且无人察觉。
     * （运行期数据库掉线是另一回事：那时由 {@code HybridRetriever} 按单路降级处理。）
     */
    @Bean(destroyMethod = "close")
    public PgVectorStore pgVectorStore(PgVectorOptions options,
                                      KnowledgeCorpusRepository repository,
                                      EmbeddingModel embeddingModel) {
        PgVectorStore store = new PgVectorStore(options, embeddingModel);
        store.initialize(repository.loadAll());
        return store;
    }

    /**
     * 向量召回端口。
     *
     * <p>返回方法引用而不是新写一个适配类：{@code VectorSearchPort} 是单方法接口，
     * {@code store::vectorSearch} 的方法签名与它逐字相同。
     * 与 {@code AgentCoreConfiguration} 里 {@code index::vectorSearch} 的写法一致，
     * 于是"换引擎"这件事在装配层的表现完全对称 —— 一眼能看出两个实现是可以互换的。
     */
    @Bean
    public HybridRetriever.VectorSearchPort pgVectorSearchPort(PgVectorStore store) {
        return store::vectorSearch;
    }

    /** 全文召回端口（GIN + ts_rank_cd）。 */
    @Bean
    public HybridRetriever.KeywordSearchPort pgKeywordSearchPort(PgVectorStore store) {
        return store::keywordSearch;
    }
}
