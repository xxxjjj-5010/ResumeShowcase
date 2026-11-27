package com.agenthub.app.kb;

import com.agenthub.app.ai.HashEmbeddingModel;
import com.agenthub.app.kb.repo.KnowledgeCorpusRepository;
import com.agenthub.core.rag.EmbeddingModel;
import com.agenthub.core.rag.HybridRetriever;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 当前生效的检索索引，支持<b>整体重建</b>。
 *
 * <h2>它解决的问题：语料更新的语义是"换索引"，不是"改索引"</h2>
 * {@link InMemoryKnowledgeCorpus} 是不可变快照：倒排、向量、DF 统计都在构造期算好，
 * 这样检索路径没有任何共享可变状态。代价是"加一篇文档"没法原地完成 ——
 * 必须重新算一遍全部统计量再换出去。本类就是这个"重新算 + 换"的动作的<b>唯一落点</b>。
 *
 * <p>换用的是 {@link AtomicReference#set}（先算完再整体换出），
 * 不是"清空再重建"。这一条很关键：检索请求可能正并发地在旧索引上跑，
 * 中途清空会让它读到"半张索引"，症状是随机的 {@code total=0} 与
 * {@code NullPointerException}，且只在有并发时出现。整体换出则任何一次检索
 * 要么全看旧的、要么全看新的，不存在中间态。
 *
 * <h2>为什么重建要重新读仓储，而不是"把新文档塞进旧索引"</h2>
 * 因为决定打分的量（DF、租户文档数、IDF 归一化的分母）都是<b>全局统计量</b>：
 * 加一篇文档会改变所有包含同一词条的文档的分数。
 * 只把新文档塞进去、不重算统计量，会得到一个"新文档按旧分布打分"的索引 ——
 * 结果不报错，但排序质量悄悄和真实分布脱钩。
 *
 * <h2>与仓储的分工</h2>
 * <b>仓储是真值源，索引是它的只读投影。</b>
 * 写操作只碰仓储（落库），随后调 {@link #reload()} 把投影刷新；
 * 检索永远只读索引，一次数据库都不碰 —— 这样"每次提问都查库"这个隐患不会出现。
 */
public final class KnowledgeCorpusIndex implements KnowledgeCorpusView {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeCorpusIndex.class);

    /** 语料的真值源。 */
    private final KnowledgeCorpusRepository repository;

    /**
     * 向量化模型。重建索引时传给 {@link InMemoryKnowledgeCorpus}。
     *
     * <p>它必须在<b>重建的那一刻</b>被读到，而不是在索引内部各自取默认值 ——
     * 否则"换模型"会变成"索引里一半文档用旧模型、一半用新模型"，
     * 而两批向量不可比，向量路召回直接退化成噪声。
     */
    private final EmbeddingModel embeddingModel;

    /** 当前生效的索引。整体换出，见类注释。 */
    private final AtomicReference<InMemoryKnowledgeCorpus> current = new AtomicReference<>();

    /** 重建次数。排障时用来判断"检索看到的是第几版语料"。 */
    private final AtomicLong version = new AtomicLong();

    /**
     * 构造即完成首次重建。
     *
     * <p>不做"懒加载"：懒加载会把第一次重建的开销推给第一个提问的用户，
     * 而那时正是最不该出错的时刻（首问失败会被归因成"平台不稳"）。
     * 放在启动期还有个好处 —— 语料有问题（比如库是空的）会<b>启动即失败</b>，
     * 而不是等某个用户踩上。
     */
    public KnowledgeCorpusIndex(KnowledgeCorpusRepository repository) {
        this(repository, HashEmbeddingModel.INSTANCE);
    }

    /**
     * 完整构造。
     *
     * @param embeddingModel 向量化模型，见字段注释：它决定索引里所有向量的"空间"，
     *                       必须是当前生效的那一个
     */
    public KnowledgeCorpusIndex(KnowledgeCorpusRepository repository, EmbeddingModel embeddingModel) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.embeddingModel = Objects.requireNonNull(embeddingModel, "embeddingModel must not be null");
        reload();
    }

    /**
     * 从仓储整体重读并重建索引。
     *
     * @return 重建后的文档数
     * @throws IllegalStateException 仓储里一篇文档都没有（索引不接受空语料，见
     *                               {@link InMemoryKnowledgeCorpus} 的构造校验）
     */
    public int reload() {
        List<KnowledgeDoc> docs = repository.loadAll();
        if (docs.isEmpty()) {
            throw new IllegalStateException(
                    "知识库仓储里没有任何文档，拒绝构建空索引（语料为空时检索语义不成立）。"
                            + "请先灌入语料，或关闭落库开关以使用内置演示语料。来源: " + repository.describe());
        }
        InMemoryKnowledgeCorpus rebuilt = new InMemoryKnowledgeCorpus(docs, embeddingModel);
        current.set(rebuilt);
        long v = version.incrementAndGet();
        log.info("知识库索引已重建: version={} documents={} 向量模型={} 来源={}",
                v, rebuilt.size(), embeddingModel.modelId(), repository.describe());
        return rebuilt.size();
    }

    /** 当前索引版本号（初始为 1，每次 {@link #reload()} 加一）。 */
    public long version() {
        return version.get();
    }

    /** 语料来源的自述，用于诊断与日志。 */
    public String sourceDescription() {
        return repository.describe();
    }

    /** 当前生效的索引。只读用法，调用方不得缓存它。 */
    public InMemoryKnowledgeCorpus current() {
        return current.get();
    }

    // ------------------------------------------------------------------
    // KnowledgeCorpusView：每次调用都重新取当前快照，绝不缓存
    // ------------------------------------------------------------------

    @Override
    public Optional<KnowledgeDoc> byId(String docId) {
        return current.get().byId(docId);
    }

    @Override
    public int size() {
        return current.get().size();
    }

    @Override
    public List<HybridRetriever.ScoredDoc> vectorSearch(String tenantId, String query, int topN) {
        return current.get().vectorSearch(tenantId, query, topN);
    }

    @Override
    public List<HybridRetriever.ScoredDoc> keywordSearch(String tenantId, String query, int topN) {
        return current.get().keywordSearch(tenantId, query, topN);
    }

    @Override
    public double lexicalEvidence(String tenantId, String query, String docId) {
        return current.get().lexicalEvidence(tenantId, query, docId);
    }
}
