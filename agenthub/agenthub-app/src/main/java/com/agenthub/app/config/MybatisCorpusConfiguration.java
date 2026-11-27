package com.agenthub.app.config;

import com.agenthub.app.kb.SeedKnowledge;
import com.agenthub.app.kb.repo.KnowledgeCorpusOptions;
import com.agenthub.app.kb.repo.KnowledgeCorpusRepository;
import com.agenthub.app.kb.repo.MybatisKnowledgeCorpusRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 知识库语料<b>落库</b>后端的装配。
 *
 * <h2>为什么单独一个配置类（与 {@code PgVectorConfiguration} 同构）</h2>
 * 类上的 {@code @ConditionalOnProperty} 是整类的条件：开关为 false 时，
 * 这里的 {@code @Bean} 方法连解析都不会发生 —— 不会创建连接池、不会连一次数据库、
 * 更不会尝试建表。于是"没装数据库的机器 checkout 下来照样能起进程、能跑测试"
 * 这条承诺由装配层直接保证，不需要任何 try/catch 去维持。
 *
 * <h2>两个开关的互斥关系</h2>
 * <pre>
 *   agenthub.corpus.mybatis.enabled = false（默认）
 *       → 这里整类不生效；AgentCoreConfiguration 里的
 *         inMemoryKnowledgeCorpusRepository（havingValue=false, matchIfMissing=true）生效
 *   agenthub.corpus.mybatis.enabled = true
 *       → 这里生效；那个进程内 Bean 因 havingValue=false 不创建
 * </pre>
 * 两条规则合起来保证 {@code KnowledgeCorpusRepository} 在任一时刻<b>恰好有一个实现</b>，
 * {@code KnowledgeCorpusIndex} 的构造注入不需要 {@code @Primary}、也不需要 {@code ObjectProvider}。
 * 这与 Redis 开关、PGvector 开关是同一套写法 —— 本工程里凡是"换存储"的开关都长这样。
 *
 * <h2>打开它会改变什么、不改变什么</h2>
 * 改变的是<b>语料的存放位置与生命周期</b>：从"进程内、重启回初始状态、多实例各一份"
 * 变成"落库、重启仍在、多实例共享一份"。
 * 不改变的是接口行为：同样的租户隔离、同样的校验、同样的排序口径 ——
 * 所以打开这个开关不会改变"哪些问题该拒答"这类结论。
 */
@Configuration
@ConditionalOnProperty(name = "agenthub.corpus.mybatis.enabled", havingValue = "true")
public class MybatisCorpusConfiguration {

    /**
     * 落库仓储。构造完立刻建表 / 建索引；随后按配置决定是否做空库引导。
     *
     * <p>引导语料仍然来自 {@link SeedKnowledge#docs()} —— 与进程内实现<b>同一份</b>。
     * 于是"落库之后检索结果应该不变"这件事有一个干净的对照：语料相同、向量相同、
     * 统计量相同，唯一的变量是存储位置。如果两边结果不同，那是实现出了问题，
     * 不是数据不同。
     *
     * <p>引导是<b>一次性</b>的：库里已经有时一篇都不写（见 {@code seedIfEmpty}）。
     * 这一条是它可用性的前提 —— 否则每次重启都会把管理员后来录入的语料
     * 悄悄回滚成出厂状态，而这个回滚不会有任何报错。
     */
    @Bean(destroyMethod = "close")
    public KnowledgeCorpusRepository mybatisKnowledgeCorpusRepository(
            @Value("${agenthub.corpus.mybatis.jdbc-url:jdbc:postgresql://127.0.0.1:5432/agenthub}") String jdbcUrl,
            @Value("${agenthub.corpus.mybatis.username:hub}") String username,
            @Value("${agenthub.corpus.mybatis.password:hub123456}") String password,
            @Value("${agenthub.corpus.mybatis.pool-size:4}") int poolSize,
            @Value("${agenthub.corpus.mybatis.seed-if-empty:true}") boolean seedIfEmpty) {
        KnowledgeCorpusOptions options =
                new KnowledgeCorpusOptions(jdbcUrl, username, password, poolSize, seedIfEmpty);
        MybatisKnowledgeCorpusRepository repository = new MybatisKnowledgeCorpusRepository(options);
        if (seedIfEmpty) {
            repository.seedIfEmpty(SeedKnowledge.docs());
        }
        return repository;
    }
}
