package com.agenthub.app.kb.repo;

import com.agenthub.app.kb.KnowledgeDoc;
import com.agenthub.common.exception.AgentErrorCode;
import com.agenthub.common.exception.AgentException;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/**
 * 知识库语料的落库仓储：MyBatis-Plus + PostgreSQL。
 *
 * <h2>为什么用 MyBatis-Plus，但<b>不</b>用它的 Spring 集成</h2>
 * 用的是 MyBatis-Plus 本体（{@code BaseMapper} + 实体注解 + SQL 自动生成），
 * 但 {@code SqlSessionFactory} 是<b>手工构建</b>的，没有走
 * {@code mybatis-plus-spring-boot-starter}。这条取舍和本工程其他依赖是同一个理由：
 *
 * <ol>
 *   <li><b>starter 会激活 {@code DataSourceAutoConfiguration}</b>。它连带引入
 *       {@code spring-boot-starter-jdbc}，而本工程有一条硬约束 ——
 *       "没有中间件也要能起进程、能跑测试"。本地/CI 没有数据库时，
 *       数据源自动配置会因为"找不到驱动"让<b>整个应用起不来</b>。
 *       本模块的 {@code pom.xml} 里对 {@code starter-jdbc} 的排除理由写得很清楚，
 *       引入 starter 等于把那条排除作废。</li>
 *   <li><b>本工程只需要一个 {@code SqlSessionFactory}</b>，不需要
 *       {@code @MapperScan}、事务管理器、多数据源路由这些 starter 才能提供的东西。
 *       手工构建的代码量与"读懂 starter 什么时候替你做了什么"相比更小。</li>
 * </ol>
 *
 * <p>手工构建的写法与 {@code PgVectorStore} 完全对称：自己建 HikariCP 数据源
 * （{@code initializationFailTimeout = -1}，构造期不连）、自己拼
 * {@code MybatisConfiguration}、会话用完即关。两处放在一起看，
 * "本工程怎么接一个 SQL 后端"这件事只有一种写法。
 *
 * <h2>启动期会连数据库，且连不上就起不来（刻意的）</h2>
 * 构造期就建表建索引（{@link #initSchema()}）。管理员显式把
 * {@code agenthub.corpus.mybatis.enabled} 置为 true，就表示"我确认数据库可用"，
 * 此时连不上属于配置错误，应当启动即失败 —— 而不是静默退回进程内实现，
 * 让"我明明开了落库"与"实际语料还在内存里"同时成立且无人察觉。
 * 这与 {@code PgVectorConfiguration} 的立场一致。
 *
 * <h2>与 H2 的兼容性（不是巧合，是设计）</h2>
 * 表结构只用两种列类型（{@code VARCHAR(n)} 与 {@code TEXT}）且不含任何 PostgreSQL 专有语法，
 * 于是同一份 DDL 能同时在真 PG 与 H2 的 PostgreSQL 兼容模式下执行。
 * 这样"映射与幂等语义"可以有一层不依赖任何中间件的离线测试，
 * 而"真库端到端"另有一条集成测试。测试分层见
 * {@code MybatisKnowledgeCorpusRepositoryTest}（H2）与
 * {@code KnowledgeCorpusPersistenceIntegrationTest}（真 PG）。
 */
public final class MybatisKnowledgeCorpusRepository implements KnowledgeCorpusRepository {

    private static final Logger log = LoggerFactory.getLogger(MybatisKnowledgeCorpusRepository.class);

    /**
     * 建表语句。列宽不是随手写的 —— 它们与 {@link #requireWritable} 里的校验上限一一对应：
     * 先由仓储层给出"哪个字段超了多少"的明确错误，而不是把数据库的
     * {@code 22001 字符串截断}异常原样抛给上层（那条报错里既没有字段名也没有业务含义）。
     */
    private static final String DDL_TEMPLATE = """
            CREATE TABLE IF NOT EXISTS %s (
              doc_id     VARCHAR(128) NOT NULL,
              tenant_id  VARCHAR(64)  NOT NULL,
              title      VARCHAR(512) NOT NULL,
              body       TEXT         NOT NULL,
              updated_at TIMESTAMP    NOT NULL,
              PRIMARY KEY (doc_id)
            )""";

