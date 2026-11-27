package com.agenthub.app.kb.repo;

import com.agenthub.app.kb.KnowledgeDoc;
import com.agenthub.app.kb.SeedKnowledge;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 语料落库仓储的真库端到端：MyBatis-Plus + 真 PostgreSQL。
 *
 * <h2>它验的到底是什么（离线那层验不了的东西）</h2>
 * 离线那层（H2）验的是映射与语义；本类验的是<b>持久化本身</b> ——
 * 一句"语料落库了"只有下面两条同时成立才算数：
 * <ol>
 *   <li><b>数据不在 Java 对象里</b>：换一个仓储实例（新连接池、新会话工厂、新发的 SQL）
 *       仍然读得到，才算真的落到了数据库。只在自己那个实例里读得到，
 *       与"存在一个字段里"没有任何区别；</li>
 *   <li><b>引导只发生一次</b>：第二个实例启动时不会把语料重置回出厂状态。
 *       少了这一条，"落库"会在每次重启时把管理员录入的内容悄悄抹掉。</li>
 * </ol>
 * 真正的"跨进程"证据在真进程端到端里给（重启 JVM 后仍有那篇文档）。
 * 本类能做到的是排除"数据在内存里"这一可能 —— 这一点在同一个 JVM 内已经足以判定。
 *
 * <h2>为什么数据库不可达时只跳过、不失败</h2>
 * 与 {@code RetrievalRecallEvalTest} / {@code RedisBackedComponentsTest} 同一口径：
 * 门禁的承诺是"一个没装中间件的环境 checkout 下来仍能跑绿"。
 * 跳过原因记在 {@link #unavailableReason}，由需要真库的用例自己 {@code assumeTrue} ——
 * 而不是在 {@code @BeforeAll} 里整类 abort（那样 surefire 会报
 * {@code Tests run: 0, Skipped: 0}，"因为没数据库而跳过"与"这个类不存在"在报告上无法区分）。
 *
 * <h2>为什么用独立的 schema（而不是独立的表名）</h2>
 * 表名由 {@code KnowledgeDocEntity.TABLE} 唯一定义、不可配置（那正是为了修掉
 * "建表用配置名、查询用注解名"这个缺陷）。所以这里改的是<b>schema</b>：
 * 测试的一切动作都发生在 {@code agenthub_it} 里，永远碰不到应用实例用的 {@code public}。
 * 这本来就是更正确的隔离层次 —— 表名属于代码，库/schema 属于部署。
 *
 * <p>开跑前 {@code DROP TABLE IF EXISTS} 是必需的：上一轮跑完表会留在 schema 里，
 * 而"空库引导"的判据是"表空不空"。不清场的话第二次跑根本不会灌数据，
 * 断言验的就变成了"上一轮遗留的状态"—— 这种测试会在干净 CI 上绿、在开发机上红。
 */
@DisplayName("语料落库仓储 · 真 PostgreSQL（不可达时只跳过真库用例）")
class KnowledgeCorpusPersistenceIntegrationTest {

    /** 测试专用 schema。与应用的 public 完全隔离。 */
    private static final String TEST_SCHEMA = "agenthub_it";

    private static KnowledgeCorpusOptions options;
    private static MybatisKnowledgeCorpusRepository repository;

    /** 真库不可用的原因；{@code null} 表示已连上。 */
    private static String unavailableReason;

    @BeforeAll
    static void openOrSkip() {
        String baseUrl = env("AGENTHUB_PG_URL", "jdbc:postgresql://127.0.0.1:5432/agenthub");
        String user = env("AGENTHUB_PG_USER", "hub");
        String password = env("AGENTHUB_PG_PASSWORD", "hub123456");

        try (Connection conn = DriverManager.getConnection(baseUrl, user, password);
             Statement st = conn.createStatement()) {
            st.execute("CREATE SCHEMA IF NOT EXISTS " + TEST_SCHEMA);
        } catch (SQLException e) {
            unavailableReason = "PostgreSQL 不可达（只跳过真库用例，不算失败）：" + e.getMessage();
            return;
        }

        options = new KnowledgeCorpusOptions(withSchema(baseUrl), user, password, 2, true);

        // 清场 + 连通性探测（一次动作两件事：连不上就说明真库不可用）
        try (Connection conn = open();
             Statement st = conn.createStatement()) {
            st.execute("DROP TABLE IF EXISTS " + KnowledgeDocEntity.TABLE);
        } catch (SQLException e) {
            unavailableReason = "PostgreSQL 不可达（只跳过真库用例，不算失败）：" + e.getMessage();
            return;
        }

        try {
            repository = new MybatisKnowledgeCorpusRepository(options);
        } catch (RuntimeException e) {
            unavailableReason = "PostgreSQL 不可达（只跳过真库用例，不算失败）：" + e.getMessage();
        }
    }

    @AfterAll
    static void closeRepository() {
        if (repository != null) {
            repository.close();
        }
    }

    /** 把孤立的 schema 挂到连接上（原来的查询串要保留，所以不能无脑接 {@code ?}）。 */
    private static String withSchema(String baseUrl) {
        return baseUrl + (baseUrl.contains("?") ? "&" : "?") + "currentSchema=" + TEST_SCHEMA;
    }

    private static Connection open() throws SQLException {
        return DriverManager.getConnection(options.jdbcUrl(), options.username(), options.password());
    }

    private static String env(String key, String fallback) {
        String v = System.getenv(key);
        return v == null || v.isBlank() ? fallback : v;
    }

    // ------------------------------------------------------------------

    @Test
    @DisplayName("配置校验不需要数据库：任何环境下都跑（保证报告里有非跳过的用例）")
    void optionsValidationNeedsNoDatabase() {
        assertThat(new KnowledgeCorpusOptions("jdbc:postgresql://db:5432/hub", "hub", "p", 2, true))
                .isNotNull();
        assertThat(new KnowledgeCorpusOptions("jdbc:postgresql://db:5432/hub", "hub", "p", 2, true)
                .seedIfEmpty()).isTrue();
    }

    @Test
    @DisplayName("真库落表：建表 + 空库引导，行数与三方口径一致")
    void schemaAndSeedLandInRealPostgres() throws SQLException {
        Assumptions.assumeTrue(repository != null, unavailableReason);
        List<KnowledgeDoc> seed = SeedKnowledge.docs();

        int seeded = repository.seedIfEmpty(seed);

        assertThat(seeded).isEqualTo(seed.size());
        assertThat(repository.count()).isEqualTo(seed.size());
        // 三方核对：语料清单 / 仓储 count / 直接 SELECT count(*)
        // 只看仓储的 count 不够 —— 它可能来自某个缓存，而不是数据库本身。
        assertThat(rawCount()).isEqualTo(seed.size());
        // 建表时那条租户索引必须真的建出来了
        assertThat(indexNames()).contains("idx_" + KnowledgeDocEntity.TABLE + "_tenant");
    }

    @Test
    @DisplayName("数据不在 Java 对象里：换一个仓储实例（新连接池、新 SQL）仍然读得到")
    void dataOutlivesTheRepositoryInstance() {
        Assumptions.assumeTrue(repository != null, unavailableReason);
        KnowledgeDoc saved = new KnowledgeDoc("A-IT-99", "tenant-a", "集成测试新增制度",
                "这是一条只在集成测试里写入的语料，用来验证它不依赖写入方的进程内存。");
        repository.save(saved);

        // 第二个实例：独立连接池、独立会话工厂。它读到的每一行都是真库发的。
        try (MybatisKnowledgeCorpusRepository second = new MybatisKnowledgeCorpusRepository(options)) {
            assertThat(second.findById("A-IT-99")).get()
                    .extracting(KnowledgeDoc::body).isEqualTo(saved.body());
            assertThat(second.count()).isEqualTo(repository.count());
        }
        // 清掉，避免影响别的用例对"语料条数"的假设
        assertThat(repository.deleteById("A-IT-99")).isTrue();
    }

    @Test
    @DisplayName("第二个实例不会重新引导：库里已有数据时一篇都不写")
    void secondInstanceDoesNotReseed() {
        Assumptions.assumeTrue(repository != null, unavailableReason);
        int before = repository.count();

        try (MybatisKnowledgeCorpusRepository second = new MybatisKnowledgeCorpusRepository(options)) {
            int seeded = second.seedIfEmpty(SeedKnowledge.docs());
            assertThat(seeded).isZero();
            assertThat(second.count()).isEqualTo(before);
        }
        assertThat(repository.count()).isEqualTo(before);
    }

    @Test
    @DisplayName("读取顺序跨实例稳定：docId 升序由 ORDER BY 保证，不依赖物理顺序")
    void loadAllOrderIsStableAcrossInstances() {
        Assumptions.assumeTrue(repository != null, unavailableReason);

        List<String> first = repository.loadAll().stream().map(KnowledgeDoc::id).toList();
        List<String> second;
        try (MybatisKnowledgeCorpusRepository other = new MybatisKnowledgeCorpusRepository(options)) {
            second = other.loadAll().stream().map(KnowledgeDoc::id).toList();
        }

        assertThat(first).isSorted();
        assertThat(second).isEqualTo(first);
    }

    @Test
    @DisplayName("中文与特殊字符经真 PostgreSQL 原样往返")
    void chineseRoundTrips() {
        Assumptions.assumeTrue(repository != null, unavailableReason);
        KnowledgeDoc doc = repository.findById("A-EXPENSE-01").orElseThrow();

        assertThat(doc.tenantId()).isEqualTo("tenant-a");
        assertThat(doc.title()).isEqualTo("差旅报销制度");
        assertThat(doc.body()).contains("一线城市 600 元每晚").contains("15 个工作日");
    }

    // ------------------------------------------------------------------

    private static long rawCount() throws SQLException {
        try (Connection conn = open();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT count(*) FROM " + KnowledgeDocEntity.TABLE)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static List<String> indexNames() throws SQLException {
        List<String> names = new ArrayList<>();
        // 限定 schemaname：否则同名表如果也在 public 里，这里会把它的索引一起报出来，
        // 于是"索引建没建"这个断言可能被另一个 schema 的索引满足 —— 假绿。
        try (Connection conn = open();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT indexname FROM pg_indexes WHERE schemaname = ? AND tablename = ?")) {
            ps.setString(1, TEST_SCHEMA);
            ps.setString(2, KnowledgeDocEntity.TABLE);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    names.add(rs.getString(1));
                }
            }
        }
        return names;
    }
}
