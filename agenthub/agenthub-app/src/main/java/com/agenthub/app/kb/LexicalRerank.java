package com.agenthub.app.kb;

import com.agenthub.core.rag.HybridRetriever;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 精排端口的相关性判定实现 —— 用<b>词面证据</b>把"没有依据"的候选挡在答案之外。
 *
 * <h2>它到底在修什么</h2>
 * 混合检索的三段式里，RRF 融合只做<b>排序</b>，不做<b>取舍</b>：只要某一路召回了候选，
 * 它就一定会出现在结果里。而这个演示语料的向量路是哈希替身，对无关文本也会给出正余弦
 * （见 {@link HashEmbedding} 类注释），于是融合结果<b>永远非空</b>。
 *
 * <p>后果不是"排序不够好"，而是"拒答分支根本不可达"：问"今天天气怎么样"，
 * 系统会照样检索出一批不相干的制度文档，然后把它复述成一段答案。
 * 实测 30 条语料外问题，<b>30 条全部</b>产出了答案 —— 一条都没被拒。
 *
 * <h2>为什么放在精排端口而不是检索层</h2>
 * "候选里哪几条真的与问题相关"本来就是精排的职责：粗排负责召回率和排序，
 * 精排负责精度与取舍。{@link HybridRetriever} 已经预留了这个扩展点
 * （第三个构造参数，之前传的是 {@code null}），把判定放在这里带来三个好处：
 * <ol>
 *   <li>core 层一行都不用改，既有检索单测全部保持原样通过；</li>
 *   <li>{@code reranked} 标志位从 false 变成 true，响应里如实体现"这次走过精排"；</li>
 *   <li>上线换成 cross-encoder 时只替换这个类 —— 接口没变，管线不用动。</li>
 * </ol>
 *
 * <h2>"返回空"是有意义的返回值</h2>
 * 全部候选都低于阈值时本类返回<b>空列表</b>，不是"返回原候选"。
 * 空列表经 {@code HybridRetriever.toHits} 变成空 hits，{@code kb.search} 随之返回
 * {@code total=0} 并附上一句"知识库中没有相关内容，不要编造"，
 * 模型据此如实拒答 —— <b>拒答这条能力是靠一个普通的返回值实现的，不靠任何特殊分支</b>。
 * 这样做的代价是"精排挂了会退化成返回全部候选"，正好是我们要的方向：
 * 检索降级时宁可多给模型几条，也不要凭空把它判定成"没有依据"。
 *
 * <h2>阈值</h2>
 * {@code minEvidence} 默认 1.4，单位是"文档独有词当量"（见
 * {@link InMemoryKnowledgeCorpus#lexicalEvidence}）。它是按实测分布定的：
 * 27 条评测用例里，应作答的最低 1.74 当量，应拒答的最高 1.00 当量，
 * 取 1.4 时两侧余量都超过 20%。它<b>不是</b>一个可以随便调小的"灵敏度旋钮" ——
 * 调小会让无关问题重新被作答，调大会让短语提问（如"发票要求是什么"）被误拒。
 *
 * <h2>这套口径的固有边界（不要试图靠调阈值绕过）</h2>
 * 阈值必须大于 1.00 当量才能挡住"只蹭到一个罕见词"的无关提问
 * （例如"怎么减肥最有效"恰好命中语料里的"有效期"）。
 * 但"发票要求是什么"这类<b>合理</b>的短语提问，与语料也只共享一个文档独有词，
 * 同样恰好是 1.00 当量 —— 两者在词面口径下<b>完全等价，不可区分</b>。
 *
 * <p>所以选择的立场是：<b>宁可拒掉一个过短的合理提问，也不要拿不相干的制度条文当答案。</b>
 * 用户补上语境（"发票要求是什么" → "差旅报销对发票有什么要求"）即可正常检索，
 * 而编造的答案无法被这样补救。这个取舍是刻意的，不是调参没调好；
 * 真正的解法是换成真实 embedding + cross-encoder，届时这条注释描述的边界自然消失。
 */
public class LexicalRerank implements HybridRetriever.RerankPort {

    /** 证据分下限，单位：文档独有词当量。低于它的候选被判定为"没有依据"，不进答案。 */
    private static final double DEFAULT_MIN_EVIDENCE = 1.4d;

    /**
     * 语料视图。刻意是接口而不是 {@code InMemoryKnowledgeCorpus}：
     * 证据分的分母依赖语料规模，所以精排必须与召回看到<b>同一版</b>语料。
     * 持有具体快照会在语料更新后变成"召回用新的、精排用旧的统计量"，
     * 阈值表现随之飘忽且只在更新后出现 —— 这类问题非常难归因。
     */
    private final KnowledgeCorpusView corpus;
    private final double minEvidence;

    public LexicalRerank(KnowledgeCorpusView corpus) {
        this(corpus, DEFAULT_MIN_EVIDENCE);
    }

    public LexicalRerank(KnowledgeCorpusView corpus, double minEvidence) {
        if (corpus == null) {
            throw new IllegalArgumentException("corpus must not be null");
        }
        if (minEvidence < 0) {
            throw new IllegalArgumentException("minEvidence must not be negative");
        }
        this.corpus = corpus;
        this.minEvidence = minEvidence;
    }

    /**
     * 按词面证据重排，并丢掉证据不足的候选。
     *
     * <p>只用 {@code candidates} 里的文档 —— 精排的作用范围就是粗排给的候选集，
     * 它不该有能力把粗排漏掉的文档捞回来（那是召回层的职责，
     * 让精排越权回捞会让"召回率"和"精排精度"两个指标互相污染，出问题无法归因）。
     *
     * @param tenantId   租户，下推到证据打分，跨租户文档恒得 0 分
     * @param candidates RRF 融合后的候选 docId，顺序即粗排名次
     * @param topN       返回条数上限，{@code <=0} 表示不限
     */
    @Override
    public List<HybridRetriever.ScoredDoc> rerank(String tenantId,
                                                  String query,
                                                  List<String> candidates,
                                                  int topN) {
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }
        List<HybridRetriever.ScoredDoc> kept = new ArrayList<>();
        for (String docId : candidates) {
            double evidence = corpus.lexicalEvidence(tenantId, query, docId);
            if (evidence >= minEvidence) {
                kept.add(new HybridRetriever.ScoredDoc(docId, evidence));
            }
        }
        // 同分按 docId 字典序，与 RrfFusion 的裁决口径保持一致：
        // 不依赖遍历顺序，同一个查询在任何机器上结果都一样
        kept.sort(Comparator.comparingDouble(HybridRetriever.ScoredDoc::score).reversed()
                .thenComparing(HybridRetriever.ScoredDoc::docId));
        if (topN > 0 && kept.size() > topN) {
            return List.copyOf(kept.subList(0, topN));
        }
        return List.copyOf(kept);
    }

    /** 当前证据阈值。排障时用得上：判断"到底是没召回，还是被阈值挡了"。 */
    public double minEvidence() {
        return minEvidence;
    }
}