    /** 租户维度索引：诊断与"按租户列出语料"都会走它。 */
    private static final String INDEX_DDL_TEMPLATE =
            "CREATE INDEX IF NOT EXISTS idx_%s_tenant ON %s (tenant_id)";

    private static final int MAX_DOC_ID_LENGTH = 128;
    private static final int MAX_TENANT_ID_LENGTH = 64;
    private static final int MAX_TITLE_LENGTH = 512;

    private final KnowledgeCorpusOptions options;
    private final HikariDataSource dataSource;
    private final SqlSessionFactory sessionFactory;

    public MybatisKnowledgeCorpusRepository(KnowledgeCorpusOptions options) {
        this.options = options;

        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(options.jdbcUrl());
        config.setUsername(options.username());
        config.setPassword(options.password());
        config.setMaximumPoolSize(options.poolSize());
        config.setPoolName("agenthub-corpus");
        // 负值 = 构造期连一次都不试，把失败推迟到第一次真正取连接。
        // 这里仍然会在构造期失败（下面的 initSchema 会取连接），但走的是"取连接超时 3s"
        // 而不是 Hikari 自己的启动探测超时 —— 让启动失败的耗时可控、日志可读。
        config.setInitializationFailTimeout(-1);
        config.setMinimumIdle(0);
        config.setConnectionTimeout(3_000L);
        config.setValidationTimeout(2_000L);

        this.dataSource = new HikariDataSource(config);
        this.sessionFactory = buildSessionFactory(dataSource);
        initSchema();
    }

    /**
     * 手工构建 MyBatis-Plus 的会话工厂。
     *
     * <p>两个关键点：
     * <ul>
     *   <li>用 {@link MybatisConfiguration} 而不是 MyBatis 原生的
     *       {@code org.apache.ibatis.session.Configuration}：{@code BaseMapper} 的方法注入
     *       发生在 {@code MybatisMapperRegistry} 里，用原生配置注册出来的 {@code BaseMapper}
     *       是个没有任何实现方法的空接口，调用时报
     *       {@code Invalid bound statement (not found)} —— 而这条报错的字面含义
     *       与"用错了 Configuration 类"毫无关系，是接 MyBatis-Plus 时最常见的一个坑。</li>
     *   <li>{@code mapUnderscoreToCamelCase} 必须在 {@code addMapper} <b>之前</b>设置：
     *       列的驼峰映射关系在解析实体、缓存 {@code TableInfo} 时就被固化了。</li>
     * </ul>
     */
    private static SqlSessionFactory buildSessionFactory(DataSource dataSource) {
        MybatisConfiguration configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        // Environment 必须显式给：SqlSessionFactoryBuilder.build(Configuration) 会直接从
        // configuration 里取环境，缺了它抛的是 "Environment must not be null"。
        // 事务工厂用 JDBC 本地事务 —— 本工程不参与 Spring 的事务管理（没有 spring-tx 的托管）。
        configuration.setEnvironment(new Environment(
                "agenthub-corpus", new JdbcTransactionFactory(), dataSource));
        configuration.addMapper(KnowledgeDocMapper.class);
        return new MybatisSqlSessionFactoryBuilder().build(configuration);
    }

