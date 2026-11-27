package com.agenthub.core.rag;

/**
 * 向量化模型 —— 检索（向量路）与语义缓存（相似度判定）共用的<b>唯一接缝</b>。
 *
 * <h2>为什么这个接口必须带 {@link #dimension()}</h2>
 * 只写一个 {@code float[] embed(String)} 也能跑，但会漏掉一条硬约束：
 * <b>向量的维度是存储层 schema 的一部分</b>。pgvector 建的是
 * {@code embedding vector(N)}，{@code N} 必须恰好等于模型吐出的长度；
 * pgvector <b>不支持原地改维度</b>，换模型必须重建列。
 *
 * <p>如果接口不暴露维度，那么"当前的维度是多少"就只剩配置项一个来源，
 * 而配置项与真实模型之间没有任何东西在检查 —— 症状是插入时零散报
 * {@code expected 256 dimensions, not 1536}，或者更糟：维度一样但来自两个不同模型
 * （两个 256 维模型产出的向量<b>不可比</b>），相似度变成噪声，缓存与召回一起悄悄劣化。
 * 所以维度必须由模型自己申明，配置项与它做对账（见 {@code PgVectorStore} 的构造校验）。
 *
 * <h2>实现方必须遵守的两条契约</h2>
 * <ol>
 *   <li><b>输出必须是 L2 归一化（单位长度）的。</b>
 *       本工程的相似度一律用点积计算（{@link #cosine}），它等于余弦相似度的
 *       前提就是两边都已归一化。少归一化不会报错，只会让"相似度"混进模长的比例项 ——
 *       于是语义缓存阈值失去含义，而阈值失效的表现是"偶尔答错一个很笃定的答案"。</li>
 *   <li><b>同一输入必须永远得到同一输出。</b>远程模型在 temperature/top_p 层面
 *       通常已经是确定性的，但调用方（缓存、索引）依赖这一点做重放与对账。</li>
 * </ol>
 *
 * <p>本接口<b>刻意不是</b> {@code @FunctionalInterface}：维度是契约的一部分，
 * 不该由调用方猜。需要函数式形态的地方（{@code SemanticCache.Embedder}）
 * 用 {@code model::embed} 适配即可。
 *
 * @see com.agenthub.app.ai.HashEmbeddingModel 离线替身
 * @see com.agenthub.app.ai.HttpEmbeddingModel 真实模型的 HTTP 实现
 */
public interface EmbeddingModel {

    /**
     * 向量维度。必须与实际 {@link #embed} 返回的数组长度一致。
     *
     * <p>{@code > 0} 且在整个 JVM 生命周期内保持不变。
     */
    int dimension();

    /**
     * 把文本编码成稠密向量。
     *
     * @param text 待编码文本；实现方对 {@code null}/空串应当返回零向量而不是抛异常
     *             （调用方会把空查询当作"没命中"处理，不该在数据边界上炸）
     * @return 长度为 {@link #dimension()} 且 L2 归一化的向量
     */
    float[] embed(String text);

    /**
     * 模型身份串 —— <b>换了模型（或换了实现）就必须发生变化</b>。
     *
     * <h2>它不是给人看的，是给缓存键用的</h2>
     * 不同模型产出的向量<b>不可比</b>：两个向量都在 1536 维上、都单位长度，
     * 但它们来自不同的空间，点积接近随机数。这不是理论风险 ——
     * 只要有<b>一份会被复用的向量</b>存在（语义缓存的存量条目、pgvector 里的历史行），
     * 换模型的当天就会出现"相似度乱跳、缓存偶尔返回毫不相关的答案"，
     * 而且没有任何异常可查。
     *
     * <p>所以"换模型要让存量整体失效"这件事必须由代码保证，而不是靠运维记得清空：
     * 把本串拼进缓存键的命名空间，旧模型写下的条目在新模型下<b>天然读不到</b>
     * （见 {@code InMemorySemanticCache} / {@code RedisSemanticCache}）。
     *
     * <p>默认实现用"类名 + 维度"，它已经能区分本工程的离线替身与 HTTP 实现；
     * 但<b>真实现必须覆写</b>，把模型名也带上 —— 否则同维度的两个不同模型
     * （例如同为 1536 维的两代 embedding 模型）会共用同一个命名空间。
     */
    default String modelId() {
        return getClass().getName() + "#" + dimension();
    }

    /** 自述串，进启动日志与诊断接口。默认给出实现类名与维度。 */
    default String describe() {
        return getClass().getSimpleName() + "(dim=" + dimension() + ")";
    }

    /**
     * 余弦相似度。
     *
     * <p>本工程只保留这一份实现：此前 {@code HashEmbedding} 里另有一份，
     * 两处各写一遍的向量数学是"改了这边忘了那边"的经典温床
     * （对比的阈值、归一化假设都有两份）。
     *
     * <p>长度不一致或任一为 {@code null} 时返回 {@code 0}：语义是"不比它们"，
     * 比抛异常更合适 —— 它出现在打分热路径上，而打分失败不该中断整次检索。
     */
    static double cosine(float[] a, float[] b) {
        if (a == null || b == null || a.length != b.length) {
            return 0d;
        }
        double dot = 0d;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * (double) b[i];
        }
        return dot;
    }
}
