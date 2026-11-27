package com.agenthub.app.kb;

import com.agenthub.app.ai.HashEmbeddingModel;
import com.agenthub.core.rag.EmbeddingModel;
import com.agenthub.core.rag.HybridRetriever;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 进程内的知识库语料 + 两路召回实现。
 *
 * <h2>它在架构里的位置</h2>
 * 这是 {@code HybridRetriever} 那两个检索端口的<b>本地实现</b>，
 * 对应到生产环境就是「PGvector 的 HNSW 查询」和「PostgreSQL 的全文检索查询」。
 * 把它做成内存实现有两个好处：
 * <ol>
 *   <li>整个工程不装数据库就能端到端跑起来，接口层、SSE、ReAct 循环都能真实验证；</li>
 *   <li>两路召回的<b>行为差异</b>能在单测里被精确构造（见下面 keyword 的 IDF 加权），
 *       而不用去猜真实数据库的排序细节。</li>
 * </ol>
 *
 * <h2>为什么两路要做出真实差异</h2>
 * 如果关键词路只是"向量路的另一种写法"，那 RRF 融合就退化成了自己跟自己融合 ——
 * 分数翻倍但排序不变，整个混合检索的设计就白做了。所以这里两路刻意用不同的打分口径：
 * <ul>
 *   <li><b>向量路</b>：哈希向量的余弦相似度，本质是词面重叠的<b>平滑</b>版本，
 *       对"多个常见词一起出现"的文档给高分。</li>
 *   <li><b>关键词路</b>：IDF 加权的精确命中（mini-BM25），
 *       罕见词命中一次就能把分数顶起来 —— 这正是"查编号 / 查代号"场景需要的。</li>
 * </ul>
 * 于是同一批文档在两路里会给出不同的名次，RRF 才有东西可融合。
 *
 * <h2>一个必须知道的限制：向量路不能用来判"无关"</h2>
 * 哈希向量只有 256 维，不同 token 会碰撞到同一维，所以<b>两个毫无词面交集的文本也可能有
 * 微小的正余弦</b>，"无关查询"在这条路上不等于"空结果"。能保证的只是"分数远低于真实提问"。
 * 这不是可以靠调参绕过的实现瑕疵，而是"用词面哈希冒充语义向量"的固有代价 ——
 * 换成真 embedding 模型后这一条才成立。写成注释是因为下一个人很自然会写出
 * "无关查询应该返回空"这种看着很对的断言，然后被它绊住。
 *
 * <p>全部字段构造后只读，因此本类天然线程安全；语料变更的语义是"换一个新实例"，
 * 而不是原地改写。这个"换"的动作有唯一的落点 —— {@link KnowledgeCorpusIndex}：
 * 它持有当前实例并支持整体重建，消费方（两个检索端口、{@link LexicalRerank}、
 * {@link KbSearchTool}）都只持有 {@link KnowledgeCorpusView} 接口而不是本类的实例，
 * 于是重建之后不可能有人还在读旧快照。
 */
public class InMemoryKnowledgeCorpus implements KnowledgeCorpusView {

    private final List<KnowledgeDoc> docs;
    private final Map<String, KnowledgeDoc> byId;
    private final Map<String, float[]> vectors;
    /** 每个词出现在多少个文档里，用于算 IDF。 */
    private final Map<String, Integer> documentFrequency;
    /** 每个文档的内容词条集合（二元组 + latin），用于算词面证据。 */
    private final Map<String, Set<String>> contentIndex;
    /**
     * 租户内的文档频率与文档数，用于算词面证据的 IDF。
     *
     * <p><b>刻意不做成全局统计</b>：全局 DF 会让"别家租户文档里出现过这个词"
     * 影响本租户的打分。它不会泄漏原文，但确实是一种跨租户的信息渗漏 ——
     * 足够让攻击者用"分数变化"探测某个词是否出现在别的租户语料里。
     * 隔离的判定输入必须来自本租户自己的数据，这一条没有例外。
     */
    private final Map<String, Map<String, Integer>> tenantDf;
    private final Map<String, Integer> tenantDocCount;

    /**
     * 向量化模型。只影响<b>向量路</b>。
     *
     * <p>刻意不动分词：{@code HashEmbedding.tokens} 是词面检索（关键词路、词面证据）
     * 的基础，它是一套词法规则而不是模型输出。把它一起换掉会让
     * "换模型后召回率变了"无法归因到具体哪一路 —— 而恰当地归因正是这类改动的前提。
     */
    private final EmbeddingModel embeddingModel;

    public InMemoryKnowledgeCorpus(List<KnowledgeDoc> docs) {
        this(docs, HashEmbeddingModel.INSTANCE);
    }

