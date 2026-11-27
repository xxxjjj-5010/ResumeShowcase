package com.agenthub.app.kb.pg;

import com.agenthub.app.ai.HashEmbeddingModel;
import com.agenthub.core.rag.EmbeddingModel;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * <b>向量维度的"两个来源"守卫</b> —— 一条真实缺陷的回归测试。
 *
 * <h2>缺陷是什么</h2>
 * 维度此前有两个来源且互不校验：配置项 {@code agenthub.pgvector.dimension} 决定
 * 建表的 {@code vector(N)}，而写入时用的维度来自向量化实现。
 * 两者不一致时的两种表现都不好查：
 * <ul>
 *   <li>建表用配置、写入用实现 → 插入时报 {@code expected 256 dimensions, not 1536}，
 *       错在 upsert 路径上，看不出是配置错了；</li>
 *   <li>维度恰好相同但来自<b>两个不同模型</b> → 一行人日志都没有，
 *       相似度静默退化成噪声（两批向量不可比）。</li>
 * </ul>
 *
 * <p>修法是把对账搬到<b>构造期</b>：{@code PgVectorStore} 拿到配置维度与向量模型后
 * 立刻比对，不一致直接抛。本类守住这条行为。
 *
 * <p>注意这里<b>不</b>验证"一致时能正常构造"：那需要真的起一个 Hikari 连接池
 * （虽然 {@code initializationFailTimeout=-1} 不会去连库，但池子本身会起线程）。
 * "一致"这条路径由真库集成测试（{@code PgStorageIntegrationTest}）覆盖，
 * 它在有数据库的机器上会用默认的 256 维哈希模型跑通。
 */
@DisplayName("PgVector 维度守卫：配置维度与模型维度不一致时构造期即失败")
class PgVectorStoreDimensionGuardTest {

    private static PgVectorOptions options(int dimension) {
        return new PgVectorOptions("jdbc:postgresql://127.0.0.1:5432/agenthub", "hub", "hub123456",
                dimension, "hub_doc_chunk", 16, 64, 100, 8, true);
    }

    /** 一个固定 8 维的玩具模型，用来制造"配置 256、模型 8"的不一致。 */
    private static final EmbeddingModel EIGHT_DIM = new EmbeddingModel() {
        @Override
        public int dimension() {
            return 8;
        }

        @Override
        public float[] embed(String text) {
            return new float[8];
        }

        @Override
        public String modelId() {
            return "toy-8d";
        }
    };

    @Test
    @DisplayName("配置 256 维、模型 8 维：构造期抛出，消息里两个数字与配置项都在")
    void mismatchFailsAtConstructionTime() {
        assertThatThrownBy(() -> new PgVectorStore(options(256), EIGHT_DIM))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("dimension=256")
                .hasMessageContaining("8 维")
                .hasMessageContaining("pgvector.dimension");
    }

    @Test
    @DisplayName("配置维度与模型维度一致时放行 —— 检查的是模型自己申明的那个数")
    void matchingDimensionsPassTheCheck() {
        // 一致时会走到建连接池这一步。Hikari 配了 initializationFailTimeout=-1，
        // 所以无数据库的机器上构造也会成功（只是池子空着），因此这里可以直接构造并关闭。
        // 该用例防的是"维度检查被写反/写漏"：那样它会以同样的消息抛出，测试即红。
        try (PgVectorStore store = new PgVectorStore(options(8), EIGHT_DIM)) {
            org.assertj.core.api.Assertions.assertThat(store).isNotNull();
        }
    }

    @Test
    @DisplayName("默认构造（不传模型）等价于 256 维哈希替身：与配置 256 不冲突")
    void defaultConstructorUsesHashStub() {
        org.assertj.core.api.Assertions.assertThat(HashEmbeddingModel.INSTANCE.dimension())
                .as("默认替身的维度就是应用配置里的 256，两者必须同步演进")
                .isEqualTo(256);
        try (PgVectorStore store = new PgVectorStore(options(256))) {
            org.assertj.core.api.Assertions.assertThat(store).isNotNull();
        }
    }
}
