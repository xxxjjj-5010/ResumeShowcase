package com.agenthub.app.kb.pg;

import com.agenthub.app.ai.HashEmbeddingModel;
import com.agenthub.app.kb.HashEmbedding;
import com.agenthub.app.kb.InMemoryKnowledgeCorpus;
import com.agenthub.app.kb.KnowledgeDoc;
import com.agenthub.core.rag.EmbeddingModel;
import com.agenthub.core.rag.HybridRetriever;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 真实 PostgreSQL + pgvector 上的知识库存储与两路召回。
 *
 * <h2>它替换的是哪一层</h2>
 * {@link InMemoryKnowledgeCorpus} 那两个方法（{@code vectorSearch} / {@code keywordSearch}）
 * 在类注释里就写着"对应到生产环境就是 PGvector 的 HNSW 查询和 PostgreSQL 的全文检索查询"。
 * 本类就是那句话的落地：<b>只替换这两个召回方法</b>，
 * 而文档正文（{@code byId}）与词面证据（{@code lexicalEvidence}）仍然由进程内那份语料提供。
 *
 * <p>这样做不是为了省事，而是为了<b>让对照实验成立</b>：两侧共用同一批文档、同一个精排器、
 * 同一套阈值，唯一的变量就是"召回这一层是哈希替身还是真库"。
 * 如果连精排也一起换掉，一次实验里就有两个变量，"召回率变化来自哪里"将无法归因。
 *
 * <h2>为什么两路都用真索引，而不是"把内存里的结果塞进一张表"</h2>
 * <ul>
 *   <li><b>向量路</b>：{@code ORDER BY embedding <=> ?::vector} 走 HNSW 索引，
 *       余弦距离由数据库计算。进程内的哈希余弦是"词面重叠的平滑版"，
 *       而 HNSW 是真正的近似最近邻检索 —— 索引带来的<b>近似误差</b>是只有真库才有的现象。</li>
 *   <li><b>全文路</b>：{@code content_tsv @@ to_tsquery(...)} 走 GIN 索引，
 *       排名用 {@code ts_rank_cd}。它和进程内那个 IDF 加权的 mini-BM25
 *       <b>不是同一个打分口径</b>（见下方"已知口径差异"）。</li>
 * </ul>
 *
 * <h2>中文全文检索怎么落地（这是本类最需要解释的一处取舍）</h2>
 * PostgreSQL 的 {@code 'simple'} 词典不做分词，中文会被整段当成一个词元 ——
 * 直接 {@code to_tsvector('simple', '差旅报销制度')} 得到的词元是整句，
 * 用它做 {@code @@} 匹配等于"必须逐字全等"，全文路直接废掉。
 *
 * <p>真正的生产做法是装 {@code zhparser} 或 {@code pg_bigm} 扩展。本机镜像里没有，
 * 所以这里采用第二种常见做法：<b>在应用层用与离线替身完全一致的分词器切好，
 * 把词元串写进 {@code lexemes} 列，再由 {@code to_tsvector('simple', lexemes)} 生成 tsvector</b>
 * （生成列 + GIN 索引）。这样：
 * <ul>
 *   <li>PG 侧仍然是<b>真的</b> tsvector + GIN 索引 + {@code ts_rank_cd} 排名，
 *       不是"在应用里做全文再假装是数据库做的"；</li>
 *   <li>分词结果可复现，评测数字不会因为扩展版本差异而漂移；</li>
 *   <li>换成 zhparser 时只需要改生成列的定义（{@code to_tsvector('zhparser', content)}），
 *       Java 侧一行不用动 —— 这条迁移路径是刻意留出来的。</li>
 * </ul>
 *
 * <h2>三条已知口径差异（不要当成 bug，也不要靠调参绕）</h2>
 * <ol>
 *   <li><b>分词口径不同</b>：进程内全文路用"单字 + 二元组"（{@link HashEmbedding#tokens}），
 *       本类用"二元组 + latin、丢单字"（{@link InMemoryKnowledgeCorpus#contentTokens}）。
 *       原因是 tsvector 里塞单字会让 GIN 索引急剧膨胀，且中文虚词会让 {@code @@} 几乎命中全库。
 *       后者才是真实中文分词器（IK / jieba）的输出形态。</li>
 *   <li><b>{@code ts_rank_cd} 不带 IDF</b>。它按词频与"覆盖密度"打分，
 *       没有 BM25 的逆文档频率项 —— 于是"罕见词命中一次"的权重不如 mini-BM25 那么大。
 *       这是 PostgreSQL 全文检索的固有特性，不是配置问题。</li>
 *   <li><b>分数不可比</b>：向量路给余弦相似度（0~1），全文路给 {@code ts_rank_cd}（无上界）。
 *       这正是 {@code RrfFusion} 只用名次、不用分数的原因 —— 融合层对量纲免疫。</li>
 * </ol>
 *
 * <h2>租户隔离的位置</h2>
 * {@code tenant_id = ?} 出现在每一句 SQL 的 WHERE 里，是<b>下推</b>而不是"取回来再过滤"。
 * 进程内实现在这一点上是对的（遍历时就 {@code continue}），真库这一侧必须同样对 ——
 * 否则"取回后过滤"会让别人的数据进进程内存，还会占掉本租户的 LIMIT 名额。
 */
public class PgVectorStore implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(PgVectorStore.class);

    private final PgVectorOptions options;
    private final HikariDataSource dataSource;

    /** 向量化模型。与 {@link PgVectorOptions#dimension()} 必须一致，见构造器校验。 */
    private final EmbeddingModel embeddingModel;

    public PgVectorStore(PgVectorOptions options) {
        this(options, HashEmbeddingModel.INSTANCE);
    }

    /**
     * 完整构造。
     *
     * <h2>为什么这里要主动对账"配置的维度"与"模型的维度"</h2>
     * 维度有<b>两个来源</b>：配置项 {@code agenthub.pgvector.dimension} 与
     * {@link EmbeddingModel#dimension()}。而 pgvector 的列宽只能有一个来源 ——
     * 列是 {@code vector(N)}，写进去的向量长度必须恰好是 {@code N}。
     *
     * <p>两个来源不一致时的表现取决于谁"赢"，两种都很难查：
     * <ul>
     *   <li>DDL 用配置、写入用模型 → 插入时报 {@code expected 256 dimensions, not 1536}，
     *       错误出现在 upsert 路径上，看不出是配置错了；</li>
     *   <li>反过来 → 建表按模型的维度，配置项从此是个没人读的装饰品。</li>
     * </ul>
     * 更隐蔽的是"维度相同但来自不同模型"：两批向量不可比，相似度变成噪声，
     * <b>一行日志都不会有</b>。所以这里在<b>构造期</b>就把两者钉死：
     * 不一致直接抛，把问题挡在启动时刻。
     */
    public PgVectorStore(PgVectorOptions options, EmbeddingModel embeddingModel) {
        this.options = options;
        this.embeddingModel = embeddingModel;
        if (embeddingModel.dimension() != options.dimension()) {
            throw new IllegalArgumentException(String.format(
                    "向量维度不一致：agenthub.pgvector.dimension=%d，而当前向量模型 %s 输出 %d 维。"
                            + "pgvector 不支持原地改维度，换模型必须同时改这一项并重建 embedding 列 —— "
                            + "否则要么插入报错，要么两批不可比的向量共存，相似度静默退化成噪声。",
                    options.dimension(), embeddingModel.modelId(), embeddingModel.dimension()));
        }

        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(options.jdbcUrl());
        config.setUsername(options.username());
        config.setPassword(options.password());
        config.setMaximumPoolSize(options.poolSize());
        config.setPoolName("agenthub-pgvector");

        // 负值 = 构造时连一次都不试，失败推迟到第一次真正取连接。
        // 本工程的硬约束是"没有中间件也要能起进程"：数据库没起来时，
        // 构造失败会让整个 Spring 上下文起不来，而正确行为是"应用能起、检索这一路降级"。
        config.setInitializationFailTimeout(-1);
        config.setMinimumIdle(0);

        // 默认 30s 太长：数据库不可达时，请求会先被挂住 30 秒才轮到降级逻辑，
        // 表现为"接口莫名其妙卡半分钟"，而日志里只有一条取连接超时。
        // 3s 之后失败、由 HybridRetriever 走"单路降级"，用户侧仍能拿到全文检索的结果。
        config.setConnectionTimeout(3_000L);
        config.setValidationTimeout(2_000L);

        this.dataSource = new HikariDataSource(config);
    }

    public PgVectorOptions options() {
        return options;
    }

    public String table() {
        return options.table();
    }

    // ------------------------------------------------------------------
    // Schema 初始化
    // ------------------------------------------------------------------

    /**
     * 幂等地建表、建索引，并把给定语料灌进去。
     *
     * <p>本工程的定位是"演示 + 可复跑"，所以没有引 Flyway/Liquibase：
     * 一个建表语句 + 一个 upsert 已经能保证"跑十次和跑一次等价"。
     * 真正要演进表结构时再引迁移工具，现在引只会多一个必须联网的构建期依赖。
     *
     * <p>注意索引里的两个参数：{@code vector_cosine_ops} 必须与查询用的
     * {@code <=>} 运算符<b>配对</b>（用错算符索引不会被使用，退化成全表扫描，
     * 而 {@code EXPLAIN} 之外没有任何地方会提示这件事）。
     */
    public void initialize(List<KnowledgeDoc> docs) {
        if (docs == null || docs.isEmpty()) {
            throw new IllegalArgumentException("语料不能为空");
        }
        String table = options.table();
        try (Connection conn = dataSource.getConnection()) {
            try (Statement st = conn.createStatement()) {
                st.execute(ddl(table));
                for (String indexSql : indexDdl(table)) {
                    st.execute(indexSql);
                }
            }
            upsertAll(conn, docs);
            log.info("PGvector 已就绪: table={} dimension={} docs={} 索引={}",
                    table, options.dimension(), docs.size(),
                    options.iterativeScan() ? "hnsw(iterative_scan=strict_order)" : "hnsw");
        } catch (SQLException e) {
            throw new IllegalStateException("PGvector 初始化失败: " + e.getMessage(), e);
        }
    }

    private String ddl(String table) {
        // 维度写进列类型。pgvector 不支持原地改维度，所以维度变更 = 换列 = 需要重建表，
        // 这里刻意不做"ALTER"，让维度不一致时以一条明确的 DDL 差异暴露出来，
        // 而不是让插入在运行时零散地报"expected 256 dimensions, not 512"。
        return "CREATE TABLE IF NOT EXISTS " + table + " (\n"
                + "    tenant_id   VARCHAR(64)  NOT NULL,\n"
                + "    doc_id      VARCHAR(64)  NOT NULL,\n"
                + "    title       TEXT         NOT NULL,\n"
                + "    content     TEXT         NOT NULL,\n"
                + "    lexemes     TEXT         NOT NULL,\n"
                + "    embedding   vector(" + options.dimension() + ") NOT NULL,\n"
                + "    content_tsv tsvector GENERATED ALWAYS AS (to_tsvector('simple', lexemes)) STORED,\n"
                + "    updated_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),\n"
                + "    PRIMARY KEY (tenant_id, doc_id)\n"
                + ")";
    }

    private List<String> indexDdl(String table) {
        return List.of(
                // 向量路：HNSW + 余弦距离。m / ef_construction 只在建索引时生效，
                // 改它们必须重建索引（DROP + CREATE），改配置重启是不够的。
                "CREATE INDEX IF NOT EXISTS " + table + "_embedding_hnsw"
                        + " ON " + table + " USING hnsw (embedding vector_cosine_ops)"
                        + " WITH (m = " + options.hnswM()
                        + ", ef_construction = " + options.hnswEfConstruction() + ")",
                // 全文路：GIN。tsvector 越大建索引越慢，单字不进 lexemes 也有这一层考虑。
                "CREATE INDEX IF NOT EXISTS " + table + "_tsv_gin"
                        + " ON " + table + " USING gin (content_tsv)",
                // 租户列进索引：所有查询都带 tenant_id，
                // 复合索引能让"先按租户收敛再排序"这条路径有索引可用。
                // 注意这里<b>不能</b>用 (tenant_id, doc_id) 这种写法当主键替代品 ——
                // 主键已经建了唯一索引，这一条只是让规划器多一个可选项，重复索引的代价由它自己权衡。
                "CREATE INDEX IF NOT EXISTS " + table + "_tenant"
                        + " ON " + table + " (tenant_id)");
    }

    private void upsertAll(Connection conn, List<KnowledgeDoc> docs) throws SQLException {
        String sql = "INSERT INTO " + options.table()
                + " (tenant_id, doc_id, title, content, lexemes, embedding, updated_at)"
                + " VALUES (?, ?, ?, ?, ?, ?::vector, now())"
                + " ON CONFLICT (tenant_id, doc_id) DO UPDATE SET"
                + "   title = EXCLUDED.title,"
                + "   content = EXCLUDED.content,"
                + "   lexemes = EXCLUDED.lexemes,"
                + "   embedding = EXCLUDED.embedding,"
                + "   updated_at = now()";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (KnowledgeDoc doc : docs) {
                ps.setString(1, doc.tenantId());
                ps.setString(2, doc.id());
                ps.setString(3, doc.title());
                ps.setString(4, doc.body());
                ps.setString(5, lexemes(doc.embedText()));
                ps.setString(6, toVectorLiteral(embeddingModel.embed(doc.embedText())));
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    // ------------------------------------------------------------------
    // 两路召回
    // ------------------------------------------------------------------

    /**
     * 向量路：HNSW 近似最近邻。
     *
     * <p>{@code ORDER BY embedding <=> ?::vector} 必须与索引的
     * {@code vector_cosine_ops} 配对，否则规划器不会用这个索引。
     *
     * <p>只保留余弦为正的候选，与进程内实现的过滤条件一致
     * （{@code InMemoryKnowledgeCorpus.vectorSearch} 里是 {@code score > 0d}）。
     * 保持两侧同一口径，对照实验才只反映"引擎差异"。
     */
    public List<HybridRetriever.ScoredDoc> vectorSearch(String tenantId, String query, int topN) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        String vectorLiteral = toVectorLiteral(embeddingModel.embed(query));
        String sql = "SELECT doc_id, 1 - (embedding <=> ?::vector) AS score"
                + " FROM " + options.table()
                + " WHERE tenant_id = ?"
                + "   AND 1 - (embedding <=> ?::vector) > 0"
                + " ORDER BY embedding <=> ?::vector"
                + " LIMIT ?";
        try (Connection conn = dataSource.getConnection()) {
            applyHnswSession(conn, topN);
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, vectorLiteral);
                ps.setString(2, tenantId);
                ps.setString(3, vectorLiteral);
                ps.setString(4, vectorLiteral);
                ps.setInt(5, topN);
                return readScored(ps, "vector");
            }
        } catch (SQLException e) {
            throw new IllegalStateException("PGvector 向量检索失败: " + e.getMessage(), e);
        }
    }

    /**
     * 全文路：GIN 索引 + {@code ts_rank_cd} 排名。
     *
     * <h2>为什么是 OR 而不是 AND</h2>
     * {@code plainto_tsquery} 会把多个词元用 {@code &} 连起来（AND），
     * 而一个中文提问经二元组切分后会产生十几个词元 —— AND 意味着
     * "文档必须包含提问里的每一个二元组才命中"，实际几乎什么都召不回，
     * 召回率会掉到接近 0，而后用 RRF 也无法补救（另一路给不出候选）。
     *
     * <p>所以这里显式用 {@code to_tsquery} 拼 {@code |}（OR）：<b>召回阶段要宽</b>，
     * 宁可多召回交给 RRF 与精排去取舍。这与进程内全文路的语义一致
     * （它也是"命中任意词元即计分"）。
     *
     * <p>另外：{@code to_tsquery} 在收到空查询串时会直接报错，
     * 所以"切不出词元"必须在 Java 侧提前返回空列表，不能指望数据库容忍。
     */
    public List<HybridRetriever.ScoredDoc> keywordSearch(String tenantId, String query, int topN) {
        String tsQuery = toTsQuery(query);
        if (tsQuery == null) {
            return List.of();
        }
        String sql = "SELECT c.doc_id, ts_rank_cd(c.content_tsv, q) AS score"
                + " FROM " + options.table() + " c, to_tsquery('simple', ?) q"
                + " WHERE c.tenant_id = ? AND c.content_tsv @@ q"
                + " ORDER BY score DESC, c.doc_id ASC"
                + " LIMIT ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tsQuery);
            ps.setString(2, tenantId);
            ps.setInt(3, topN);
            return readScored(ps, "keyword");
        } catch (SQLException e) {
            throw new IllegalStateException("PGvector 全文检索失败: " + e.getMessage(), e);
        }
    }

    /** 表里现有的行数，供冒烟检查与排障使用。 */
    public int rowCount() {
        try (Connection conn = dataSource.getConnection();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT count(*) FROM " + options.table())) {
            return rs.next() ? rs.getInt(1) : 0;
        } catch (SQLException e) {
            throw new IllegalStateException("统计行数失败: " + e.getMessage(), e);
        }
    }

    /**
     * 把 HNSW 的两个会话级参数钉在当前连接上。
     *
     * <p>两个都是<b>整型 GUC，不是绑定参数</b> —— 参数化不了，只能拼字符串。
     * 值来自配置且已在 {@link PgVectorOptions} 里校验为正整数，不构成注入面。
     *
     * <p>{@code hnsw.iterative_scan = strict_order} 是 pgvector 0.8 才有的能力，
     * 它专治"带 WHERE 过滤的向量检索"：默认行为下 HNSW 先取出 {@code ef_search} 条候选，
     * <b>再</b>用 {@code tenant_id} 过滤，于是别的租户的候选把名额占掉、
     * 本租户可能只剩几条（极端情况下一条不剩）。开启迭代扫描后，
     * 索引会继续往下走直到凑够 LIMIT 条、且保证按真实距离有序。
     * 这一条在执行多租户向量检索时是必须打开的，否则表现为"小租户检索结果莫名很少"。
     */
    private void applyHnswSession(Connection conn, int topN) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("SET hnsw.ef_search = " + options.effectiveEfSearch(topN));
            if (options.iterativeScan()) {
                st.execute("SET hnsw.iterative_scan = strict_order");
            }
        }
    }

    private static List<HybridRetriever.ScoredDoc> readScored(PreparedStatement ps, String route)
            throws SQLException {
        List<HybridRetriever.ScoredDoc> hits = new ArrayList<>();
        try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                hits.add(new HybridRetriever.ScoredDoc(rs.getString(1), rs.getDouble(2)));
            }
        }
        // 与进程内实现一样按分数降序、同分按 docId 字典序，保证同一 query 在任何机器上结果一致
        hits.sort(java.util.Comparator
                .comparingDouble(HybridRetriever.ScoredDoc::score).reversed()
                .thenComparing(HybridRetriever.ScoredDoc::docId));
        return List.copyOf(hits);
    }

    // ------------------------------------------------------------------
    // 文本与向量字面量
    // ------------------------------------------------------------------

    /**
     * 文档侧的词元串：空格分隔，直接喂给 {@code to_tsvector('simple', ...)}。
     *
     * <p>用 {@link InMemoryKnowledgeCorpus#contentTokens}（二元组 + latin、丢单字），
     * 理由见类注释"已知口径差异"第 1 条。
     */
    static String lexemes(String text) {
        return String.join(" ", new LinkedHashSet<>(InMemoryKnowledgeCorpus.contentTokens(text)));
    }

    /**
     * 查询侧：把词元拼成 {@code to_tsquery} 能吃的 OR 表达式。
     *
     * <p>每个词元用单引号包成"字面量词元"，它有两个作用：
     * 一是挡住 {@code & | ! ( ) : *} 这些 tsquery 语法字符被当成算符；
     * 二是让词元里的连字符等被当成普通字符而不是短语分隔。
     * 内部单引号按 SQL 字面量规则双写 —— 虽然当前分词器不会产出单引号，
     * 但这行转义的成本是零，而它的缺失会在换分词器时才暴露。
     *
     * @return 可直接作为 SQL 参数的值；查询里切不出词元时返回 {@code null}
     *         （调用方据此提前返回，而不是把空串丢给 {@code to_tsquery} 让它报错）
     */
    static String toTsQuery(String query) {
        if (query == null || query.isBlank()) {
            return null;
        }
        Set<String> tokens = new LinkedHashSet<>(InMemoryKnowledgeCorpus.contentTokens(query));
        if (tokens.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (String token : tokens) {
            if (sb.length() > 0) {
                sb.append(" | ");
            }
            sb.append('\'').append(token.replace("'", "''")).append('\'');
        }
        return sb.toString();
    }

    /**
     * {@code float[]} → pgvector 的字面量 {@code [0.1,0.2,...]}。
     *
     * <h2>为什么不用官方的 {@code com.pgvector:pgvector} Java 类型</h2>
     * 用官方类型需要在每个连接上调用 {@code PGvector.addVectorType(conn)} 注册，
     * 而漏掉这步的报错发生在"某个从池里拿到的连接上"，与 SQL 本身毫无关系，很难定位。
     * 字面量 + {@code ?::vector} 显式转换只有一个动作、一个位置，出错信息也直指类型转换本身。
     * 两者最终发给服务端的东西是同一个：扩展的输入函数解析一段文本。
     *
     * <p>{@link Float#toString} 的输出<b>与区域设置无关</b>（永远用 {@code .} 作小数点），
     * 这一点很关键 —— 在 {@code Locale} 被切成德语的环境里用
     * {@code String.format("%f")} 会产出 {@code 0,123}，pgvector 会直接报解析失败。
     * 这里的 {@code Locale.ROOT} 只是对将来有人把实现换成 {@code String.format} 时的显式约束。
     */
    static String toVectorLiteral(float[] vector) {
        StringBuilder sb = new StringBuilder(vector.length * 8 + 2);
        sb.append('[');
        for (int i = 0; i < vector.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(String.format(Locale.ROOT, "%.7f", vector[i]));
        }
        sb.append(']');
        return sb.toString();
    }

    @Override
    public void close() {
        dataSource.close();
    }
}