    /** 幂等建表 + 建索引。失败即抛 —— 见类注释里"启动期会连数据库"。 */
    private void initSchema() {
        // 表名来自实体的常量（唯一来源），与 @TableName 用的是同一个值 —— 见 KnowledgeDocEntity 类注释
        String table = KnowledgeDocEntity.TABLE;
        try (Connection conn = dataSource.getConnection();
             Statement st = conn.createStatement()) {
            st.execute(String.format(DDL_TEMPLATE, table));
            st.execute(String.format(INDEX_DDL_TEMPLATE, table, table));
            log.info("知识库落库仓储已就绪: {} (table={})", safeUrl(options.jdbcUrl()), table);
        } catch (SQLException e) {
            throw new IllegalStateException("知识库表初始化失败: " + e.getMessage(), e);
        }
    }

    // ------------------------------------------------------------------
    // 读
    // ------------------------------------------------------------------

    @Override
    public List<KnowledgeDoc> loadAll() {
        return withMapper(mapper -> {
            QueryWrapper<KnowledgeDocEntity> wrapper = new QueryWrapper<>();
            // 顺序由接口约定（见 KnowledgeCorpusRepository 类注释）：不写 ORDER BY 时
            // 行的物理顺序由数据库决定，会随 vacuum / 索引选择漂移，
            // 于是"同一批语料在两台机器上构建出的索引可能不同名次"。
            wrapper.orderByAsc("doc_id");
            List<KnowledgeDocEntity> rows = mapper.selectList(wrapper);
            List<KnowledgeDoc> out = new ArrayList<>(rows.size());
            for (KnowledgeDocEntity row : rows) {
                out.add(toDoc(row));
            }
            return List.copyOf(out);
        });
    }

