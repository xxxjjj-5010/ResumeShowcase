package com.agenthub.app.kb.repo;

import com.agenthub.app.kb.KnowledgeDoc;
import com.agenthub.app.kb.SeedKnowledge;
import com.agenthub.common.exception.AgentException;
import com.baomidou.mybatisplus.annotation.TableName;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 语料落库仓储的离线回归：MyBatis-Plus + H2（PostgreSQL 兼容模式）。
 *
 * <h2>为什么这一层能用内存库，而真中间件的测试不用</h2>
 * 本类要验的东西<b>与"数据库是不是 PostgreSQL"无关</b>：
 * 实体注解与列名的对应关系、{@code ORDER BY} 的口径、插入与更新的分支、
 * 空库引导的幂等性、写入前的列宽校验。
 * 这些是最容易写错的部分，而它们恰恰不需要真库 ——
 * 用真 PG 才能跑的话，没装数据库的机器上这批断言只能整体跳过，
 * 于是"最容易错的地方"成了"唯一没有离线覆盖的地方"。
 *
 * <p>真库那一层另有其人（{@code KnowledgeCorpusPersistenceIntegrationTest}），
 * 它验的是"换一个数据源实例还读得到"这种<b>只有真库才成立</b>的性质。
 * 两层合起来才是完整证据：本类证映射与语义，那一类证持久化本身。
 *
 * <h2>表结构为什么能在两个库上跑</h2>
 * DDL 只用 {@code VARCHAR(n)} 与 {@code TEXT}，不含 PG 专有语法。
 * 这一条是设计而不是巧合，见 {@code MybatisKnowledgeCorpusRepository} 的类注释。
 *
 * <h2>隔离为什么靠"每例一个内存库"，而不是靠改表名</h2>
 * 表名由 {@link KnowledgeDocEntity#TABLE} 唯一定义、不可配置（原因见该类的类注释：
 * 曾经它可配置，结果是"建表用配置名、查询用注解名"）。
 * 所以隔离发生在<b>库</b>这一层：每个用例一个独立的 H2 内存库，用例之间零共享。
 * 这比"共用一张表、靠用例自己清理"更强 —— 后者会因为执行顺序不同而时红时绿。
 */
@DisplayName("语料落库仓储 · 离线（MyBatis-Plus + H2）")
class MybatisKnowledgeCorpusRepositoryTest {

    private MybatisKnowledgeCorpusRepository repository;

    @BeforeEach
    void setUp() {
        repository = openRepository(newMemUrl());
    }

    @AfterEach
    void tearDown() {
        if (repository != null) {
            repository.close();
        }
    }

    private static String newMemUrl() {
        // 每个用例一个独立库名，用例之间不共享状态（共享会让"顺序依赖"这种假绿溜进来）。
        // DB_CLOSE_DELAY=-1：库在最后一个连接关闭后仍然存活 —— 少了它，
        // Hikari 一还连接库就没了，症状是第二个操作报 "Table not found"。
        return "jdbc:h2:mem:corpus_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
    }

    private static MybatisKnowledgeCorpusRepository openRepository(String url) {
        return new MybatisKnowledgeCorpusRepository(
                new KnowledgeCorpusOptions(url, "sa", "", 2, true));
    }

    private static KnowledgeDoc doc(String id, String tenant, String title, String body) {
        return new KnowledgeDoc(id, tenant, title, body);
    }

    // ------------------------------------------------------------------

    @Nested
    @DisplayName("初始状态与建表")
    class Schema {

        @Test
        @DisplayName("构造即建好表：空库 count=0、loadAll 为空列表（不是 null）")
        void freshDatabaseIsUsable() {
            assertThat(repository.count()).isZero();
            assertThat(repository.loadAll()).isEmpty();
            assertThat(repository.findById("not-there")).isEmpty();
            assertThat(repository.describe()).contains("mybatis-plus").contains(KnowledgeDocEntity.TABLE);
        }

        @Test
        @DisplayName("建表的表名与 Mapper 映射的表名是同一个值（同一个来源，不可能不一致）")
        void tableNameHasASingleSource() {
            // 这一条是被一个真实缺陷逼出来的：早先表名是可配置的，于是出现了
            // "按配置名建表、按注解读写"。库里的表实实在在存在，查询却报
            // relation "hub_knowledge_doc" does not exist —— 根因完全指不出来。
            // 做法是把表名收敛成注解上的一个常量，DDL 与映射都从它读。
            // 这里的断言就是那个不变式的守卫：两边一旦分叉，测试先红。
            TableName annotation = KnowledgeDocEntity.class.getAnnotation(TableName.class);

            assertThat(annotation).isNotNull();
            assertThat(annotation.value()).isEqualTo(KnowledgeDocEntity.TABLE);
            assertThat(repository.describe()).endsWith("table=" + KnowledgeDocEntity.TABLE + ")");
        }
    }

    @Nested
    @DisplayName("空库引导（幂等性）")
    class Seeding {

        @Test
        @DisplayName("首次引导写入全部语料，第二次一篇都不写")
        void seedWritesOnceThenNoOps() {
            List<KnowledgeDoc> seed = SeedKnowledge.docs();

            int first = repository.seedIfEmpty(seed);
            int second = repository.seedIfEmpty(seed);

            assertThat(first).isEqualTo(seed.size());
            assertThat(second).isZero();
            assertThat(repository.count()).isEqualTo(seed.size());
        }

        @Test
        @DisplayName("库里已有一篇时也不引导 —— 否则重启会静默回滚管理员录入的语料")
        void seedIsSkippedWhenAnyRowExists() {
            repository.save(doc("manual-1", "tenant-a", "手工录入", "正文"));

            int seeded = repository.seedIfEmpty(SeedKnowledge.docs());

            assertThat(seeded).isZero();
            assertThat(repository.count()).isEqualTo(1);
            assertThat(repository.findById("manual-1")).isPresent();
        }

        @Test
        @DisplayName("引导语料里有超长字段时整批拒绝，不留半灌状态")
        void invalidSeedWritesNothing() {
            List<KnowledgeDoc> bad = List.of(
                    doc("ok-1", "tenant-a", "正常", "正文"),
                    doc("bad-1", "tenant-a", "x".repeat(513), "正文"));

            assertThatThrownBy(() -> repository.seedIfEmpty(bad))
                    .isInstanceOf(AgentException.class);
            assertThat(repository.count()).isZero();
        }
    }

    @Nested
    @DisplayName("写入：插入 / 覆盖 / 删除")
    class Writes {

        @Test
        @DisplayName("save 按 ID 幂等：同一 ID 写两次是覆盖，不是两行")
        void saveIsUpsert() {
            repository.save(doc("A-1", "tenant-a", "标题一", "正文一"));
            repository.save(doc("A-1", "tenant-a", "标题二", "正文二"));

            assertThat(repository.count()).isEqualTo(1);
            assertThat(repository.findById("A-1")).get()
                    .extracting(KnowledgeDoc::title).isEqualTo("标题二");
        }

        @Test
        @DisplayName("deleteById 如实返回是否删掉了行")
        void deleteReportsWhetherRowExisted() {
            repository.save(doc("A-1", "tenant-a", "标题", "正文"));

            assertThat(repository.deleteById("A-1")).isTrue();
            assertThat(repository.deleteById("A-1")).isFalse();
            assertThat(repository.deleteById("  ")).isFalse();
            assertThat(repository.count()).isZero();
        }

        @Test
        @DisplayName("中文、换行、制表符原样往返")
        void textRoundTrips() {
            String body = "第一行\n第二行\t带制表符 \"引号\" '单引号' \\反斜杠\nemdash —— 中文标点";
            repository.save(doc("A-中文-1", "tenant-a", "差旅报销制度", body));

            assertThat(repository.findById("A-中文-1")).get()
                    .extracting(KnowledgeDoc::body).isEqualTo(body);
        }
    }

    @Nested
    @DisplayName("读取顺序（接口约定：docId 升序）")
    class Ordering {

        @Test
        @DisplayName("loadAll 不依赖插入顺序与物理顺序，恒按 docId 升序")
        void loadAllIsOrderedById() {
            repository.save(doc("C-3", "tenant-a", "三", "x"));
            repository.save(doc("A-1", "tenant-a", "一", "x"));
            repository.save(doc("B-2", "tenant-b", "二", "x"));

            assertThat(repository.loadAll()).extracting(KnowledgeDoc::id)
                    .containsExactly("A-1", "B-2", "C-3");
        }
    }

    @Nested
    @DisplayName("写入前校验（列宽上限）")
    class Validation {

        @Test
        @DisplayName("docId 超长被拒，且报错里带上字段名与长度")
        void docIdTooLong() {
            assertThatThrownBy(() -> repository.save(
                    doc("d".repeat(129), "tenant-a", "标题", "正文")))
                    .isInstanceOf(AgentException.class)
                    .hasMessageContaining("docId");
        }

        @Test
        @DisplayName("tenantId 超长被拒")
        void tenantIdTooLong() {
            assertThatThrownBy(() -> repository.save(
                    doc("A-1", "t".repeat(65), "标题", "正文")))
                    .isInstanceOf(AgentException.class)
                    .hasMessageContaining("tenantId");
        }

        @Test
        @DisplayName("title 超长被拒；长度正好等于列宽时放行（边界不含糊）")
        void titleLengthBoundary() {
            repository.save(doc("A-ok", "tenant-a", "t".repeat(512), "正文"));
            assertThat(repository.findById("A-ok")).isPresent();

            assertThatThrownBy(() -> repository.save(
                    doc("A-bad", "tenant-a", "t".repeat(513), "正文")))
                    .isInstanceOf(AgentException.class)
                    .hasMessageContaining("title");
        }

        @Test
        @DisplayName("body 不设人为上限：TEXT 列没有宽度，编一个上限只会误拒长文档")
        void bodyHasNoArtificialLimit() {
            String longBody = "正文".repeat(60_000);
            repository.save(doc("A-long", "tenant-a", "长正文", longBody));

            assertThat(repository.findById("A-long")).get()
                    .extracting(KnowledgeDoc::body).isEqualTo(longBody);
        }
    }

    @Nested
    @DisplayName("自述信息不得泄漏口令")
    class Describe {

        @Test
        @DisplayName("连接串里的查询参数（可能含口令）被砍掉")
        void queryStringIsStripped() {
            String described = MybatisKnowledgeCorpusRepository.safeUrl(
                    "jdbc:postgresql://db:5432/hub?user=hub&password=secret");

            assertThat(described).isEqualTo("jdbc:postgresql://db:5432/hub");
            assertThat(described).doesNotContain("secret");
        }
    }
}