    public InMemoryKnowledgeCorpus(List<KnowledgeDoc> docs, EmbeddingModel embeddingModel) {
        if (docs == null || docs.isEmpty()) {
            throw new IllegalArgumentException("语料不能为空");
        }
        if (embeddingModel == null) {
            throw new IllegalArgumentException("embeddingModel 不能为 null");
        }
        this.embeddingModel = embeddingModel;
        this.docs = List.copyOf(docs);

        Map<String, KnowledgeDoc> idIndex = new HashMap<>();
        Map<String, float[]> vectorIndex = new HashMap<>();
        Map<String, Integer> df = new HashMap<>();
        Map<String, Set<String>> content = new HashMap<>();
        Map<String, Map<String, Integer>> perTenantDf = new HashMap<>();
        Map<String, Integer> perTenantCount = new HashMap<>();
        for (KnowledgeDoc doc : this.docs) {
            if (idIndex.put(doc.id(), doc) != null) {
                throw new IllegalArgumentException("文档 ID 重复: " + doc.id());
            }
            vectorIndex.put(doc.id(), embeddingModel.embed(doc.embedText()));
            for (String token : new HashSet<>(HashEmbedding.tokens(doc.embedText()))) {
                df.merge(token, 1, Integer::sum);
            }
            Set<String> docContent = Set.copyOf(contentTokens(doc.embedText()));
            content.put(doc.id(), docContent);
            Map<String, Integer> tenant = perTenantDf.computeIfAbsent(doc.tenantId(), k -> new HashMap<>());
            for (String token : docContent) {
                tenant.merge(token, 1, Integer::sum);
            }
            perTenantCount.merge(doc.tenantId(), 1, Integer::sum);
        }
        this.byId = Map.copyOf(idIndex);
        this.vectors = Map.copyOf(vectorIndex);
        this.documentFrequency = Map.copyOf(df);
        this.contentIndex = Map.copyOf(content);
        this.tenantDf = Map.copyOf(perTenantDf);
        this.tenantDocCount = Map.copyOf(perTenantCount);
    }

    public Optional<KnowledgeDoc> byId(String docId) {
        return Optional.ofNullable(byId.get(docId));
    }

    public int size() {
        return docs.size();
    }

    // ------------------------------------------------------------------
    // 两路召回
    // ------------------------------------------------------------------