    @Override
    public Optional<KnowledgeDoc> findById(String docId) {
        if (docId == null || docId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(withMapper(mapper -> mapper.selectById(docId))).map(MybatisKnowledgeCorpusRepository::toDoc);
    }

    @Override
    public int count() {
        return withMapper(mapper -> Math.toIntExact(mapper.selectCount(null)));
    }

    // ------------------------------------------------------------------
    // 写
    // ------------------------------------------------------------------

    @Override
    public void save(KnowledgeDoc doc) {
        requireWritable(doc);
        withMapper(mapper -> {
            KnowledgeDocEntity entity = toEntity(doc, LocalDateTime.now());
            // 先查后写，而不是 "insert ... on conflict do update"：
            // 后者是 PostgreSQL 方言（H2 的兼容模式不认），会让这份实现与离线测试用的库
            // 分道扬镳。代价是"两个写者同时插同一个 ID"可能撞主键 ——
            // 写语料是管理动作，出现冲突时抛出的主键冲突异常本身就是正确的信号。
            if (mapper.selectById(doc.id()) == null) {
                mapper.insert(entity);
            } else {
                mapper.updateById(entity);
            }
            return null;
        });
    }

    @Override
    public boolean deleteById(String docId) {
        if (docId == null || docId.isBlank()) {
            return false;
        }
        return withMapper(mapper -> mapper.deleteById(docId)) > 0;
    }

    @Override
    public int seedIfEmpty(List<KnowledgeDoc> seed) {
        if (seed == null || seed.isEmpty()) {
            return 0;
        }
        for (KnowledgeDoc doc : seed) {
            requireWritable(doc);
        }
        // 整个引导过程放在一个会话里，走本地事务：中途失败不会留下"半灌"的语料
        // （半灌的语料会让索引构建出一个既不等于内置语料、也不等于期望内容的快照，
        //  而这种状态从接口层完全看不出来）。
        try (SqlSession session = sessionFactory.openSession(false)) {
            KnowledgeDocMapper mapper = session.getMapper(KnowledgeDocMapper.class);
            if (Math.toIntExact(mapper.selectCount(null)) > 0) {
                return 0;
            }
            LocalDateTime now = LocalDateTime.now();
            for (KnowledgeDoc doc : seed) {
                mapper.insert(toEntity(doc, now));
            }
            session.commit();
            log.info("知识库为空，已灌入内置演示语料 {} 篇 -> {}", seed.size(), describe());
            return seed.size();
        }
    }

    @Override
    public String describe() {
        return "mybatis-plus(jdbc=" + safeUrl(options.jdbcUrl()) + ", table=" + KnowledgeDocEntity.TABLE + ")";
    }

    @Override
    public void close() {
        dataSource.close();
    }

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    /**
     * 开一个自动提交会话执行一段映射操作。
     *
     * <p>{@code openSession(true)} 是自动提交。单条读/单条写用它够了；
     * 需要多条语句原子完成的地方（{@link #seedIfEmpty}）显式用
     * {@code openSession(false)} + {@code commit()}。
     *
     * <p>{@code try-with-resources} 保证会话一定被关：MyBatis 的 {@code SqlSession}
     * 持有 JDBC Connection，不关就是连接泄漏 —— 而 Hikari 池只有
     * {@code pool-size} 个连接，泄漏的表现是"跑一阵子之后所有语料操作一起卡住"。
     */
    private <T> T withMapper(Function<KnowledgeDocMapper, T> body) {
        try (SqlSession session = sessionFactory.openSession(true)) {
            return body.apply(session.getMapper(KnowledgeDocMapper.class));
        }
    }

    private static KnowledgeDocEntity toEntity(KnowledgeDoc doc, LocalDateTime updatedAt) {
        KnowledgeDocEntity entity = new KnowledgeDocEntity();
        entity.setDocId(doc.id());
        entity.setTenantId(doc.tenantId());
        entity.setTitle(doc.title());
        entity.setBody(doc.body());
        entity.setUpdatedAt(updatedAt);
        return entity;
    }

    private static KnowledgeDoc toDoc(KnowledgeDocEntity entity) {
        // 走 KnowledgeDoc 的构造校验：库里若存在非法数据（比如手工插入的空租户），
        // 在这里就会被拦成一条明确的异常，而不是让一个 tenantId=null 的文档流进检索路径，
        // 变成后续某个 continue 判断里的 NullPointerException。
        return new KnowledgeDoc(entity.getDocId(), entity.getTenantId(), entity.getTitle(), entity.getBody());
    }

    /**
     * 写入前的列宽校验。
     *
     * <p>只校验<b>数据库有宽度上限的列</b>：{@code doc_id / tenant_id / title}。
     * {@code body} 是 {@code TEXT}（无上限），所以不设人为上限 ——
     * 编一个"正文最多 10000 字"的规则出来，只会让真实的长文档被莫名拒收。
     */
    private static void requireWritable(KnowledgeDoc doc) {
        if (doc == null) {
            throw AgentException.of(AgentErrorCode.PARAM_INVALID, "文档不能为 null");
        }
        requireLength("docId", doc.id(), MAX_DOC_ID_LENGTH);
        requireLength("tenantId", doc.tenantId(), MAX_TENANT_ID_LENGTH);
        requireLength("title", doc.title(), MAX_TITLE_LENGTH);
    }

    private static void requireLength(String field, String value, int max) {
        if (value != null && value.length() > max) {
            throw AgentException.of(AgentErrorCode.PARAM_INVALID,
                    field + " 超长（" + value.length() + " > 列宽上限 " + max + "）");
        }
    }

    /**
     * 连接串去掉查询串后再进日志 / 诊断端点。
     *
     * <p>JDBC URL 允许把口令写在查询参数里（{@code ?user=..&password=..}），
     * 而 {@link #describe()} 的输出会进启动日志、也可能出现在诊断接口的响应里。
     * 这里主动砍掉查询串，而不是"假设运维不会那么写"。
     *
     * <p>包级可见是为了让单测能直接钉住这条行为 —— 通过 {@code describe()} 间接验的话，
     * 得先构造一个带查询串的真实连接，代价远大于收益。
     */
    static String safeUrl(String jdbcUrl) {
        int query = jdbcUrl.indexOf('?');
        return query < 0 ? jdbcUrl : jdbcUrl.substring(0, query);
    }
}
