package com.agenthub.app.kb;

import com.agenthub.core.rag.HybridRetriever;

import java.util.List;
import java.util.Optional;

/**
 * 检索侧对语料的<b>只读视图</b>。
 *
 * <h2>为什么要在 {@link InMemoryKnowledgeCorpus} 之上再抽一层</h2>
 * {@code InMemoryKnowledgeCorpus} 是一条<b>不可变的检索索引快照</b>（字段构造后只读，
 * 类注释里明确写了"语料变更的语义是换一个新实例"）。这个设计本身是对的 ——
 * 它让检索路径天然线程安全。但语料一旦可以落库、可以被运行时修改，
 * "换一个新实例"就必须有人去做：
 *
 * <ul>
 *   <li>若各个消费方（{@code HybridRetriever} 的两个端口、{@code LexicalRerank}、
 *       {@code KbSearchTool}、上下文提供者）都直接持有那个快照，
 *       那么语料更新后它们仍然指向<b>旧对象</b>，表现为"库里改了、检索看不见"，
 *       而且不报任何错；</li>
 *   <li>于是消费方只持有这个接口，由 {@link KnowledgeCorpusIndex} 在内部做
 *       "读当前快照 → 委托"的转发。换快照时消费方不需要知道，
 *       自然也就不可能持有过期引用。</li>
 * </ul>
 *
 * <p>方法的签名与 {@code InMemoryKnowledgeCorpus} 上的<b>逐字相同</b>，
 * 所以那个类只需一行 {@code implements} 就满足本接口，
 * 既有单测（都直接传 {@code new InMemoryKnowledgeCorpus(...)}）一行都不用改。
 */
public interface KnowledgeCorpusView {

    /** 按 ID 取文档。不存在返回空 —— 调用方据此决定是跳过还是报错。 */
    Optional<KnowledgeDoc> byId(String docId);

    /** 当前索引里的文档数。 */
    int size();

    /** 向量路召回。 */
    List<HybridRetriever.ScoredDoc> vectorSearch(String tenantId, String query, int topN);

    /** 关键词路召回。 */
    List<HybridRetriever.ScoredDoc> keywordSearch(String tenantId, String query, int topN);

    /** 词面证据分（"文档独有词当量"），精排的判据。 */
    double lexicalEvidence(String tenantId, String query, String docId);
}
