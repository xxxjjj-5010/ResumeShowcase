package com.agenthub.app.kb.pg;

import java.util.regex.Pattern;

/**
 * PGvector 后端的连接参数与索引参数。
 *
 * <h2>为什么是一个显式构造的 record，而不是 {@code @ConfigurationProperties}</h2>
 * 本工程有一条隐性约定：{@code AgentCoreConfiguration} 会被评测跑分器
 * （{@code QaEvalRunner} / {@code RetrievalRecallEvalTest}）用一个
 * "只注册这一个配置类"的 {@code AnnotationConfigApplicationContext} 直接加载，不起 Web 容器。
 * 在那个上下文里 {@code @ConfigurationProperties} 绑定的 record
 * <b>字段会全是 null</b>（它依赖 {@code @EnableConfigurationProperties} 注册的
 * {@code ConfigurationPropertiesBindingPostProcessor}，以及一个能被读到的配置源），
 * 而 {@code @Value("${...:默认}")} 自带默认值、照样能跑 —— 于是"评测里跑通、线上炸"
 * 这种最坏的失败模式就出现了。
 *
 * <p>所以这里跟工程里其它地方保持一致：参数由 {@code @Bean} 方法用 {@code @Value} 取出来，
 * 再显式传给构造函数，默认值只有一个来源（{@code application.yml} + 这里的兜底值）。
 *
 * @param jdbcUrl              JDBC 连接串
 * @param username             数据库用户
 * @param password             数据库口令
 * @param dimension            向量维度。<b>必须与写入时用的 embedding 维度一致</b>：
 *                             pgvector 不支持原地改维度，换 embedding 模型要重建列
 * @param table                表名。会被拼进 DDL，因此按 SQL 标识符白名单校验（见构造器）
 * @param hnswM                HNSW 每个节点的最大出边数。越大召回越高、索引越大
 * @param hnswEfConstruction   建索引时的候选队列长度。只影响建索引耗时与索引质量
 * @param efSearch             查询时的候选队列长度。这是"召回率 ↔ 延迟"的旋钮：
 *                             它必须 ≥ 单路 topN，否则 HNSW 根本给不出那么多行
 * @param poolSize             连接池上限
 * @param iterativeScan        是否开启 pgvector 0.8 的迭代索引扫描（见下方说明）
 */
public record PgVectorOptions(String jdbcUrl,
                              String username,
                              String password,
                              int dimension,
                              String table,
                              int hnswM,
                              int hnswEfConstruction,
                              int efSearch,
                              int poolSize,
                              boolean iterativeScan) {

    /**
     * 表名白名单。
     *
     * <p>表名会被 {@code String.format} 拼进 DDL/DML（JDBC 无法参数化标识符，
     * 这是 SQL 的固有限制）。配置项只有管理员能改，但"只有管理员能改"不是一个安全边界 ——
     * 一次错误的配置粘贴就能把 DDL 变成任意语句。白名单把这条路径彻底堵死。
     */
    private static final Pattern SAFE_IDENTIFIER = Pattern.compile("^[a-z_][a-z0-9_]{0,62}$");

    public PgVectorOptions {
        if (jdbcUrl == null || jdbcUrl.isBlank()) {
            throw new IllegalArgumentException("pgvector.jdbc-url 不能为空");
        }
        if (table == null || !SAFE_IDENTIFIER.matcher(table).matches()) {
            throw new IllegalArgumentException(
                    "pgvector.table 只允许小写字母/数字/下划线且以字母或下划线开头: " + table);
        }
        if (dimension <= 0) {
            throw new IllegalArgumentException("pgvector.dimension 必须为正");
        }
        if (efSearch <= 0) {
            throw new IllegalArgumentException("pgvector.ef-search 必须为正");
        }
        if (poolSize <= 0) {
            throw new IllegalArgumentException("pgvector.pool-size 必须为正");
        }
        if (hnswM <= 0 || hnswEfConstruction <= 0) {
            throw new IllegalArgumentException("HNSW 的 m / ef_construction 必须为正");
        }
    }

    /**
     * 查询时实际下发的 {@code hnsw.ef_search}。
     *
     * <h2>为什么必须随 topN 放大</h2>
     * HNSW 是近似最近邻：它先在图上走 {@code ef_search} 步、维护一个大小为 {@code ef_search}
     * 的候选队列，然后才被 {@code LIMIT} 截断。<b>候选队列比 LIMIT 小的时候，
     * 索引最多只能吐 {@code ef_search} 行</b> —— 于是"LIMIT 50"静默地变成"最多 40 行"，
     * 融合层以为拿到了 50 条候选，实际少了一截。
     * 这类偏差不会报错，只会表现为"召回率比预期低、且怎么调权重都没用"。
     *
     * @param topN 单路请求的行数
     * @return 实际要设置的值：取配置值与 topN 的较大者
     */
    public int effectiveEfSearch(int topN) {
        return Math.max(efSearch, topN);
    }
}