    /**
     * 向量路召回。租户条件在<b>遍历时就判掉</b>，不是取回后过滤。
     *
     * <p>这行 {@code continue} 是整个多租户隔离的地基：如果改成"先取 topN 再过滤"，
     * 别人的数据不仅进了进程内存，还会占掉本租户的名额 —— 隔离和召回率一起崩。
     */
    public List<HybridRetriever.ScoredDoc> vectorSearch(String tenantId, String query, int topN) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        float[] queryVector = embeddingModel.embed(query);
        List<HybridRetriever.ScoredDoc> hits = new ArrayList<>();
        for (KnowledgeDoc doc : docs) {
            if (!doc.tenantId().equals(tenantId)) {
                continue;
            }
            double score = EmbeddingModel.cosine(queryVector, vectors.get(doc.id()));
            if (score > 0d) {
                hits.add(new HybridRetriever.ScoredDoc(doc.id(), score));
            }
        }
        hits.sort(Comparator.comparingDouble(HybridRetriever.ScoredDoc::score).reversed()
                .thenComparing(HybridRetriever.ScoredDoc::docId));
        return truncate(hits, topN);
    }

    /**
     * 关键词路召回：IDF 加权的精确命中。
     *
     * <p>只用命中词的 IDF 之和，不做长度归一化 —— 演示语料里文档长度接近，
     * 长度归一化带来的收益小于它引入的"长文档被系统性压低"的偏差。
     * 换成真实语料时必须补上归一化与词频饱和，这也是它不能直接上生产的原因之一。
     */
    public List<HybridRetriever.ScoredDoc> keywordSearch(String tenantId, String query, int topN) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        Set<String> queryTokens = new HashSet<>(HashEmbedding.tokens(query));
        if (queryTokens.isEmpty()) {
            return List.of();
        }
        int total = docs.size();

        List<HybridRetriever.ScoredDoc> hits = new ArrayList<>();
        for (KnowledgeDoc doc : docs) {
            if (!doc.tenantId().equals(tenantId)) {
                continue;
            }
            Set<String> docTokens = new HashSet<>(HashEmbedding.tokens(doc.embedText()));
            double score = 0d;
            for (String token : queryTokens) {
                if (!docTokens.contains(token)) {
                    continue;
                }
                int df = documentFrequency.getOrDefault(token, 1);
                score += Math.log(1d + (double) total / (1d + df));
            }
            if (score > 0d) {
                hits.add(new HybridRetriever.ScoredDoc(doc.id(), score));
            }
        }
        hits.sort(Comparator.comparingDouble(HybridRetriever.ScoredDoc::score).reversed()
                .thenComparing(HybridRetriever.ScoredDoc::docId));
        return truncate(hits, topN);
    }

    private static List<HybridRetriever.ScoredDoc> truncate(List<HybridRetriever.ScoredDoc> hits, int topN) {
        if (topN > 0 && hits.size() > topN) {
            return List.copyOf(hits.subList(0, topN));
        }
        return List.copyOf(hits);
    }

    // ------------------------------------------------------------------
    // 词面证据：离线替身下唯一能判"相关 / 无关"的信号
    // ------------------------------------------------------------------

    /**
     * 内容词条：中文相邻二元组 + 拉丁字母数字连续段，<b>单字被丢弃</b>。
     *
     * <h2>为什么必须丢掉单字</h2>
     * 这不是优化，是修一个被实测出来的缺陷。中文里单个汉字绝大多数是虚词
     * （的 / 是 / 有 / 多 / 怎 / 么 / 一 / 只 …），而演示语料的标题里也有"制度""规范"这类词，
     * 于是把单字计入命中后，<b>任何</b>中文提问都会命中一大片文档。
     *
     * <p>实测（55 条样本，见 {@code eval-report}）：按"单字 + 二元组"的老口径，
     * 30 条与语料无关的问题（今天天气怎么样 / 推荐几部科幻电影 …）<b>全部</b>被判为有命中，
     * 30/30 —— 判"无关"的能力被稀释到零，"知识库外拒答"这条能力因此形同不存在。
     * 换成只认二元组与 latin 之后，同一批样本上无关问题被正确判空，相关问题的召回不受影响。
     *
     * <p>真实系统里对应的是中文分词器（IK / jieba）：它们输出的也是"词"而不是"字"。
     * 这里用二元组替代分词器，是为了不引入第三方依赖 —— 取舍与 {@link HashEmbedding} 一致。
     */
    public static List<String> contentTokens(String text) {
        List<String> out = new ArrayList<>();
        for (String token : HashEmbedding.tokens(text)) {
            if (token.length() == 1 && isCjk(token.charAt(0))) {
                continue;
            }
            out.add(token);
        }
        return out;
    }

    /**
     * 某文档对某查询的<b>词面证据分</b>：命中词条的 IDF 之和，再折算成"文档独有词当量"。
     *
     * <p>它回答的问题是"这条文档里到底有没有问题问的东西"，而不是"它和问题有多像" ——
     * 后者在这套哈希向量上做不到（见类注释：哈希向量对无关文本也可能给正余弦，
     * 实测相关 / 无关两类问题的余弦区间完全重叠，不存在可用阈值）。
     *
     * <h2>为什么必须归一化，而不是直接用 IDF 之和</h2>
     * IDF 的绝对值随语料规模变化，直接拿它当阈值会得到一个"只在某个租户上成立"的常数。
     * 这不是理论担忧：本工程的演示语料里 tenant-a 有 11 篇、tenant-b 只有 2 篇，
     * tenant-b 里任何词条的 IDF 上限只有 {@code log(1+2/2)=0.69}，
     * 而按 tenant-a 标定出来的绝对阈值是 1.5 —— <b>tenant-b 的每一个提问都会因此被误拒</b>，
     * 且表现为"小租户用不了"，与检索质量毫无关系。
     *
     * <p>所以这里除以 {@code unit = log(1 + N/2)}，也就是"只出现在一篇文档里的词条"的 IDF。
     * 结果的物理含义是：<b>这次命中折合为几个"文档独有词"</b>。它不随语料规模漂移，
     * 在 2 篇和 11 篇的租户上都能用同一个阈值。
     *
     * <p>实测（27 条评测用例）：应作答最低 1.74 当量，应拒答最高 1.00 当量，
     * 阈值取 1.4 时两侧余量都超过 20%。
     *
     * @param tenantId 租户；文档不属于该租户时直接返回 0（隔离判定不依赖调用方自觉）
     * @param docId    候选文档 ID，不存在返回 0
     * @return 文档独有词当量；无任何词条命中时为 0
     */
    public double lexicalEvidence(String tenantId, String query, String docId) {
        if (tenantId == null || tenantId.isBlank() || query == null || query.isBlank()) {
            return 0d;
        }
        KnowledgeDoc doc = byId.get(docId);
        if (doc == null || !doc.tenantId().equals(tenantId)) {
            return 0d;
        }
        Set<String> queryTokens = new HashSet<>(contentTokens(query));
        if (queryTokens.isEmpty()) {
            return 0d;
        }
        Set<String> docTokens = contentIndex.getOrDefault(docId, Set.of());
        Map<String, Integer> df = tenantDf.getOrDefault(tenantId, Map.of());
        int total = tenantDocCount.getOrDefault(tenantId, 0);
        if (total == 0) {
            return 0d;
        }
        double matched = 0d;
        for (String token : queryTokens) {
            if (!docTokens.contains(token)) {
                continue;
            }
            matched += Math.log(1d + (double) total / (1d + df.getOrDefault(token, 1)));
        }
        if (matched <= 0d) {
            return 0d;
        }
        double unit = Math.log(1d + (double) total / 2d);
        return matched / unit;
    }

    private static boolean isCjk(char c) {
        return (c >= 0x4E00 && c <= 0x9FFF)
                || (c >= 0x3400 && c <= 0x4DBF)
                || (c >= 0xF900 && c <= 0xFAFF);
    }
}
