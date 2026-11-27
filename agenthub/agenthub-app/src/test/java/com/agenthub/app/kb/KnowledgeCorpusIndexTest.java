package com.agenthub.app.kb;

import com.agenthub.app.kb.repo.InMemoryKnowledgeCorpusRepository;
import com.agenthub.app.kb.repo.KnowledgeCorpusRepository;
import com.agenthub.core.rag.HybridRetriever;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 语料索引的"整体重建"语义。
 *
 * <h2>这个类在守什么</h2>
 * 语料落库之后，"库里改了、检索看不见"是最可能的失效方式 —— 它<b>不报任何错</b>，
 * 只表现为"新录入的制度问不出来"。原因往往是某个消费方持有了旧索引快照。
 * 所以这里不只验"重建后索引里有新文档"，还验<b>同一个视图对象</b>
 * 在重建之后能看到变化：那才是消费方（两个检索端口、精排、kb 工具）
 * 实际使用的形态 —— 它们持有的就是这一个视图对象。
 *
 * <h2>为什么每一条断言都同时看"向量路"和"关键词路"</h2>
 * 两路是分别从语料构建的（向量在构造期算、倒排也在构造期算）。
 * 只验一路的话，"重建时只换了向量、忘了倒排"这种半更新会漏过去，
 * 而它的表现是"语义能搜到、精确词搜不到"，排查时几乎不会往"半更新"上想。
 */
@DisplayName("语料索引：整体重建")
class KnowledgeCorpusIndexTest {

    private KnowledgeCorpusRepository repository;
    private KnowledgeCorpusIndex index;

    @BeforeEach
    void setUp() {
        repository = new InMemoryKnowledgeCorpusRepository(SeedKnowledge.docs());
        index = new KnowledgeCorpusIndex(repository);
    }

    private static List<String> ids(List<HybridRetriever.ScoredDoc> docs) {
        return docs.stream().map(HybridRetriever.ScoredDoc::docId).toList();
    }

    @Test
    @DisplayName("构造即建好索引：size 与仓储一致，version 从 1 起")
    void buildsOnConstruction() {
        assertThat(index.size()).isEqualTo(SeedKnowledge.docs().size());
        assertThat(index.version()).isEqualTo(1);
        assertThat(index.sourceDescription()).contains("in-memory");
        assertThat(index.byId("A-EXPENSE-01")).isPresent();
    }

    @Test
    @DisplayName("空仓储拒绝构建：语料为空时检索语义不成立，应当启动期就报错")
    void emptyRepositoryIsRejected() {
        KnowledgeCorpusRepository empty = new InMemoryKnowledgeCorpusRepository(null);

        assertThatThrownBy(() -> new KnowledgeCorpusIndex(empty))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("没有任何文档");
    }

    @Nested
    @DisplayName("写入后重建：同一个视图对象立刻看到变化")
    class Reload {

        @Test
        @DisplayName("新增语料后，向量路与关键词路都能召回它")
        void newDocBecomesSearchable() {
            String docId = "A-NEW-99";
            String query = "夜班津贴标准";
            // 重建前：两路都找不到（先证"确实找不到"，再加文档 —— 否则无法排除"本来就能搜到"）
            assertThat(ids(index.vectorSearch("tenant-a", query, 10))).doesNotContain(docId);
            assertThat(ids(index.keywordSearch("tenant-a", query, 10))).doesNotContain(docId);

            repository.save(new KnowledgeDoc(docId, "tenant-a", "夜班津贴标准",
                    "夜班津贴按小时计发，每小时补贴 40 元，上限每晚 200 元。"));
            index.reload();

            assertThat(index.version()).isEqualTo(2);
            assertThat(index.size()).isEqualTo(SeedKnowledge.docs().size() + 1);
            assertThat(ids(index.vectorSearch("tenant-a", query, 10))).contains(docId);
            assertThat(ids(index.keywordSearch("tenant-a", query, 10))).contains(docId);
            assertThat(index.byId(docId)).isPresent();
        }

        @Test
        @DisplayName("删除语料后两路都召不回它；byId 也变空")
        void deletedDocDisappears() {
            String docId = "A-EXPENSE-01";
            assertThat(ids(index.keywordSearch("tenant-a", "住宿费 600", 10))).contains(docId);

            repository.deleteById(docId);
            index.reload();

            assertThat(ids(index.keywordSearch("tenant-a", "住宿费 600", 10))).doesNotContain(docId);
            assertThat(ids(index.vectorSearch("tenant-a", "住宿费 600", 10))).doesNotContain(docId);
            assertThat(index.byId(docId)).isEmpty();
            assertThat(index.size()).isEqualTo(SeedKnowledge.docs().size() - 1);
        }

        @Test
        @DisplayName("重建会重算全局统计量，而不是只把新文档追加进倒排")
        void rebuildRecomputesStatistics() {
            // 证据分是"文档独有词当量"：分子是命中词的 IDF 之和、分母是"只出现在一篇文档里的词"
            // 的 IDF —— 两者都依赖租户文档数。因此租户新增一篇文档后，
            // <b>既有文档的同一查询、同一文档</b>的分数也必须变化。
            // 若实现是"把新文档塞进旧倒排、不重算统计"，这个数字会一动不动。
            double before = index.lexicalEvidence("tenant-a", "住宿费上限 600 元", "A-EXPENSE-01");

            repository.save(new KnowledgeDoc("A-NEW-01", "tenant-a", "住宿费标准补充",
                    "住宿费上限调整说明：一线城市维持 600 元每晚，其他城市 400 元每晚。"));
            index.reload();

            double after = index.lexicalEvidence("tenant-a", "住宿费上限 600 元", "A-EXPENSE-01");
            assertThat(before).isGreaterThan(0d);
            assertThat(after).isNotEqualTo(before);
            // 新增的文档自身也要能被打分（否则"重算"可能只是把统计量算错了）
            assertThat(index.lexicalEvidence("tenant-a", "住宿费上限 600 元", "A-NEW-01")).isGreaterThan(0d);
        }

        @Test
        @DisplayName("重建是整体换出：换的过程中读到的要么全是旧版、要么全是新版，没有中间态")
        void reloadSwapsAtomically() {
            // 并发读 + 反复重建。若实现是"先清空再重建"，读线程一定会在某个瞬间看到 size=0
            // 或半张索引（表现为随机的空结果）—— 那正是这个断言要抓的东西。
            // 注意：断言跑在子线程里，必须把异常手工传出来，否则它只会让子线程静默死掉、
            // 测试照绿 —— 这类"永远通过的并发测试"比没有更糟。
            int expectedSize = index.size();
            AtomicReference<Throwable> readerFailure = new AtomicReference<>();
            Thread reader = new Thread(() -> {
                long deadline = System.currentTimeMillis() + 300;
                try {
                    while (System.currentTimeMillis() < deadline) {
                        int size = index.size();
                        if (size != expectedSize) {
                            throw new AssertionError("重建期间读到了非完整版本: size=" + size);
                        }
                        if (index.vectorSearch("tenant-a", "报销", 5) == null) {
                            throw new AssertionError("重建期间向量路返回了 null");
                        }
                    }
                } catch (Throwable t) {
                    readerFailure.set(t);
                }
            });
            reader.start();
            for (int i = 0; i < 20; i++) {
                index.reload();
            }
            try {
                reader.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }

            assertThat(readerFailure.get()).isNull();
            assertThat(index.version()).isEqualTo(21);
            assertThat(index.size()).isEqualTo(expectedSize);
        }
    }
}
