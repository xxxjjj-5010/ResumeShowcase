package com.agenthub.app.kb.repo;

import com.agenthub.app.kb.KnowledgeDoc;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 进程内语料仓储（默认实现）。
 *
 * <p>它要与落库实现在<b>接口行为上等价</b>：同样的排序口径、同样的幂等语义、
 * 同样的删除返回值。所以这里的断言刻意与
 * {@code MybatisKnowledgeCorpusRepositoryTest} 一一对应 ——
 * 两边跑同一套语义，开关切换才不会改变任何可观测行为。
 *
 * <p>唯一"允许不同"的是持久性：进程内实现重启即回到初始状态。
 * 这一点没法用单测证（它是个否定命题），所以它被写成启动 WARN 与
 * {@link KnowledgeCorpusRepository#describe()} 的一部分，由诊断端点如实报出去。
 */
@DisplayName("进程内语料仓储")
class InMemoryKnowledgeCorpusRepositoryTest {

    private static KnowledgeDoc doc(String id, String tenant, String title) {
        return new KnowledgeDoc(id, tenant, title, title + " 的正文");
    }

    @Test
    @DisplayName("播种后 count / loadAll（升序）/ findById 都对")
    void seededState() {
        KnowledgeCorpusRepository repository = new InMemoryKnowledgeCorpusRepository(
                List.of(doc("B-2", "tenant-b", "乙"), doc("A-1", "tenant-a", "甲")));

        assertThat(repository.count()).isEqualTo(2);
        assertThat(repository.loadAll()).extracting(KnowledgeDoc::id).containsExactly("A-1", "B-2");
        assertThat(repository.findById("A-1")).get()
                .extracting(KnowledgeDoc::tenantId).isEqualTo("tenant-a");
        assertThat(repository.findById("missing")).isEmpty();
        assertThat(repository.findById(null)).isEmpty();
        assertThat(repository.describe()).contains("in-memory");
    }

    @Test
    @DisplayName("空库（seed=null）是合法状态：count=0、loadAll 空、不抛")
    void emptyIsAllowed() {
        KnowledgeCorpusRepository repository = new InMemoryKnowledgeCorpusRepository(null);

        assertThat(repository.count()).isZero();
        assertThat(repository.loadAll()).isEmpty();
    }

    @Nested
    @DisplayName("写路径与落库实现同语义")
    class Writes {

        @Test
        @DisplayName("save 是覆盖（不是追加）；delete 如实返回是否删掉")
        void saveAndDelete() {
            KnowledgeCorpusRepository repository = new InMemoryKnowledgeCorpusRepository(null);

            repository.save(doc("A-1", "tenant-a", "标题一"));
            repository.save(doc("A-1", "tenant-a", "标题二"));

            assertThat(repository.count()).isEqualTo(1);
            assertThat(repository.findById("A-1")).get()
                    .extracting(KnowledgeDoc::title).isEqualTo("标题二");

            assertThat(repository.deleteById("A-1")).isTrue();
            assertThat(repository.deleteById("A-1")).isFalse();
            assertThat(repository.count()).isZero();
        }

        @Test
        @DisplayName("seedIfEmpty：空库写入、非空库不动")
        void seedIfEmpty() {
            KnowledgeCorpusRepository repository = new InMemoryKnowledgeCorpusRepository(null);
            List<KnowledgeDoc> seed = List.of(doc("A-1", "tenant-a", "甲"), doc("A-2", "tenant-a", "乙"));

            assertThat(repository.seedIfEmpty(seed)).isEqualTo(2);
            assertThat(repository.seedIfEmpty(seed)).isZero();

            repository.deleteById("A-1");
            // 库里还剩一篇 -> 仍然不引导（判据是"空不空"，不是"齐不齐"）
            assertThat(repository.seedIfEmpty(seed)).isZero();
            assertThat(repository.count()).isEqualTo(1);
        }
    }
}
