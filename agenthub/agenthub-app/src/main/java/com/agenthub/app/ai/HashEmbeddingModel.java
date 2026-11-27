package com.agenthub.app.ai;

import com.agenthub.app.kb.HashEmbedding;
import com.agenthub.core.rag.EmbeddingModel;

/**
 * 哈希向量化的 {@link EmbeddingModel} 适配器 —— 让"离线替身"与"真模型"落在同一个接缝下。
 *
 * <h2>为什么是适配器而不是让 {@code HashEmbedding} 直接实现接口</h2>
 * {@link HashEmbedding} 的全部方法都是 {@code static}，而接口方法必须是实例方法，
 * Java 不允许同一个类里出现签名相同的 static 与实例方法。所以只有两条路：
 * 把 {@code HashEmbedding} 改成实例类（要动几十个既有调用点），或者加一层薄适配。
 * 后者更小、更安全：既有的检索、标定、单测一行都不用改，
 * 而新增的装配代码拿到的是接口。
 *
 * <p>本类是<b>默认实现</b>（{@code agenthub.model.remote.enabled=false} 时生效），
 * 所以它的行为必须与改造前逐字节一致 —— 改造只是"把实现搬到接口后面"，
 * 不该让任何一个既有数字发生变化。
 *
 * @see HttpEmbeddingModel 真实现
 */
public final class HashEmbeddingModel implements EmbeddingModel {

    /** 无状态，单例即可。 */
    public static final HashEmbeddingModel INSTANCE = new HashEmbeddingModel();

    private HashEmbeddingModel() {
    }

    @Override
    public int dimension() {
        return HashEmbedding.DIM;
    }

    @Override
    public float[] embed(String text) {
        return HashEmbedding.embed(text);
    }

    @Override
    public String modelId() {
        return "hash-stub:" + HashEmbedding.DIM;
    }

    @Override
    public String describe() {
        return "hash-stub(dim=" + HashEmbedding.DIM + ", 词面二元组)";
    }
}
