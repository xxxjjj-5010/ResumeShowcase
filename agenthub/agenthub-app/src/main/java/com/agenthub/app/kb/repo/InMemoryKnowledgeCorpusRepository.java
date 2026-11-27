package com.agenthub.app.kb.repo;

import com.agenthub.app.kb.KnowledgeDoc;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 进程内语料仓储（默认实现）。
 *
 * <p>存在的理由是那条贯穿全工程的硬约束：<b>没有中间件也要能起进程、跑测试、跑评测集</b>。
 * 所以默认路径不能让"语料"依赖数据库。
 *
 * <h2>它必须自己把话说清楚</h2>
 * 这个实现与落库实现在接口行为上是等价的，唯一的差别是"重启后数据还在不在" ——
 * 而恰好是这一点，在界面上、在日志里、在返回值里<b>都看不出来</b>。
 * 所以启动时打一条 WARN 明确说明，诊断端点也把来源如实报出去：
 * 一个"以为落了库、其实在内存里"的误解，会在生产上以"每次重启知识库回到出厂状态"
 * 的形式出现，而那时排查方向通常是错的（会去查数据库连接）。
 *
 * <h2>线程安全</h2>
 * 用 {@link ConcurrentHashMap} 而不是 {@code HashMap} + 锁：写操作是低频的管理动作，
 * 读操作（{@link #loadAll()}）会被索引重建调用，两者并发完全可能。
 * {@code ConcurrentHashMap} 让读无需加锁，写也不会阻塞读。
 */
public final class InMemoryKnowledgeCorpusRepository implements KnowledgeCorpusRepository {

    private static final Logger log = LoggerFactory.getLogger(InMemoryKnowledgeCorpusRepository.class);

    private final Map<String, KnowledgeDoc> docs = new ConcurrentHashMap<>();

    /**
     * @param seed 初始语料，可为 {@code null}（表示空库，稍后由 {@link #seedIfEmpty} 或写接口填充）
     */
    public InMemoryKnowledgeCorpusRepository(List<KnowledgeDoc> seed) {
        if (seed != null) {
            for (KnowledgeDoc doc : seed) {
                docs.put(doc.id(), doc);
            }
        }
        log.warn("知识库语料使用【进程内仓储】，共 {} 篇：重启即回到初始状态，多实例之间不共享。"
                        + "需要持久化请打开 agenthub.corpus.mybatis.enabled",
                docs.size());
    }

    @Override
    public List<KnowledgeDoc> loadAll() {
        List<KnowledgeDoc> out = new ArrayList<>(docs.values());
        // 顺序由接口约定（docId 升序），见 KnowledgeCorpusRepository 类注释
        out.sort(Comparator.comparing(KnowledgeDoc::id));
        return List.copyOf(out);
    }

    @Override
    public Optional<KnowledgeDoc> findById(String docId) {
        return Optional.ofNullable(docId == null ? null : docs.get(docId));
    }

    @Override
    public int count() {
        return docs.size();
    }

    @Override
    public void save(KnowledgeDoc doc) {
        docs.put(doc.id(), doc);
    }

    @Override
    public boolean deleteById(String docId) {
        return docId != null && docs.remove(docId) != null;
    }

    @Override
    public int seedIfEmpty(List<KnowledgeDoc> seed) {
        if (seed == null || seed.isEmpty() || !docs.isEmpty()) {
            return 0;
        }
        for (KnowledgeDoc doc : seed) {
            docs.put(doc.id(), doc);
        }
        return seed.size();
    }

    @Override
    public String describe() {
        return "in-memory（进程内 " + docs.size() + " 篇，重启丢失）";
    }
}
