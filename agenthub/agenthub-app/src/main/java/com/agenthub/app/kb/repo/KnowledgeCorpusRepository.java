package com.agenthub.app.kb.repo;

import com.agenthub.app.kb.KnowledgeDoc;

import java.util.List;
import java.util.Optional;

/**
 * 知识库语料的<b>真值源</b>（窄端口）。
 *
 * <h2>它与 {@code InMemoryKnowledgeCorpus} 的区别（最容易混淆的一点）</h2>
 * <ul>
 *   <li><b>本接口</b>：语料"存在哪、能不能改"。是<b>可写</b>的，方法带事务语义，
 *       单条文档是它的工作单位；</li>
 *   <li><b>{@code InMemoryKnowledgeCorpus}</b>：语料"怎么被检索"。
 *       是一条<b>只读</b>索引快照，倒排与 IDF 统计量的工作单位；
 *       它的字段构造后只读，因此天然线程安全。</li>
 * </ul>
 * 两者刻意不合并：把"可写"和"并发只读"揉进一个类，必然要给检索路径加锁，
 * 而检索是这个进程里调用最频繁的路径。
 *
 * <h2>两个实现，开关切换（开关切的是"存储"，不是"功能"）</h2>
 * <pre>
 *   agenthub.corpus.mybatis.enabled = false（默认）
 *       → InMemoryKnowledgeCorpusRepository：进程内，播种自内置演示语料，
 *         重启即回到初始状态。不需要任何中间件就能起进程、跑测试、跑评测集。
 *   agenthub.corpus.mybatis.enabled = true
 *       → MybatisKnowledgeCorpusRepository：MyBatis-Plus + 真 PostgreSQL，
 *         语料落库、重启仍在、多实例共享一份。
 * </pre>
 * 两种模式下<b>接口行为完全一致</b>（同样的校验、同样的排序口径、同样的租户语义），
 * 差别只在"重启后还在不在"。这是本工程其他存储开关（Redis / PGvector）一直沿用的口径。
 *
 * <h2>为什么所有实现都必须给出确定性顺序</h2>
 * {@link #loadAll()} 的返回顺序会决定索引的构建顺序，进而决定同分文档的先后。
 * 如果实现各按各的顺序返回，"同一个问题在任何机器上结果都一样"这条承诺就守不住 ——
 * 而这类漂移只会在跨机器比对时暴露，本地复现不了。所以顺序由接口约定：
 * <b>按 {@code docId} 升序</b>，与 {@code RrfFusion} 与 {@code LexicalRerank} 的同分裁决口径一致。
 */
public interface KnowledgeCorpusRepository extends AutoCloseable {

    /** 全量读取，按 {@code docId} 升序。语料为空的实现返回空列表，不返回 {@code null}。 */
    List<KnowledgeDoc> loadAll();

    /** 按 ID 取一篇。不存在返回空。 */
    Optional<KnowledgeDoc> findById(String docId);

    /** 文档总数。诊断用（也让"取不到行数"的实现有机会如实报错，而不是返回 0）。 */
    int count();

    /** 写入或覆盖一篇文档（按 ID 幂等：同一 ID 写两次的结果与写一次相同）。 */
    void save(KnowledgeDoc doc);

    /** 按 ID 删除。返回是否真的删掉了一行。 */
    boolean deleteById(String docId);

    /**
     * 空库引导：仓储里一篇文档都没有时才灌入给定语料。
     *
     * @return 本次真正写入的篇数；仓储非空时返回 0
     */
    int seedIfEmpty(List<KnowledgeDoc> docs);

    /** 本实现的自述（含存储位置），用于启动日志与诊断端点。不得包含口令。 */
    String describe();

    /** 释放资源。进程内实现无需释放，因此给了默认空实现。 */
    @Override
    default void close() {
    }
}
